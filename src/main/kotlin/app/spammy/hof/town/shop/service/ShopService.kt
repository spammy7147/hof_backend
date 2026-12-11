package app.spammy.hof.town.shop.service

import app.spammy.hof.common.error.ApiException
import app.spammy.hof.common.error.ErrorCode
import app.spammy.hof.external.parser.HofMainStatusParser
import app.spammy.hof.town.common.model.TownActionRequest
import app.spammy.hof.town.common.model.TownActionSelection
import app.spammy.hof.town.common.model.TownFeatureId
import app.spammy.hof.town.common.model.ParsedTownPage
import app.spammy.hof.town.common.model.TownSelectionType
import app.spammy.hof.town.common.parser.HofResultParser
import app.spammy.hof.town.common.service.TownAuthenticatedExecutor
import app.spammy.hof.town.common.service.TownLocationResolver
import app.spammy.hof.town.fishing.dto.TownActionResultResponse
import app.spammy.hof.town.shop.catalog.ShopId
import app.spammy.hof.town.shop.dto.CombineRequest
import app.spammy.hof.town.shop.dto.CombineResponse
import app.spammy.hof.town.shop.dto.PurchaseRequest
import app.spammy.hof.town.shop.dto.SellRequest
import app.spammy.hof.town.shop.dto.SellResponse
import app.spammy.hof.town.shop.dto.ShopItemResponse
import app.spammy.hof.town.shop.dto.ShopResponse
import app.spammy.hof.town.shop.parser.ShopPageParser
import org.springframework.stereotype.Service

@Service
class ShopService(
    private val executor: TownAuthenticatedExecutor,
    private val locationResolver: TownLocationResolver,
    private val parser: ShopPageParser,
    private val resultParser: HofResultParser = HofResultParser(),
    private val statusParser: HofMainStatusParser = HofMainStatusParser(),
) {
    /** 모든 상점은 입장할 때마다 로그인 사용자의 최신 HOF 목록을 읽는다. */
    fun loadShop(accountId: Long, shopId: ShopId): ShopResponse = loadLiveCatalog(accountId, shopId)

    fun purchase(accountId: Long, shopId: ShopId, request: PurchaseRequest): ShopResponse {
        ensureUnique(request.items.map { it.itemId })
        val url = locationResolver.resolve(feature(shopId)).url
        var beforeFunds: Long? = null
        val result = executor.executeProjected(
            accountId = accountId,
            pageUrl = url,
            resolveAction = { html, _, page ->
                beforeFunds = statusParser.parse(html).funds
                val form = parser.purchaseForm(page)
                    ?.takeIf { current -> request.items.all { line -> current.candidates.any { it.id == line.itemId } } }
                    ?: invalid("상점 구매 양식이 변경되었습니다. 목록을 새로 확인해 주세요.")
                TownActionRequest(form.actionId, request.items.map { TownActionSelection(it.itemId, it.quantity) })
            },
        ) { html, _, actionResult, page ->
            val parsedResult = resultParser.parseWithBareFallback(html, actionResult, SHOP_RESULT_SIGNAL, SHOP_RESULT_NOISE)
            val mapped = TownActionResultResponse.from(parsedResult)
            val resolvedResult = if (mapped.status == "UNKNOWN") {
                val afterFunds = statusParser.parse(html).funds
                if (beforeFunds != null && afterFunds != null && afterFunds < beforeFunds!!) {
                    TownActionResultResponse("SUCCESS", listOf("선택한 품목을 구입했습니다."), emptyList(), refreshRequired = false)
                } else {
                    mapped
                }
            } else {
                mapped
            }
            liveCatalog(shopId, page).copy(result = resolvedResult)
        }
        return result
    }

    fun loadSell(accountId: Long): SellResponse = executor.loadProjected(
        accountId, resolveLocation(accountId, TownFeatureId.SELL),
    ) { _, _, page -> parser.parseSell(page) }

    fun sell(accountId: Long, request: SellRequest): SellResponse {
        ensureUnique(request.items.map { it.candidateId })
        val url = resolveLocation(accountId, TownFeatureId.SELL)
        var beforeFunds: Long? = null
        var beforeQuantities: Map<String, Int?> = emptyMap()
        return executor.executeProjected(
            accountId = accountId,
            pageUrl = url,
            resolveAction = { html, _, page ->
                beforeFunds = statusParser.parse(html).funds
                val ids = request.items.map { it.candidateId }.toSet()
                beforeQuantities = parser.parseSell(page).items.filter { it.id in ids }.associate { it.id to it.quantity }
                val form = parser.sellForm(page, ids) ?: invalid("현재 판매할 수 없는 품목이 포함되어 있습니다.")
                TownActionRequest(form.actionId, request.items.map { TownActionSelection(it.candidateId, it.quantity) })
            },
        ) { html, _, result, page ->
            val after = parser.parseSell(page)
            val parsedResult = resultParser.parseWithBareFallback(html, result, SHOP_RESULT_SIGNAL, SHOP_RESULT_NOISE)
            val mapped = TownActionResultResponse.from(parsedResult)
            val resolvedResult = if (mapped.status == "UNKNOWN") {
                val afterById = after.items.associateBy { it.id }
                val inventoryReduced = beforeQuantities.any { (id, prevQty) ->
                    val curr = afterById[id]
                    curr == null || (prevQty != null && curr.quantity != null && curr.quantity < prevQty)
                }
                val afterFunds = statusParser.parse(html).funds
                val fundsIncreased = beforeFunds != null && afterFunds != null && afterFunds > beforeFunds!!
                if (inventoryReduced || fundsIncreased) {
                    TownActionResultResponse("SUCCESS", listOf("선택한 품목을 판매했습니다."), emptyList(), refreshRequired = false)
                } else {
                    mapped
                }
            } else {
                mapped
            }
            after.copy(result = resolvedResult)
        }
    }

    fun loadCombine(accountId: Long): CombineResponse = executor.loadProjected(
        accountId, resolveLocation(accountId, TownFeatureId.COMBINE),
    ) { _, _, page -> parser.parseCombine(page) }

    fun combine(accountId: Long, request: CombineRequest): CombineResponse {
        val allIds = listOf(request.primaryCandidateId) + request.secondaryCandidateIds
        val url = resolveLocation(accountId, TownFeatureId.COMBINE)
        var beforePrimaryQty: Int? = null
        return executor.executeProjected(
            accountId = accountId,
            pageUrl = url,
            resolveAction = { _, _, page ->
                val form = parser.combineForm(page) ?: invalid("조합 양식을 찾지 못했습니다.")
                beforePrimaryQty = parser.parseCombine(page).primary.singleOrNull { it.id == request.primaryCandidateId }?.quantity
                val groups = form.candidates.filter { it.selectionType == TownSelectionType.SELECT }
                    .groupBy { it.inputName }.values.toList()
                if (groups.size < 4 || groups[0].none { it.id == request.primaryCandidateId } ||
                    request.secondaryCandidateIds.indices.any { index -> groups[index + 1].none { it.id == request.secondaryCandidateIds[index] } }
                ) invalid("현재 조합 소재에서 선택할 수 없는 항목입니다.")
                TownActionRequest(
                    form.actionId,
                    allIds.mapIndexed { index, id -> TownActionSelection(id, if (index == 0) request.quantity else 1) },
                )
            },
        ) { html, _, result, page ->
            val after = parser.parseCombine(page)
            val parsedResult = resultParser.parseWithBareFallback(html, result, SHOP_RESULT_SIGNAL, SHOP_RESULT_NOISE)
            val mapped = TownActionResultResponse.from(parsedResult)
            val resolvedResult = if (mapped.status == "UNKNOWN") {
                val afterPrimary = after.primary.singleOrNull { it.id == request.primaryCandidateId }
                val consumed = beforePrimaryQty != null && (afterPrimary == null || (afterPrimary.quantity != null && afterPrimary.quantity < beforePrimaryQty!!))
                if (consumed) {
                    TownActionResultResponse("SUCCESS", listOf("아이템 조합을 완료했습니다."), emptyList(), refreshRequired = false)
                } else {
                    mapped
                }
            } else {
                mapped
            }
            after.copy(result = resolvedResult)
        }
    }

    private fun loadLiveCatalog(accountId: Long, shopId: ShopId): ShopResponse {
        val url = locationResolver.resolve(feature(shopId)).url
        return executor.loadProjected(accountId, url) { _, _, page -> liveCatalog(shopId, page) }
    }

    private fun liveCatalog(shopId: ShopId, page: ParsedTownPage): ShopResponse = ShopResponse(
        shopId = shopId.pathValue,
        items = parser.parseCatalog(page).map { item ->
            ShopItemResponse(item.itemKey, item.name, true, item.description, price = item.price, type = item.type)
        },
        stale = parser.purchaseForm(page) == null,
        lastVerifiedAt = null,
    )

    private fun feature(shopId: ShopId) = when (shopId) {
        ShopId.GENERAL -> TownFeatureId.GENERAL_STORE
        ShopId.SUNDRIES -> TownFeatureId.SUNDRIES_STORE
        ShopId.DARK -> TownFeatureId.DARK_STORE
    }
    /** 미확인 메뉴는 인증된 마을 entry의 공개 menu 링크만 발견·캐시한다. */
    private fun resolveLocation(accountId: Long, featureId: TownFeatureId): String = try {
        locationResolver.resolve(featureId).url
    } catch (error: ApiException) {
        if (error.errorCode != ErrorCode.RESOURCE_NOT_FOUND) throw error
        executor.loadProjected(accountId, TOWN_ENTRY_URL) { html, _, _ ->
            locationResolver.resolve(featureId, html).url
        }
    }
    private fun ensureUnique(ids: List<String>) {
        if (ids.distinct().size != ids.size) invalid("같은 품목을 중복 제출할 수 없습니다.")
    }
    private fun invalid(message: String): Nothing = throw ApiException(ErrorCode.INVALID_REQUEST, message)

    private companion object {
        const val TOWN_ENTRY_URL = "https://hof.zerosic.com/index.php?menu=town"
        val SHOP_RESULT_SIGNAL = Regex("구입|구매|판매|조합|획득|지불|성공|실패|완료|부족|불가능|없습니다|소지금|Funds", RegexOption.IGNORE_CASE)
        val SHOP_RESULT_NOISE = Regex("상점|목록|선택해|주의사항|조합할\\s*아이템", RegexOption.IGNORE_CASE)
    }
}
