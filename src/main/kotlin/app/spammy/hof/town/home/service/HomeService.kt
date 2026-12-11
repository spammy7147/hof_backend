package app.spammy.hof.town.home.service

import app.spammy.hof.common.error.ApiException
import app.spammy.hof.common.error.ErrorCode
import app.spammy.hof.external.model.HofFormField
import app.spammy.hof.external.model.HofRequestOrigin
import app.spammy.hof.town.common.model.TownActionRequest
import app.spammy.hof.town.common.model.TownFeatureId
import app.spammy.hof.town.common.parser.HofResultParser
import app.spammy.hof.town.common.service.TownAuthenticatedExecutor
import app.spammy.hof.town.common.service.TownLocationResolver
import app.spammy.hof.town.fishing.dto.TownActionResultResponse
import app.spammy.hof.town.home.dto.HomeResponse
import app.spammy.hof.town.home.model.*
import app.spammy.hof.town.home.parser.HomePageParser
import org.springframework.stereotype.Service

@Service
class HomeService(
    private val executor: TownAuthenticatedExecutor,
    private val locations: TownLocationResolver,
    private val parser: HomePageParser,
    private val resultParser: HofResultParser = HofResultParser(),
) {
    fun load(
        accountId: Long,
        mode: HomeMode,
        origin: HofRequestOrigin = HofRequestOrigin.INTERACTIVE,
    ): HomeResponse {
        val url = url(mode)
        return executor.loadProjected(accountId, url, origin) { html, finalUrl, page -> HomeResponse.from(parser.parse(mode, html, finalUrl, page)) }
    }

    fun runHomeQuest(accountId: Long, actionId: String): HomeResponse =
        runHomeQuest(accountId, actionId, HofRequestOrigin.INTERACTIVE)

    fun runHomeQuest(
        accountId: Long,
        actionId: String,
        origin: HofRequestOrigin,
    ): HomeResponse {
        val url = url(HomeMode.HOME)
        var targetQuestId: String? = null
        var targetAction: String? = null
        return executor.executeObservedGetProjected(
            accountId, url, setOf("action", "no"), origin,
            resolveQuery = { html, finalUrl, page ->
                val quest = parser.parse(HomeMode.HOME, html, finalUrl, page).quests.singleOrNull { it.actionId == actionId }
                    ?: invalid("현재 HOF에서 해당 자택 퀘스트 action을 찾지 못했습니다.")
                val action = quest.action ?: invalid("현재 자택 퀘스트 action이 변경되었습니다.")
                val no = quest.actionNo ?: invalid("현재 자택 퀘스트 번호가 변경되었습니다.")
                val expectedState = if (action == "get") HomeQuestState.AVAILABLE else HomeQuestState.CLAIMABLE
                if (quest.state != expectedState) invalid("현재 자택 퀘스트 상태에서는 실행할 수 없습니다.")
                targetQuestId = quest.id
                targetAction = action
                listOf(HofFormField("action", action), HofFormField("no", no))
            },
            projector = { html, finalUrl, result, page ->
                val parsedResult = resultParser.parseWithBareFallback(html, result, HOME_RESULT_SIGNAL, HOME_RESULT_NOISE)
                val after = parser.parse(HomeMode.HOME, html, finalUrl, page, parsedResult)
                val response = HomeResponse.from(after)
                if (response.result?.status != "UNKNOWN") return@executeObservedGetProjected response
                val afterQuest = targetQuestId?.let { id -> after.quests.singleOrNull { it.id == id } }
                val stateConfirmed = when (targetAction) {
                    "get" -> afterQuest != null && afterQuest.stateObserved &&
                        afterQuest.state in setOf(HomeQuestState.ACTIVE, HomeQuestState.CLAIMABLE, HomeQuestState.COMPLETED)
                    "complete" -> afterQuest == null || (afterQuest.stateObserved &&
                        afterQuest.state in setOf(HomeQuestState.COMPLETED, HomeQuestState.AVAILABLE, HomeQuestState.WAITING))
                    else -> false
                }
                if (stateConfirmed) {
                    val message = if (targetAction == "get") "자택 작업을 수락했습니다." else "자택 작업 보상을 수령했습니다."
                    response.copy(result = TownActionResultResponse("SUCCESS", listOf(message), emptyList(), refreshRequired = false))
                } else {
                    response
                }
            },
        )
    }

    fun restore(accountId: Long, actionId: String): HomeResponse {
        val url = url(HomeMode.REST)
        var beforeStatus: RestStatus? = null
        var beforeActionCount = 0
        return executor.executeProjected(
            accountId, url,
            resolveAction = { html, finalUrl, page ->
                val current = parser.parse(HomeMode.REST, html, finalUrl, page)
                beforeStatus = current.restStatus
                beforeActionCount = current.actions.size
                val action = current.actions.singleOrNull { it.id == actionId && it.type == HomeActionType.RESTORE }
                    ?: invalid("현재 HOF에서 사용할 수 있는 휴식 action이 아닙니다.")
                TownActionRequest(action.formActionId ?: invalid("휴식 action 양식이 변경되었습니다."))
            },
            projector = { html, finalUrl, result, page ->
                val after = parser.parse(HomeMode.REST, html, finalUrl, page, result)
                val response = HomeResponse.from(after)
                if (response.result?.status != "UNKNOWN") return@executeProjected response
                val afterStatus = after.restStatus
                val prevTime = beforeStatus?.currentTime
                val nextTime = afterStatus?.currentTime
                val timeIncreased = prevTime != null && nextTime != null && nextTime > prevTime
                val markedUsed = beforeStatus?.usedToday != true && afterStatus?.usedToday == true
                val actionConsumed = beforeActionCount > 0 && after.actions.isEmpty() && nextTime != null
                if (timeIncreased || markedUsed || actionConsumed) {
                    val delta = if (timeIncreased) nextTime - prevTime else null
                    val message = if (delta != null) "휴식으로 Time이 ${delta} 회복되었습니다." else "휴식을 완료했습니다."
                    return@executeProjected response.copy(
                        result = TownActionResultResponse("SUCCESS", listOf(message), emptyList(), refreshRequired = false),
                    )
                }
                val bare = resultParser.parseWithBareFallback(html, result, REST_RESULT_SIGNAL, REST_RESULT_NOISE)
                response.copy(result = TownActionResultResponse.from(bare))
            },
        )
    }

    private fun url(mode: HomeMode) = locations.resolve(
        if (mode == HomeMode.HOME) TownFeatureId.HOME_MANAGEMENT else TownFeatureId.REST_ROOM,
    ).url
    private fun invalid(message: String): Nothing = throw ApiException(ErrorCode.INVALID_REQUEST, message)

    private companion object {
        val HOME_RESULT_SIGNAL = Regex("수락|완료|수령|보상|획득|성공|실패|부족|불가능|없습니다", RegexOption.IGNORE_CASE)
        val HOME_RESULT_NOISE = Regex("작업\\s*목록|수락\\s*가능한|진행중인|대기중인|완료한\\s*작업", RegexOption.IGNORE_CASE)
        val REST_RESULT_SIGNAL = Regex("회복|휴식|성공|실패|불가능|없습니다|이미", RegexOption.IGNORE_CASE)
        val REST_RESULT_NOISE = Regex("기본적으로|시설.*추가|보유\\s*중인\\s*시설", RegexOption.IGNORE_CASE)
    }
}
