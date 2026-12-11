package app.spammy.hof.battle.service

import app.spammy.hof.account.entity.HofAccountEntity
import app.spammy.hof.battle.dto.BattleLogHtmlResponse
import app.spammy.hof.battle.dto.BattleLogPageResponse
import app.spammy.hof.battle.dto.BattleLogResponse
import app.spammy.hof.battle.dto.AdventureMapOutcomeStatsResponse
import app.spammy.hof.battle.dto.AdventureMapStatsPeriod
import app.spammy.hof.battle.dto.BattleLootResponse
import app.spammy.hof.battle.dto.BattleSideResponse
import app.spammy.hof.battle.dto.BattleStatsResponse
import app.spammy.hof.battle.dto.RunBattleRequest
import app.spammy.hof.battle.entity.BattleLogEntity
import app.spammy.hof.battle.entity.BattleLogLootEntity
import app.spammy.hof.battle.entity.BattleLogParticipantEntity
import app.spammy.hof.battle.repository.BattleLogBoundary
import app.spammy.hof.battle.repository.BattleLogLootCommandRepository
import app.spammy.hof.battle.repository.BattleLogParticipantCommandRepository
import app.spammy.hof.battle.repository.BattleLogQueryRepository
import app.spammy.hof.battle.repository.BattleLogReadModel
import app.spammy.hof.battle.repository.BattleLogRepository
import app.spammy.hof.battle.repository.BattleMapQueryRepository
import app.spammy.hof.character.entity.CharacterEntity
import app.spammy.hof.common.time.TimeProvider
import app.spammy.hof.external.model.HofBattleResult
import app.spammy.hof.external.model.HofBattleSide
import app.spammy.hof.external.model.HofBattleOutcome
import app.spammy.hof.common.error.ApiException
import app.spammy.hof.common.error.ErrorCode
import org.springframework.stereotype.Service
import org.springframework.transaction.annotation.Propagation
import org.springframework.transaction.annotation.Transactional
import java.time.DayOfWeek
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.time.format.DateTimeParseException
import java.time.temporal.TemporalAdjusters
import java.util.Base64

/**
 * 전투 결과 부모와 참가자/전리품 자식을 기록하고 필터 가능한 로그와 기간 통계를 제공하는 서비스다.
 *
 * 저장은 command repository만 사용하고 모든 읽기와 집계는 [BattleLogQueryRepository]에 위임한다.
 * 앱 응답의 배열 형태는 유지하되 DB에서는 슬롯과 표시 순서를 가진 자식 행으로 관리한다.
 */
@Service
class BattleLogService(
    private val battleLogRepository: BattleLogRepository,
    private val participantRepository: BattleLogParticipantCommandRepository,
    private val lootRepository: BattleLogLootCommandRepository,
    private val battleLogQueryRepository: BattleLogQueryRepository,
    private val battleMapQueryRepository: BattleMapQueryRepository,
    private val timeProvider: TimeProvider,
) {
    /**
     * 전투 실행 결과 한 회차의 부모, 참가자, 전리품을 하나의 별도 트랜잭션으로 저장한다.
     *
     * 맵 카탈로그가 있으면 nullable FK를 연결하고 이름을 가져오며, 조회되지 않아도 요청의 카테고리와
     * 맵 코드는 스냅샷으로 보존한다. 참가자는 전달된 순서를 slot index로 사용하므로 파티 순서가
     * 바뀌지 않고, 전리품은 파서가 전달한 순서를 display order로 저장한다.
     */
    @Transactional(propagation = Propagation.REQUIRES_NEW)
    fun record(
        account: HofAccountEntity,
        request: RunBattleRequest,
        characters: List<CharacterEntity>,
        result: HofBattleResult,
        responseHtml: String? = null,
        archiveDetail: Boolean = true,
    ): BattleLogResponse {
        val battleMap = battleMapQueryRepository.findMapByCategoryIdAndMapCode(
            categoryId = request.categoryId,
            mapCode = request.mapCode,
        )
        val shouldArchiveDetail = archiveDetail && result.outcome == HofBattleOutcome.DEFEAT &&
            safeBattleDetailUrl(result.rawLogUrl) != null
        val log = battleLogRepository.save(
            BattleLogEntity(
                account = account,
                battleMap = battleMap,
                categoryIdSnapshot = request.categoryId,
                mapCodeSnapshot = request.mapCode,
                mapNameSnapshot = battleMap?.name ?: request.mapCode,
                outcome = result.outcome.name,
                title = result.title,
                turns = result.turns,
                funds = result.funds,
                experience = result.experience,
                quest = result.quest,
                enemyHpCurrent = result.enemySide.hpCurrent,
                enemyHpMax = result.enemySide.hpMax,
                enemySurvivorsAlive = result.enemySide.survivorsAlive,
                enemySurvivorsMax = result.enemySide.survivorsMax,
                enemyTotalDamage = result.enemySide.totalDamage,
                enemyTurnCurrent = result.enemySide.turnCurrent,
                enemyTurnMax = result.enemySide.turnMax,
                allyHpCurrent = result.allySide.hpCurrent,
                allyHpMax = result.allySide.hpMax,
                allySurvivorsAlive = result.allySide.survivorsAlive,
                allySurvivorsMax = result.allySide.survivorsMax,
                allyTotalDamage = result.allySide.totalDamage,
                allyTurnCurrent = result.allySide.turnCurrent,
                allyTurnMax = result.allySide.turnMax,
                rawLogUrl = result.rawLogUrl,
                detailArchiveStatus = when {
                    shouldArchiveDetail -> "PENDING"
                    result.outcome == HofBattleOutcome.DEFEAT && responseHtml != null -> "SUMMARY"
                    else -> "NONE"
                },
                detailArchiveNextAt = timeProvider.now().takeIf { shouldArchiveDetail },
                createdAt = timeProvider.now(),
                archivedHtml = responseHtml?.takeIf { result.outcome == HofBattleOutcome.DEFEAT }
                    ?.let(::archiveBattleHtml),
            ),
        )
        val participants = characters.mapIndexed { slotIndex, character ->
            BattleLogParticipantEntity(
                battleLog = log,
                slotIndex = slotIndex,
                character = character,
                hofCharacterIdSnapshot = character.hofCharacterId,
                characterNameSnapshot = character.name,
            )
        }
        val loots = result.loots.mapIndexed { displayOrder, loot ->
            BattleLogLootEntity(
                battleLog = log,
                displayOrder = displayOrder,
                name = loot.name,
                quantity = loot.quantity,
                rawText = loot.rawText,
            )
        }
        if (participants.isNotEmpty()) participantRepository.saveAll(participants)
        if (loots.isNotEmpty()) lootRepository.saveAll(loots)

        return log.toResponse(participants = participants, loots = loots)
    }

    /** 원본 서버에 다시 요청하지 않고 현재 계정 소유의 보관본만 반환한다. */
    @Transactional(readOnly = true)
    fun findArchivedHtml(accountId: Long, logId: Long): String =
        battleLogQueryRepository.findArchivedHtml(accountId, logId)
            ?: throw ApiException(ErrorCode.RESOURCE_NOT_FOUND, "보관된 전투 HTML이 없습니다.")

    @Transactional(readOnly = true)
    fun findArchive(accountId: Long, logId: Long): BattleLogHtmlResponse {
        val row = battleLogQueryRepository.findOwnedLog(accountId, logId)
            ?: throw ApiException(ErrorCode.RESOURCE_NOT_FOUND, "전투 기록이 없습니다.")
        return BattleLogHtmlResponse(
            html = row.detailHtml ?: row.archivedHtml,
            archiveStatus = row.detailArchiveStatus,
            kind = when { row.detailHtml != null -> "DETAIL"; row.archivedHtml != null -> "RESPONSE"; else -> "NONE" },
        )
    }

    /** 최근 전투를 1~100건으로 제한하여 부모 ID, scalar, 참가자, 전리품 query 결과를 앱 응답으로 조립한다. */
    @Transactional(readOnly = true)
    fun findRecent(
        accountId: Long,
        limit: Int = 20,
        offset: Int = 0,
        outcome: String? = null,
    ): List<BattleLogResponse> =
        battleLogQueryRepository
            .findRecent(
                accountId = accountId,
                limit = limit.coerceIn(1, MAX_LOG_PAGE_SIZE),
                offset = offset.coerceAtLeast(0),
                outcome = normalizeOutcome(outcome),
            )
            .map { readModel -> readModel.toResponse() }

    @Transactional(readOnly = true)
    fun findPage(accountId: Long, limit: Int, cursor: String?, outcome: String?): BattleLogPageResponse {
        val pageSize = limit.coerceIn(1, MAX_LOG_PAGE_SIZE)
        val rows = battleLogQueryRepository.findRecent(
            accountId = accountId,
            limit = pageSize + 1,
            outcome = normalizeOutcome(outcome),
            before = cursor?.let(::decodeCursor),
        )
        val page = rows.take(pageSize)
        val nextCursor = if (rows.size > pageSize) {
            val last = page.last().log
            Base64.getUrlEncoder().withoutPadding().encodeToString("${last.createdAt}|${last.id}".toByteArray())
        } else {
            null
        }
        return BattleLogPageResponse(page.map { it.toResponse() }, nextCursor)
    }

    private fun decodeCursor(cursor: String): BattleLogBoundary {
        try {
            require(cursor.length in 1..MAX_LOG_CURSOR_LENGTH)
            val value = String(Base64.getUrlDecoder().decode(cursor), Charsets.UTF_8)
            val createdAt = Instant.parse(value.substringBefore('|'))
            val logId = value.substringAfter('|', "").toLong()
            require(logId > 0)
            return BattleLogBoundary(createdAt = createdAt, logId = logId)
        } catch (error: IllegalArgumentException) {
            throw ApiException(ErrorCode.INVALID_REQUEST, INVALID_LOG_CURSOR, error)
        } catch (error: DateTimeParseException) {
            throw ApiException(ErrorCode.INVALID_REQUEST, INVALID_LOG_CURSOR, error)
        }
    }

    private fun normalizeOutcome(outcome: String?): String? = outcome?.uppercase()?.takeIf { it in LOG_OUTCOMES }

    /**
     * 서울 시간 기준 일/주/월 Funds·전투 수와 모험맵·전투맵 총 전투 수·패배·무승부를 DB aggregate로 계산한다.
     */
    @Transactional(readOnly = true)
    fun summarize(
        accountId: Long,
        adventurePeriod: AdventureMapStatsPeriod = AdventureMapStatsPeriod.DAY,
        date: LocalDate? = null,
        includeFundsSummary: Boolean = true,
    ): BattleStatsResponse {
        val now = timeProvider.now()
        val zone = ZoneId.of("Asia/Seoul")
        if (date != null && (adventurePeriod != AdventureMapStatsPeriod.DAY || date > now.atZone(zone).toLocalDate())) {
            throw ApiException(ErrorCode.INVALID_REQUEST, "날짜는 일간 통계에서 오늘 또는 이전 날짜로 지정해 주세요.")
        }
        val periods = battleFundPeriodStarts(now)
        val adventureSince = when (adventurePeriod) {
            AdventureMapStatsPeriod.DAY -> date?.atStartOfDay(zone)?.toInstant() ?: periods.day
            AdventureMapStatsPeriod.WEEK -> periods.week
            AdventureMapStatsPeriod.MONTH -> periods.month
        }
        val fundsSummary = if (includeFundsSummary) {
            battleLogQueryRepository.summarizeFundsAndBattles(
                accountId = accountId,
                daySince = periods.day,
                weekSince = periods.week,
                monthSince = periods.month,
            )
        } else {
            null
        }
        return BattleStatsResponse(
            accountId = accountId,
            dailyFunds = fundsSummary?.dailyFunds ?: 0L,
            weeklyFunds = fundsSummary?.weeklyFunds ?: 0L,
            monthlyFunds = fundsSummary?.monthlyFunds ?: 0L,
            dailyBattles = fundsSummary?.dailyBattles ?: 0L,
            weeklyBattles = fundsSummary?.weeklyBattles ?: 0L,
            monthlyBattles = fundsSummary?.monthlyBattles ?: 0L,
            adventureMapOutcomes = battleLogQueryRepository.findAdventureMapOutcomeStats(accountId, adventureSince, date?.plusDays(1)?.atStartOfDay(zone)?.toInstant())
                .groupBy { stats -> stats.categoryId to stats.mapCode }
                .map { (identity, entries) ->
                    val (categoryId, mapCode) = identity
                    AdventureMapOutcomeStatsResponse(
                        mapCode = mapCode,
                        mapName = entries.firstNotNullOfOrNull { it.mapName.takeIf(String::isNotBlank) } ?: mapCode,
                        totalBattles = entries.sumOf { it.totalBattles },
                        defeats = entries.sumOf { it.defeats },
                        draws = entries.sumOf { it.draws },
                        categoryId = categoryId,
                    )
                }
                .filter { it.defeats > 0 || it.draws > 0 }
                .sortedWith(
                    compareByDescending<AdventureMapOutcomeStatsResponse> { it.defeats }
                        .thenByDescending { it.draws }
                        .thenBy { it.mapName },
                ),
        )
    }

    private fun BattleLogReadModel.toResponse(): BattleLogResponse =
        BattleLogResponse(
            id = log.id,
            accountId = log.accountId,
            categoryId = log.categoryIdSnapshot,
            mapCode = log.mapCodeSnapshot,
            mapName = log.mapNameSnapshot,
            characterIds = participants.map { participant -> participant.hofCharacterIdSnapshot },
            characterNames = participants.map { participant -> participant.characterNameSnapshot },
            outcome = log.outcome,
            title = log.title,
            turns = log.turns,
            funds = log.funds,
            experience = log.experience,
            loots = loots.map { loot -> BattleLootResponse(name = loot.rawText) },
            quest = log.quest,
            enemy = BattleSideResponse.from(
                HofBattleSide(
                    hpCurrent = log.enemyHpCurrent,
                    hpMax = log.enemyHpMax,
                    survivorsAlive = log.enemySurvivorsAlive,
                    survivorsMax = log.enemySurvivorsMax,
                    totalDamage = log.enemyTotalDamage,
                    turnCurrent = log.enemyTurnCurrent,
                    turnMax = log.enemyTurnMax,
                ),
            ),
            ally = BattleSideResponse.from(
                HofBattleSide(
                    hpCurrent = log.allyHpCurrent,
                    hpMax = log.allyHpMax,
                    survivorsAlive = log.allySurvivorsAlive,
                    survivorsMax = log.allySurvivorsMax,
                    totalDamage = log.allyTotalDamage,
                    turnCurrent = log.allyTurnCurrent,
                    turnMax = log.allyTurnMax,
                ),
            ),
            rawLogUrl = log.rawLogUrl,
            createdAt = log.createdAt.toString(),
            hasArchivedHtml = log.hasArchivedHtml,
            detailArchiveStatus = log.detailArchiveStatus,
        )

    /** 정규화된 부모와 자식 행을 기존 앱 배열 응답 형태로 변환한다. */
    private fun BattleLogEntity.toResponse(
        participants: List<BattleLogParticipantEntity>,
        loots: List<BattleLogLootEntity>,
    ): BattleLogResponse =
        BattleLogResponse(
            id = id,
            accountId = account.id,
            categoryId = categoryIdSnapshot,
            mapCode = mapCodeSnapshot,
            mapName = mapNameSnapshot,
            characterIds = participants.map { participant -> participant.hofCharacterIdSnapshot },
            characterNames = participants.map { participant -> participant.characterNameSnapshot },
            outcome = outcome,
            title = title,
            turns = turns,
            funds = funds,
            experience = experience,
            loots = loots.map { loot -> BattleLootResponse(name = loot.rawText) },
            quest = quest,
            enemy = BattleSideResponse.from(
                HofBattleSide(
                    hpCurrent = enemyHpCurrent,
                    hpMax = enemyHpMax,
                    survivorsAlive = enemySurvivorsAlive,
                    survivorsMax = enemySurvivorsMax,
                    totalDamage = enemyTotalDamage,
                    turnCurrent = enemyTurnCurrent,
                    turnMax = enemyTurnMax,
                ),
            ),
            ally = BattleSideResponse.from(
                HofBattleSide(
                    hpCurrent = allyHpCurrent,
                    hpMax = allyHpMax,
                    survivorsAlive = allySurvivorsAlive,
                    survivorsMax = allySurvivorsMax,
                    totalDamage = allyTotalDamage,
                    turnCurrent = allyTurnCurrent,
                    turnMax = allyTurnMax,
                ),
            ),
            rawLogUrl = rawLogUrl,
            createdAt = createdAt.toString(),
            hasArchivedHtml = detailHtml != null || archivedHtml != null,
            detailArchiveStatus = detailArchiveStatus,
        )

    private companion object {
        const val MAX_LOG_PAGE_SIZE = 100
        const val MAX_LOG_CURSOR_LENGTH = 100
        const val INVALID_LOG_CURSOR = "전투 로그 페이지 위치가 올바르지 않습니다."
        val LOG_OUTCOMES: Set<String> = setOf("VICTORY", "DEFEAT", "DRAW")
    }
}

internal data class BattleFundPeriodStarts(
    val day: Instant,
    val week: Instant,
    val month: Instant,
)

/** 서울 날짜를 기준으로 오늘, 이번 주 월요일, 이번 달 1일의 시작 시각을 계산한다. */
internal fun battleFundPeriodStarts(now: Instant): BattleFundPeriodStarts {
    val today = now.atZone(ZoneId.of("Asia/Seoul")).toLocalDate()
    val zone = ZoneId.of("Asia/Seoul")
    return BattleFundPeriodStarts(
        day = today.atStartOfDay(zone).toInstant(),
        week = today
            .with(TemporalAdjusters.previousOrSame(DayOfWeek.MONDAY))
            .atStartOfDay(zone)
            .toInstant(),
        month = today.withDayOfMonth(1).atStartOfDay(zone).toInstant(),
    )
}
