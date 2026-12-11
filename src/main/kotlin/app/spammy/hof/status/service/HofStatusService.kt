package app.spammy.hof.status.service

import app.spammy.hof.account.repository.AccountQueryRepository
import app.spammy.hof.account.repository.CookieQueryRepository
import app.spammy.hof.character.repository.CharacterQueryRepository
import app.spammy.hof.character.service.CharacterRosterObservationService
import app.spammy.hof.common.error.ApiException
import app.spammy.hof.common.error.ErrorCode
import app.spammy.hof.common.time.TimeProvider
import app.spammy.hof.external.client.AccountHofGateway
import app.spammy.hof.external.client.HofRequestFactory
import app.spammy.hof.external.model.HofRequestOrigin
import app.spammy.hof.external.parser.CharacterRosterParser
import app.spammy.hof.external.parser.HofHtmlParser
import app.spammy.hof.external.parser.HofMainStatusParser
import app.spammy.hof.external.parser.LoginStateParser
import app.spammy.hof.status.dto.HofStatusResponse
import java.time.temporal.ChronoUnit
import org.slf4j.LoggerFactory
import org.springframework.beans.factory.ObjectProvider
import org.springframework.stereotype.Service

@Service
/**
 * HOF 홈 페이지 상태를 읽어 앱 상단 상태바용 데이터로 변환한다.
 */
class HofStatusService(
    private val accountQueryRepository: AccountQueryRepository,
    private val cookieQueryRepository: CookieQueryRepository,
    private val requestFactory: HofRequestFactory,
    private val gateway: AccountHofGateway,
    private val loginStateParser: LoginStateParser,
    private val statusParser: HofMainStatusParser,
    private val rosterParser: CharacterRosterParser,
    private val characterQueryRepository: CharacterQueryRepository,
    private val timeProvider: TimeProvider,
    private val rosterObservations: CharacterRosterObservationService,
    private val deferredHomeObservations: ObjectProvider<DeferredHomeObservations>,
) {
    private val log = LoggerFactory.getLogger(HofStatusService::class.java)

    /**
     * 저장된 HOF 쿠키로 홈 페이지를 호출하고 플레이어명, Funds, Time, Work, Auction을 파싱한다.
     *
     * 상태·통행증 관측은 즉시 반영해 통행증 갱신 호출자가 최신 값을 읽을 수 있게 유지하고,
     * 캐릭터 명단 반영만 [DeferredHomeObservations]에 위임해 계정 잠금 대기를 피한다.
     */
    fun fetch(
        accountId: Long,
        origin: HofRequestOrigin = HofRequestOrigin.INTERACTIVE,
    ): HofStatusResponse = fetchStatus(accountId, origin, deferHomeObservations = false).status

    fun fetchForHome(accountId: Long): HofHomeStatus =
        fetchStatus(accountId, HofRequestOrigin.INTERACTIVE, deferHomeObservations = true)

    private fun fetchStatus(accountId: Long, origin: HofRequestOrigin, deferHomeObservations: Boolean): HofHomeStatus {
        val account = accountQueryRepository.findById(accountId)
            ?: throw ApiException(ErrorCode.RESOURCE_NOT_FOUND, "HOF 계정을 찾지 못했습니다.")
        val cookies = cookieQueryRepository.findValueMapByAccountId(account.id)
        if (cookies.isEmpty()) {
            log.warn("HOF status rejected accountId={} reason=no-cookies", account.id)
            throw ApiException(ErrorCode.HOF_SESSION_EXPIRED, "저장된 HOF 로그인 쿠키가 없습니다.")
        }

        log.info("HOF status requested accountId={} cookieNames={}", account.id, cookies.keys.sorted())
        val request = requestFactory.home(origin)
        val executed = gateway.executeForHome(account.id, request, cookies)
        val response = executed.response
        if (!deferHomeObservations) {
            gateway.observeWithoutCharacterRoster(
                accountId = account.id,
                response = response,
                requestStartedAt = executed.requestStartedAt,
                responseObservedAt = executed.responseObservedAt,
            )
        }
        val loginState = loginStateParser.parse(response.body)
        if (!loginState.isLoggedIn) {
            log.warn("HOF status rejected accountId={} reason=session-expired status={}", account.id, response.statusCode)
            throw ApiException(ErrorCode.HOF_SESSION_EXPIRED, "HOF 로그인 세션이 만료되었습니다.")
        }
        val parsed = statusParser.parse(response.body)
        val roster = rosterParser.parse(response.body)
        if (roster.isEmpty()) {
            throw ApiException(ErrorCode.HOF_REQUEST_FAILED, "HOF 홈에서 캐릭터 명단을 확인하지 못했습니다.")
        }
        val localByHofId = characterQueryRepository.findAllByAccountId(account.id).associateBy { it.hofCharacterId }
        val synchronizedCount = roster.count { localByHofId[it.id]?.detailSyncedAt != null }
        val completeStatus = statusParser.isComplete(parsed)
        val authoritativeRoster = completeStatus && response.statusCode in 200..299 &&
            loginState.hasCharacterLinks && rosterObservations.isHofHome(response.finalUrl) &&
            HofHtmlParser.hasCompletePageTerminator(response.body, response.finalUrl)
        // 보관·사라짐 기록은 남겨 두고, 현재 HOF 명단에서 상세가 없는 대상만 동기화한다.
        val characterSyncRequired = (!deferHomeObservations || authoritativeRoster) && synchronizedCount != roster.size
        if (!deferHomeObservations && authoritativeRoster) {
            deferredHomeObservations.getObject().submitRoster(
                accountId = account.id,
                roster = roster,
                requestStartedAt = executed.requestStartedAt.truncatedTo(ChronoUnit.MICROS),
                responseObservedAt = executed.responseObservedAt,
                lastHofLoginAt = account.lastLoginAt,
            )
        }
        log.info(
            "HOF status parsed accountId={} status={} playerName={} funds={} time={}/{} work={} auction={}",
            account.id,
            response.statusCode,
            parsed.playerName,
            parsed.funds,
            parsed.timeCurrent,
            parsed.timeMax,
            parsed.work,
            parsed.auction,
        )

        val status = HofStatusResponse(
            accountId = account.id,
            playerName = parsed.playerName,
            funds = parsed.funds,
            timeCurrent = parsed.timeCurrent,
            timeMax = parsed.timeMax,
            work = parsed.work,
            auction = parsed.auction,
            totalCharacterCount = roster.size,
            synchronizedCharacterCount = synchronizedCount,
            characterSyncRequired = characterSyncRequired,
            observedAt = timeProvider.now(),
        )
        val observation = if (deferHomeObservations) {
            DeferredHomeObservation(
                status = parsed.takeIf { completeStatus },
                html = response.body,
                roster = roster.takeIf { authoritativeRoster },
                // 완료 헤더의 DB 시각과 정확히 비교할 수 있도록 같은 정밀도를 사용한다.
                requestStartedAt = executed.requestStartedAt.truncatedTo(ChronoUnit.MICROS),
                responseObservedAt = executed.responseObservedAt,
                lastHofLoginAt = account.lastLoginAt,
            )
        } else {
            null
        }
        return HofHomeStatus(status, observation)
    }
}

data class HofHomeStatus(val status: HofStatusResponse, val observation: DeferredHomeObservation?)
