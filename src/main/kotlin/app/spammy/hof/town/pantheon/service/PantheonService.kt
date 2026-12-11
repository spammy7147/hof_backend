package app.spammy.hof.town.pantheon.service

import app.spammy.hof.common.error.ApiException
import app.spammy.hof.common.error.ErrorCode
import app.spammy.hof.town.common.model.TownActionRequest
import app.spammy.hof.town.common.model.TownFeatureId
import app.spammy.hof.town.common.parser.HofResultParser
import app.spammy.hof.town.common.service.TownAuthenticatedExecutor
import app.spammy.hof.town.common.service.TownLocationResolver
import app.spammy.hof.town.common.service.TownObservedAction
import app.spammy.hof.town.fishing.dto.TownActionResultResponse
import app.spammy.hof.town.pantheon.dto.*
import app.spammy.hof.town.pantheon.model.PantheonDetailSnapshot
import app.spammy.hof.town.pantheon.model.ShrineAction
import app.spammy.hof.town.pantheon.parser.PantheonParser
import org.springframework.stereotype.Service

@Service
class PantheonService(
    private val executor: TownAuthenticatedExecutor,
    private val locations: TownLocationResolver,
    private val parser: PantheonParser,
    private val resultParser: HofResultParser = HofResultParser(),
) {
    fun street(accountId: Long, catalogOnly: Boolean = false): PantheonStreetResponse {
        val street = loadStreet(accountId)
        if (catalogOnly) return PantheonStreetResponse.from(street, emptyMap())
        val actions = street.shrines.associate { shrine ->
            shrine.id to executor.loadProjected(accountId, shrine.detailUrl) { html, finalUrl, page ->
                parser.parseDetail(shrine.id, html, finalUrl, page).actions
            }
        }
        return PantheonStreetResponse.from(street, actions)
    }

    fun detail(accountId: Long, shrineId: String): PantheonDetailResponse {
        val shrine = loadStreet(accountId).shrines.singleOrNull { it.id == shrineId }
            ?: invalid("현재 HOF 신전 거리에서 해당 신전을 찾지 못했습니다.")
        val detail = executor.loadProjected(accountId, shrine.detailUrl) { html, finalUrl, page ->
            parser.parseDetail(shrine.id, html, finalUrl, page)
        }
        return PantheonDetailResponse.from(detail)
    }

    fun action(accountId: Long, shrineId: String, request: PantheonActionRequest): PantheonDetailResponse {
        var beforeDetail: PantheonDetailSnapshot? = null
        var selectedActionType: ShrineAction? = null
        val projected = executor.executeNestedObservedActionProjected(
            accountId = accountId,
            rootPageUrl = streetUrl(),
            resolveDetailUrl = { html, finalUrl, _ ->
                parser.parseStreet(html, finalUrl).shrines.singleOrNull { it.id == shrineId }?.detailUrl
                    ?: invalid("현재 HOF 신전 거리에서 해당 신전을 찾지 못했습니다.")
            },
            resolveAction = { html, finalUrl, page ->
                val detail = parser.parseDetail(shrineId, html, finalUrl, page)
                beforeDetail = detail
                val action = detail.actions.singleOrNull { it.id == request.actionId }
                    ?: invalid("현재 이 신전에서 해당 동작을 확인할 수 없습니다.")
                selectedActionType = action.type
                when {
                    action.formActionId != null -> TownObservedAction.Form(TownActionRequest(action.formActionId))
                    action.query != null -> TownObservedAction.Link(action.query)
                    else -> invalid("현재 HOF 신전 동작을 안전하게 확인하지 못했습니다.")
                }
            },
            projector = { html, finalUrl, result, page ->
                val parsedResult = resultParser.parseWithBareFallback(html, result, PANTHEON_RESULT_SIGNAL, PANTHEON_RESULT_NOISE)
                parser.parseDetail(shrineId, html, finalUrl, page, parsedResult)
            },
        )
        val response = PantheonDetailResponse.from(projected)
        if (response.result?.status != "UNKNOWN") return response
        val previous = beforeDetail
        return when {
            selectedActionType == ShrineAction.CHECK_DOCTRINE && projected.complete -> response.copy(
                result = TownActionResultResponse(
                    status = "INFORMATIONAL",
                    messages = listOfNotNull(projected.description?.takeIf(String::isNotBlank))
                        .ifEmpty { listOf("신전 교리를 확인했습니다.") },
                    items = emptyList(),
                    refreshRequired = false,
                ),
            )
            projected.complete && previous != null &&
                (projected.relation != previous.relation || projected.actions != previous.actions) -> response.copy(
                result = TownActionResultResponse("SUCCESS", listOf("신전 동작을 완료했습니다."), emptyList(), refreshRequired = false),
            )
            else -> response
        }
    }

    private fun loadStreet(accountId: Long) = executor.loadProjected(accountId, streetUrl()) { html, finalUrl, _ ->
        parser.parseStreet(html, finalUrl)
    }
    private fun streetUrl() = locations.resolve(TownFeatureId.PANTHEON).url
    private fun invalid(message: String): Nothing = throw ApiException(ErrorCode.INVALID_REQUEST, message)

    private companion object {
        val PANTHEON_RESULT_SIGNAL = Regex("기부|헌금|구입|구매|획득|축복|신앙|성공|실패|완료|부족|불가능|없습니다", RegexOption.IGNORE_CASE)
        val PANTHEON_RESULT_NOISE = Regex("섬기는\\s*신|주관하는\\s*영역|신전\\s*거리|선택해", RegexOption.IGNORE_CASE)
    }
}
