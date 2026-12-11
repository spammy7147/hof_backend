package app.spammy.hof.town.crafting.service

import app.spammy.hof.common.error.ApiException
import app.spammy.hof.common.error.ErrorCode
import app.spammy.hof.town.common.model.*
import app.spammy.hof.town.common.parser.HofResultParser
import app.spammy.hof.town.common.service.TownAuthenticatedExecutor
import app.spammy.hof.town.common.service.TownLocationResolver
import app.spammy.hof.town.crafting.dto.*
import app.spammy.hof.town.crafting.model.*
import app.spammy.hof.town.crafting.parser.CraftingPageParser
import app.spammy.hof.town.fishing.dto.TownActionResultResponse
import org.springframework.stereotype.Service

@Service
class CraftingService(
    private val executor: TownAuthenticatedExecutor,
    private val locations: TownLocationResolver,
    private val parser: CraftingPageParser,
    private val resultParser: HofResultParser = HofResultParser(),
) {
    fun load(accountId: Long, mode: CraftingMode): CraftingResponse = executor.loadProjected(accountId, url(mode)) { html, finalUrl, page ->
        CraftingResponse.from(parser.parse(mode, html, finalUrl, page))
    }

    fun loadCategory(accountId: Long, mode: CraftingMode, categoryCandidateId: String): CraftingResponse {
        if (mode == CraftingMode.CLARIS || categoryCandidateId.startsWith("catalog_type_create:") ||
            mode in setOf(CraftingMode.REFINE, CraftingMode.VETERAN) && categoryCandidateId.startsWith("list_type:")) {
            return executor.loadProjected(accountId, url(mode)) { html, finalUrl, page ->
                CraftingResponse.from(parser.parse(mode, html, finalUrl, page, categoryCandidateId = categoryCandidateId))
            }
        }
        return executor.loadSelectedOptionProjected(
            accountId = accountId,
            pageUrl = url(mode),
            actionId = { html, finalUrl, page ->
                parser.parse(mode, html, finalUrl, page).actionId
                    ?: invalid("현재 HOF 품목 분류 양식을 찾지 못했습니다.")
            },
            optionCandidateId = categoryCandidateId,
            requiredOptionField = categoryField(mode),
            requiredFormSubmitField = submitField(mode),
            excludedActionFields = categoryTransitionActionFields(mode),
        ) { html, finalUrl, page ->
            val snapshot = parser.parse(mode, html, finalUrl, page)
            if (snapshot.currentCategoryId != categoryCandidateId) {
                invalid("HOF가 요청한 품목 분류로 전환하지 않았습니다. 목록을 새로고침해 주세요.")
            }
            CraftingResponse.from(snapshot)
        }
    }

    fun startWorkbase(accountId: Long, request: WorkbaseStartRequest): CraftingResponse = executeItemT(
        accountId, CraftingMode.WORKBASE, request.candidateId, request.categoryCandidateId, request.quantity,
    )

    fun completeWorkbase(accountId: Long): CraftingResponse {
        val pageUrl = url(CraftingMode.WORKBASE)
        var resultWasReady = false
        return executor.executeProjected(
            accountId = accountId,
            pageUrl = pageUrl,
            resolveAction = { html, finalUrl, page ->
                val snapshot = parser.parse(CraftingMode.WORKBASE, html, finalUrl, page)
                val actionId = snapshot.completionActionId ?: invalid("현재 수령할 수 있는 작업장 제작 결과가 없습니다.")
                resultWasReady = snapshot.activeJob?.remainingSeconds == 0
                TownActionRequest(actionId)
            },
        ) { html, finalUrl, result, page ->
            val parsedResult = resultParser.parseWithBareFallback(html, result, CRAFTING_RESULT_SIGNAL, CRAFTING_RESULT_NOISE)
            val observedResult = TownActionResultResponse.from(parsedResult)
            val after = parser.parse(CraftingMode.WORKBASE, html, finalUrl, page)
            val workbaseVerified = finalUrl == pageUrl && after.actionId != null && after.completionActionId != null
            val receiptMessage = parsedResult.messages.firstOrNull(WORKBASE_RECEIPT::containsMatchIn)
            val readyJobCleared = resultWasReady && after.workbaseIdleObserved && after.activeJob == null
            val completionResult = when {
                observedResult.status == "FAILURE" -> observedResult
                workbaseVerified && (receiptMessage != null || readyJobCleared) -> observedResult.copy(
                    status = "SUCCESS",
                    messages = listOf(receiptMessage ?: "작업장 제작 결과를 수령했습니다."),
                    refreshRequired = false,
                )
                else -> TownActionResultResponse("UNKNOWN", emptyList(), emptyList())
            }
            CraftingResponse.from(after).copy(result = completionResult)
        }
    }

    fun craftClaris(accountId: Long, request: ClarisCraftRequest): CraftingResponse {
        val mode = CraftingMode.CLARIS
        var beforeHistory: List<String> = emptyList()
        return executor.executeMaterializedResolvedProjectedWithScalars(
            accountId = accountId,
            pageUrl = url(mode),
            requiredScalarFields = setOf("ItemT", "amount"),
            requiredSubmitField = "Create",
            requiredSyntheticFields = setOf("ItemNo", "list_type"),
            materialize = { html, finalUrl -> parser.materializeClarisHtml(html, finalUrl, request.categoryCandidateId) },
            resolve = { html, finalUrl, page ->
                val snapshot = parser.parse(mode, html, finalUrl, page, categoryCandidateId = request.categoryCandidateId)
                beforeHistory = snapshot.history
                validateCategory(snapshot, request.categoryCandidateId)
                val row = validateRow(snapshot, request.candidateId)
                validateQuantity(request.quantity, snapshot)
                TownActionRequest(
                    snapshot.actionId ?: invalid("현재 HOF 클라리스 제작 양식을 찾지 못했습니다."),
                    listOf(TownActionSelection(row.id)),
                ) to mapOf(
                    "ItemT" to (row.itemT ?: invalid("현재 품목의 HOF ItemT 계약을 안전하게 확인하지 못했습니다.")),
                    "amount" to request.quantity.toString(),
                )
            },
        ) { html, finalUrl, result, page ->
            projectCraftingResult(mode, html, finalUrl, result, page, beforeHistory, categoryCandidateId = request.categoryCandidateId)
        }
    }

    fun refine(accountId: Long, mode: CraftingMode, request: RefineRequest): CraftingResponse {
        require(mode == CraftingMode.REFINE || mode == CraftingMode.VETERAN)
        var beforeHistory: List<String> = emptyList()
        val resolve: (String, String, ParsedTownPage) -> TownActionRequest = { html, finalUrl, page ->
            val snapshot = parser.parse(mode, html, finalUrl, page, categoryCandidateId = request.categoryCandidateId)
            beforeHistory = snapshot.history
            validateCategory(snapshot, request.categoryCandidateId)
            validateRow(snapshot, request.candidateId)
            val countId = snapshot.refineCountCandidateIds[request.refineCount]
                ?: invalid("현재 HOF가 허용하는 제련 횟수를 다시 선택해 주세요.")
            val selections = mutableListOf(
                TownActionSelection(request.candidateId),
                TownActionSelection(countId),
            )
            if (page.forms.firstOrNull { it.actionId == snapshot.actionId }?.candidates?.any { it.id == request.categoryCandidateId } == true) {
                selections += TownActionSelection(request.categoryCandidateId)
            }
            if (mode == CraftingMode.VETERAN) {
                selections += TownActionSelection(snapshot.timesADefaultCandidateId
                    ?: invalid("현재 장로대장간의 기본 제련 방식을 안전하게 확인하지 못했습니다."))
            }
            TownActionRequest(snapshot.actionId ?: invalid("현재 HOF 제련 양식을 찾지 못했습니다."), selections)
        }
        val project: (String, String, ParsedTownResult, ParsedTownPage) -> CraftingResponse = { html, finalUrl, result, page ->
            projectCraftingResult(mode, html, finalUrl, result, page, beforeHistory, categoryCandidateId = request.categoryCandidateId)
        }
        if (request.categoryCandidateId.startsWith("list_type:")) {
            return executor.executeMaterializedResolvedProjectedWithScalars(
                accountId = accountId,
                pageUrl = url(mode),
                requiredScalarFields = emptySet(),
                requiredSubmitField = "refine",
                requiredSyntheticFields = setOf("list_type"),
                requiredReplacedFields = setOf("item_no"),
                allowedAbsentRawReplacedFields = setOf("item_no"),
                materialize = { html, finalUrl -> parser.materializeRefineHtml(html, finalUrl, request.categoryCandidateId) },
                resolve = { html, finalUrl, page -> resolve(html, finalUrl, page) to emptyMap() },
                projector = project,
            )
        }
        return executor.executeProjected(accountId, url(mode), resolveAction = resolve, projector = project)
    }

    fun create(accountId: Long, request: CreateCraftRequest): CraftingResponse {
        val mode = CraftingMode.CREATE
        var beforeHistory: List<String> = emptyList()
        return executeCrafting(
            accountId = accountId,
            mode = mode,
            categoryCandidateId = request.categoryCandidateId,
            resolve = { html, finalUrl, page ->
                val snapshot = parser.parse(mode, html, finalUrl, page, categoryCandidateId = request.categoryCandidateId)
                beforeHistory = snapshot.history
                validateCategory(snapshot, request.categoryCandidateId)
                val recipe = validateRow(snapshot, request.recipeCandidateId)
                validateQuantity(request.quantity, snapshot)
                val selections = mutableListOf(
                    TownActionSelection(recipe.id),
                )
                if (!request.categoryCandidateId.startsWith("catalog_type_create:")) selections += TownActionSelection(request.categoryCandidateId)
                request.additionalMaterialCandidateId?.let { id ->
                    if (snapshot.additionalMaterials.none { it.id == id && it.selectable }) invalid("현재 사용할 수 없는 추가 소재입니다.")
                    selections += TownActionSelection(id)
                }
                TownActionRequest(snapshot.actionId ?: invalid("현재 HOF 제작 양식을 찾지 못했습니다."), selections) to
                    mapOf("ItemT" to (recipe.itemT ?: invalid("현재 품목의 HOF ItemT 계약을 안전하게 확인하지 못했습니다.")), "amount" to request.quantity.toString())
            },
        ) { html, finalUrl, result, page ->
            projectCraftingResult(
                mode = mode,
                html = html,
                finalUrl = finalUrl,
                result = result,
                page = page,
                beforeHistory = beforeHistory,
                warningCode = if (request.additionalMaterialCandidateId == null) NO_ADDITIONAL_MATERIAL else null,
                categoryCandidateId = request.categoryCandidateId,
            )
        }
    }

    /** scalar는 executor 최신 GET에서 다시 검증되지만 값도 별도 GET이 아니라 opaque candidate의 관측값만 사용한다. */
    private fun executeItemT(
        accountId: Long,
        mode: CraftingMode,
        candidateId: String,
        categoryCandidateId: String,
        quantity: Int,
    ): CraftingResponse {
        var beforeHistory: List<String> = emptyList()
        return executeCrafting(
            accountId = accountId,
            mode = mode,
            categoryCandidateId = categoryCandidateId,
            resolve = { html, finalUrl, page ->
                val snapshot = parser.parse(mode, html, finalUrl, page, categoryCandidateId = categoryCandidateId)
                beforeHistory = snapshot.history
                validateCategory(snapshot, categoryCandidateId)
                val row = validateRow(snapshot, candidateId)
                validateQuantity(quantity, snapshot)
                TownActionRequest(
                    snapshot.actionId ?: invalid("현재 HOF 제작 양식을 찾지 못했습니다."),
                    listOfNotNull(TownActionSelection(candidateId),
                        TownActionSelection(categoryCandidateId).takeUnless { categoryCandidateId.startsWith("catalog_type_create:") }),
                ) to mapOf(
                    "ItemT" to (row.itemT ?: invalid("현재 품목의 HOF ItemT 계약을 안전하게 확인하지 못했습니다.")),
                    "amount" to quantity.toString(),
                )
            },
        ) { html, finalUrl, result, page ->
            projectCraftingResult(mode, html, finalUrl, result, page, beforeHistory, categoryCandidateId = categoryCandidateId)
        }
    }

    private fun projectCraftingResult(
        mode: CraftingMode,
        html: String,
        finalUrl: String,
        result: ParsedTownResult,
        page: ParsedTownPage,
        beforeHistory: List<String>,
        warningCode: String? = null,
        categoryCandidateId: String? = null,
    ): CraftingResponse {
        val parsedResult = resultParser.parseWithBareFallback(html, result, CRAFTING_RESULT_SIGNAL, CRAFTING_RESULT_NOISE)
        val after = parser.parse(mode, html, finalUrl, page, parsedResult, warningCode = warningCode, categoryCandidateId = categoryCandidateId)
        val response = CraftingResponse.from(after)
        if (response.result?.status != "UNKNOWN") return response
        val addedHistory = after.history.drop(beforeHistory.size).ifEmpty {
            after.history.filterNot { it in beforeHistory }
        }
        return when {
            addedHistory.isNotEmpty() -> response.copy(
                result = TownActionResultResponse.from(ParsedTownResult(addedHistory, emptyList())).copy(refreshRequired = false),
            )
            mode == CraftingMode.WORKBASE && after.activeJob != null -> response.copy(
                result = TownActionResultResponse("SUCCESS", listOf(after.activeJob.label), emptyList(), refreshRequired = false),
            )
            else -> response
        }
    }

    private fun executeCrafting(
        accountId: Long,
        mode: CraftingMode,
        categoryCandidateId: String,
        resolve: (String, String, ParsedTownPage) -> Pair<TownActionRequest, Map<String, String>>,
        project: (String, String, ParsedTownResult, ParsedTownPage) -> CraftingResponse,
    ): CraftingResponse = if (categoryCandidateId.startsWith("catalog_type_create:")) {
        executor.executeMaterializedResolvedProjectedWithScalars(
            accountId = accountId,
            pageUrl = url(mode),
            requiredScalarFields = setOf("ItemT", "amount"),
            requiredSubmitField = "Create",
            requiredSyntheticFields = setOf("list_type"),
            requiredReplacedFields = setOf("ItemNo"),
            allowedAbsentRawReplacedFields = setOf("ItemNo"),
            materialize = { html, finalUrl -> parser.materializeCraftingHtml(mode, html, finalUrl, categoryCandidateId) },
            resolve = resolve,
            projector = project,
        )
    } else {
        executor.executeResolvedProjectedWithScalars(
            accountId = accountId,
            pageUrl = url(mode),
            requiredScalarFields = setOf("ItemT", "amount"),
            requiredSubmitField = "Create",
            resolve = resolve,
            projector = project,
        )
    }

    private fun validateRow(snapshot: CraftingSnapshot, candidateId: String): CraftingRow =
        snapshot.rows.singleOrNull { it.id == candidateId && it.selectable }
            ?: invalid("현재 선택할 수 없는 품목입니다. 목록을 갱신해 주세요.")

    private fun validateCategory(snapshot: CraftingSnapshot, categoryCandidateId: String) {
        if (snapshot.categoryCandidateId != categoryCandidateId) invalid("현재 표시된 품목 분류를 다시 확인해 주세요.")
    }

    private fun validateQuantity(quantity: Int, snapshot: CraftingSnapshot) {
        if (quantity !in snapshot.minQuantity..snapshot.maxQuantity) {
            invalid("수량은 ${snapshot.minQuantity}~${snapshot.maxQuantity} 사이여야 합니다.")
        }
    }

    private fun url(mode: CraftingMode) = locations.resolve(when (mode) {
        CraftingMode.WORKBASE -> TownFeatureId.WORKBASE
        CraftingMode.CLARIS -> TownFeatureId.SEWING_SHOP
        CraftingMode.REFINE -> TownFeatureId.REFINE_WORKSHOP
        CraftingMode.CREATE -> TownFeatureId.CREATE_WORKSHOP
        CraftingMode.VETERAN -> TownFeatureId.VETERAN_SMITHY
    }).url

    private fun categoryField(mode: CraftingMode) = when (mode) {
        CraftingMode.WORKBASE, CraftingMode.CLARIS, CraftingMode.CREATE -> "type_create"
        CraftingMode.REFINE, CraftingMode.VETERAN -> "type"
    }

    private fun submitField(mode: CraftingMode) = when (mode) {
        CraftingMode.WORKBASE, CraftingMode.CLARIS, CraftingMode.CREATE -> "Create"
        CraftingMode.REFINE, CraftingMode.VETERAN -> "refine"
    }

    private fun categoryTransitionActionFields(mode: CraftingMode) = when (mode) {
        CraftingMode.WORKBASE, CraftingMode.CLARIS, CraftingMode.CREATE ->
            setOf("Create", "ItemNo", "ItemT", "amount", "AddMaterial")
        CraftingMode.REFINE, CraftingMode.VETERAN ->
            setOf("refine", "item_no", "timesA", "timesB")
    }

    private fun invalid(message: String): Nothing = throw ApiException(ErrorCode.INVALID_REQUEST, message)

    private companion object {
        val WORKBASE_RECEIPT = Regex("제작\\s*결과(?:를|가)?\\s*(?:수령했습니다|받았습니다)")
        val CRAFTING_RESULT_SIGNAL = Regex("제작|제련|완성|획득|수령|시작|성공|실패|완료|부족|불가능|없습니다|소멸|파괴|강화|지불", RegexOption.IGNORE_CASE)
        val CRAFTING_RESULT_NOISE = Regex("제작공방|제련공방|장로대장간|재봉실|작업장|목록|선택해|주의사항", RegexOption.IGNORE_CASE)
    }
}
