package app.spammy.hof.town.common.service

import app.spammy.hof.external.parser.HofHtmlParser
import app.spammy.hof.external.client.timeHofStage
import org.slf4j.LoggerFactory

import app.spammy.hof.account.repository.AccountQueryRepository
import app.spammy.hof.account.repository.CookieQueryRepository
import app.spammy.hof.account.entity.HofAccountEntity
import app.spammy.hof.common.error.ApiException
import app.spammy.hof.common.error.ErrorCode
import app.spammy.hof.external.client.AccountHofGateway
import app.spammy.hof.external.client.DeferredCharacterRosterHofResponse
import app.spammy.hof.external.client.DeferredCharacterRosterRequestException
import app.spammy.hof.external.client.HofRequestFactory
import app.spammy.hof.external.model.HofHttpResponse
import app.spammy.hof.external.model.HofRequestOrigin
import app.spammy.hof.external.model.HofFormField
import app.spammy.hof.external.parser.LoginStateParser
import app.spammy.hof.town.common.model.ExecutedTownAction
import app.spammy.hof.town.common.model.ParsedTownForm
import app.spammy.hof.town.common.model.ParsedTownPage
import app.spammy.hof.town.common.model.TownActionRequest
import app.spammy.hof.town.common.model.TownActionSelection
import app.spammy.hof.town.common.model.TownSelectionType
import app.spammy.hof.town.common.parser.HofFormParser
import app.spammy.hof.town.common.parser.HofResultParser
import java.time.Instant
import org.springframework.stereotype.Service

sealed interface TownObservedAction {
    data class Form(val request: TownActionRequest) : TownObservedAction
    data class Link(val query: List<HofFormField>) : TownObservedAction
}

/** 다단계 HOF 명령의 각 실제 POST에 실행 권한 경계를 적용한다. */
fun interface TownSubmissionBoundary {
    fun submit(submission: () -> HofHttpResponse): HofHttpResponse
}

/**
 * 계정 쿠키로 HOF 마을 페이지를 읽고, 실행 직전 다시 파싱한 form만 제출한다.
 *
 * 세션 재인증 재시도는 기존 [app.spammy.hof.account.service.HofSessionRecoveryService]를 사용하는
 * controller 경계가 담당한다. 이 타입은 로그인 form을 감지하면 명시적으로 세션 만료를 보고한다.
 */
@Service
class TownAuthenticatedExecutor(
    private val accountQueryRepository: AccountQueryRepository,
    private val cookieQueryRepository: CookieQueryRepository,
    private val requestFactory: HofRequestFactory,
    private val gateway: AccountHofGateway,
    private val loginStateParser: LoginStateParser,
    private val formParser: HofFormParser,
    private val resultParser: HofResultParser,
    private val actionGuard: TownActionGuard,
    private val mutationFence: AccountHofMutationFence,
) {
    private val log = LoggerFactory.getLogger(javaClass)

    /** 여러 GET/POST가 한 의미 명령인 경우 같은 계정의 다른 변경이 중간에 끼어들지 않게 한다. */
    fun <T> executeAccountSequence(accountId: Long, sequence: () -> T): T =
        withAccountActionFence(accountId, sequence)

    /** HOF 원격 요청 없이 로그인 사용자의 저장된 HOF 계정과 세션 쿠키 존재 여부만 확인한다. */
    fun requireSession(accountId: Long) {
        authenticatedContext(accountId)
    }

    fun load(
        accountId: Long,
        pageUrl: String,
        origin: HofRequestOrigin = HofRequestOrigin.INTERACTIVE,
    ): ParsedTownPage {
        val context = authenticatedContext(accountId)
        val response = executeAuthenticated(context.account, requestFactory.townPage(pageUrl, origin), context.cookies)
        return formParser.parse(response.body, response.finalUrl)
    }

    /** 원문은 service 경계를 벗어나지 않고 기능 parser에만 전달한다. */
    fun <T> loadProjected(
        accountId: Long,
        pageUrl: String,
        origin: HofRequestOrigin = HofRequestOrigin.INTERACTIVE,
        projector: (html: String, finalUrl: String, page: ParsedTownPage) -> T,
    ): T {
        val context = authenticatedContext(accountId)
        val response = executeAuthenticated(context.account, requestFactory.townPage(pageUrl, origin), context.cookies)
        val page = timeHofStage(log, accountId, "town.formParse") { formParser.parse(response.body, response.finalUrl) }
        return timeHofStage(log, accountId, "town.projection") { projector(response.body, response.finalUrl, page) }
    }

    /** 같은 process의 바로 뒤 연속 행동이 이 GET의 form과 cookie chain을 한 번만 소비할 수 있게 한다. */
    fun <T> loadContinuableProjected(
        accountId: Long,
        pageUrl: String,
        origin: HofRequestOrigin,
        projector: (html: String, finalUrl: String, page: ParsedTownPage) -> T,
    ): TownProjectedObservation<T> {
        val observed = mutationFence.observe(accountId) { AccountHofGateway.withCookieChain(accountId) { responseCookies ->
            val context = authenticatedContext(accountId)
            val response = executeAuthenticated(
                context.account,
                requestFactory.townPage(pageUrl, origin),
                context.cookies,
            )
            val page = timeHofStage(log, accountId, "town.formParse") { formParser.parse(response.body, response.finalUrl) }
            ContinuableProjection(
                value = timeHofStage(log, accountId, "town.projection") { projector(response.body, response.finalUrl, page) },
                account = context.account,
                cookies = context.cookies + response.setCookies + responseCookies,
                html = response.body,
                finalUrl = response.finalUrl,
                page = page,
            )
        } }
        return TownProjectedObservation(
            observed.value.value,
            TownObservedPageContinuation(
                account = observed.value.account,
                pageUrl = pageUrl,
                html = observed.value.html,
                finalUrl = observed.value.finalUrl,
                page = observed.value.page,
                cookies = observed.value.cookies,
                fenceRevision = observed.revision,
            ),
        )
    }

    /** 위험 identity 명령 검증용 읽기다. 검증이 끝나기 전에 generic roster projection을 실행하지 않는다. */
    fun <T> loadProjectedWithoutCharacterRosterObservation(
        accountId: Long,
        pageUrl: String,
        origin: HofRequestOrigin = HofRequestOrigin.INTERACTIVE,
        projector: (html: String, finalUrl: String, page: ParsedTownPage) -> T,
    ): T {
        val context = authenticatedContext(accountId)
        val deferred = executeAuthenticatedWithoutCharacterRosterObservation(
            context.account,
            requestFactory.townPage(pageUrl, origin),
            context.cookies,
        )
        val response = deferred.response
        val page = timeHofStage(log, accountId, "town.formParse") { formParser.parse(response.body, response.finalUrl) }
        return timeHofStage(log, accountId, "town.projection") { projector(response.body, response.finalUrl, page) }
    }

    /**
     * 최신 GET에 실제 존재하는 링크를 기능 parser가 opaque query로 해석한 뒤 같은 계정 fence 안에서 한 번 실행한다.
     * 임의 URL은 받지 않고 호출자가 선언한 query 이름 집합과 정확히 일치할 때만 HOF same-origin GET을 허용한다.
     */
    fun <T> executeObservedGetProjected(
        accountId: Long,
        pageUrl: String,
        requiredQueryFields: Set<String>,
        origin: HofRequestOrigin = HofRequestOrigin.INTERACTIVE,
        resolveQuery: (html: String, finalUrl: String, page: ParsedTownPage) -> List<HofFormField>,
        projector: (html: String, finalUrl: String, result: app.spammy.hof.town.common.model.ParsedTownResult, page: ParsedTownPage) -> T,
    ): T = withAccountActionFence(accountId) {
        require(requiredQueryFields.isNotEmpty() && requiredQueryFields.size <= 8)
        val context = authenticatedContext(accountId)
        val current = executeAuthenticated(
            context.account,
            requestFactory.townPage(pageUrl, origin),
            context.cookies,
        )
        val currentPage = formParser.parse(current.body, current.finalUrl)
        val query = resolveQuery(current.body, current.finalUrl, currentPage)
        if (query.size != requiredQueryFields.size || query.map(HofFormField::name).toSet() != requiredQueryFields ||
            query.any { it.name.length > 80 || it.value.isBlank() || it.value.length > 500 }
        ) throw ApiException(ErrorCode.INVALID_REQUEST, "현재 HOF action을 안전하게 확인하지 못했습니다.")
        val actionResponse = executeAuthenticated(
            context.account,
            requestFactory.townObservedGet(pageUrl, query, origin),
            context.cookies + current.setCookies,
        )
        val result = resultParser.parse(actionResponse.body)
        val page = formParser.parse(actionResponse.body, actionResponse.finalUrl)
        timeHofStage(log, accountId, "town.projection") { projector(actionResponse.body, actionResponse.finalUrl, result, page) }
    }

    /**
     * 상위 목록에서 상세 링크를, 상세에서 최종 form/링크를 매번 다시 관측한 뒤 한 계정 fence 안에서 실행한다.
     * 클라이언트가 목록 또는 상세 URL/query/form 값을 공급하지 않으므로 오래된 화면이 새 대상을 잘못 실행하지 않는다.
     */
    fun <T> executeNestedObservedActionProjected(
        accountId: Long,
        rootPageUrl: String,
        origin: HofRequestOrigin = HofRequestOrigin.INTERACTIVE,
        resolveDetailUrl: (html: String, finalUrl: String, page: ParsedTownPage) -> String,
        resolveAction: (html: String, finalUrl: String, page: ParsedTownPage) -> TownObservedAction,
        projector: (
            html: String,
            finalUrl: String,
            result: app.spammy.hof.town.common.model.ParsedTownResult,
            page: ParsedTownPage,
        ) -> T,
    ): T = withAccountActionFence(accountId) {
        val context = authenticatedContext(accountId)
        val root = executeAuthenticated(
            context.account,
            requestFactory.townPage(rootPageUrl, origin),
            context.cookies,
        )
        val rootPage = formParser.parse(root.body, root.finalUrl)
        val detailUrl = resolveDetailUrl(root.body, root.finalUrl, rootPage)
        val detail = executeAuthenticated(
            context.account,
            requestFactory.townPage(detailUrl, origin),
            context.cookies + root.setCookies,
        )
        val detailPage = formParser.parse(detail.body, detail.finalUrl)
        val observed = resolveAction(detail.body, detail.finalUrl, detailPage)
        val actionResponse = when (observed) {
            is TownObservedAction.Form -> {
                val guarded = actionGuard.guard(detailPage, observed.request)
                executeAuthenticated(
                    context.account,
                    requestFactory.townForm(guarded.form.method, guarded.form.actionUrl, guarded.formEntries, origin),
                    context.cookies + root.setCookies + detail.setCookies,
                )
            }
            is TownObservedAction.Link -> {
                val query = observed.query
                if (query.isEmpty() || query.size > 8 || query.map(HofFormField::name).distinct().size != query.size ||
                    query.any { it.name.isBlank() || it.name.length > 80 || it.value.isBlank() || it.value.length > 500 }
                ) throw ApiException(ErrorCode.INVALID_REQUEST, "현재 HOF action 링크를 안전하게 확인하지 못했습니다.")
                executeAuthenticated(
                    context.account,
                    requestFactory.townObservedGet(detail.finalUrl, query, origin),
                    context.cookies + root.setCookies + detail.setCookies,
                )
            }
        }
        val result = resultParser.parse(actionResponse.body)
        val page = formParser.parse(actionResponse.body, actionResponse.finalUrl)
        timeHofStage(log, accountId, "town.projection") { projector(actionResponse.body, actionResponse.finalUrl, result, page) }
    }

    /**
     * 페이지의 select 변경만 HOF에 전달하고 그 응답을 읽는 비파괴 옵션 전환 경계다.
     *
     * 브라우저의 onchange 구현이나 임의 query를 재현하지 않는다. 최신 GET에서 관측한 동일 form의
     * opaque option만 허용하며, 실제 작업을 실행하는 submit/hidden action 필드는 전송하지 않는다.
     */
    fun <T> loadSelectedOptionProjected(
        accountId: Long,
        pageUrl: String,
        actionId: (String, String, ParsedTownPage) -> String,
        optionCandidateId: String,
        requiredOptionField: String,
        requiredFormSubmitField: String,
        excludedActionFields: Set<String>,
        projector: (html: String, finalUrl: String, page: ParsedTownPage) -> T,
    ): T = withAccountActionFence(accountId) {
        val current = loadActionPage(accountId, pageUrl, HofRequestOrigin.INTERACTIVE)
        val selected = selectOption(
            current,
            TownOptionSelection(optionCandidateId, requiredOptionField, requiredFormSubmitField, excludedActionFields, actionId),
        )
        timeHofStage(log, accountId, "town.projection") { projector(selected.html, selected.finalUrl, selected.page) }
    }

    /** 최신 분류 전환의 직접 응답에서 최종 행동을 선택하고 같은 작업권과 쿠키로 제출한다. */
    internal fun <T> executeSelectedOptionProjected(
        accountId: Long,
        pageUrl: String,
        selection: TownOptionSelection,
        resolveAction: (String, String, ParsedTownPage) -> TownActionRequest,
        projector: (String, String, app.spammy.hof.town.common.model.ParsedTownResult, ParsedTownPage) -> T,
    ): T = withAccountActionFence(accountId) { AccountHofGateway.withCookieChain(accountId) {
        val origin = HofRequestOrigin.INTERACTIVE
        val selected = selectOption(loadActionPage(accountId, pageUrl, origin), selection)
        submitProjected(selected, origin, resolveAction, projector, expectedSubmitField = selection.submitField)
    } }

    private fun selectOption(current: ContinuedObservedPage, selection: TownOptionSelection): ContinuedObservedPage {
        require(selection.field.isNotBlank() && selection.submitField.isNotBlank() && selection.submitField in selection.excludedActionFields)
        val formId = selection.resolveFormId(current.html, current.finalUrl, current.page) ?: return current
        val form = current.page.forms.singleOrNull { it.actionId == formId }
        if (form == null || form.submitFields.singleOrNull()?.name != selection.submitField) {
            throw ApiException(ErrorCode.INVALID_REQUEST, "현재 HOF 분류 양식이 변경되었습니다.")
        }
        val option = form.candidates.singleOrNull { it.id == selection.candidateId }
            ?.takeIf { it.inputName == selection.field && it.selectionType == TownSelectionType.SELECT }
            ?: throw ApiException(ErrorCode.INVALID_REQUEST, "현재 HOF에서 선택할 수 없는 분류입니다.")
        // hidden Create/refine 같은 관측된 action trigger도 기능별 denylist에 따라 전송하지 않는다.
        val entries = form.hiddenFields.filterNot { it.name in selection.excludedActionFields || it.name == option.inputName } +
            HofFormField(option.inputName, option.inputValue)
        val transitioned = executeAuthenticated(
            current.account,
            requestFactory.townForm(form.method, form.actionUrl, entries, HofRequestOrigin.INTERACTIVE),
            current.cookies,
        )
        return current.copy(
            cookies = current.cookies + transitioned.setCookies,
            html = transitioned.body,
            finalUrl = transitioned.finalUrl,
            page = formParser.parse(transitioned.body, transitioned.finalUrl),
        )
    }

    /**
     * 기능 parser가 최신 GET의 유일한 category select 이름까지 관측해야 하는 form을 위한 variant다.
     * field 이름을 API 입력이나 고정 추측으로 받지 않고, 같은 account fence 안의 opaque candidate에서 재확인한다.
     */
    fun <T> loadResolvedSelectedOptionProjected(
        accountId: Long,
        pageUrl: String,
        optionCandidateId: String,
        excludedActionFields: Set<String>,
        resolveContract: (html: String, finalUrl: String, page: ParsedTownPage) -> Triple<String, String, String>,
        projector: (html: String, finalUrl: String, page: ParsedTownPage) -> T,
    ): T = withAccountActionFence(accountId) {
        require(excludedActionFields.isNotEmpty())
        val context = authenticatedContext(accountId)
        val current = executeAuthenticated(
            context.account,
            requestFactory.townPage(pageUrl, HofRequestOrigin.INTERACTIVE),
            context.cookies,
        )
        val currentPage = formParser.parse(current.body, current.finalUrl)
        val (actionId, optionField, submitField) = resolveContract(current.body, current.finalUrl, currentPage)
        if (optionField.isBlank() || submitField.isBlank() || optionField.length > 80 || submitField.length > 80) {
            throw ApiException(ErrorCode.INVALID_REQUEST, "현재 HOF 분류 양식을 안전하게 확인하지 못했습니다.")
        }
        val form = currentPage.forms.singleOrNull { it.actionId == actionId }
            ?: throw ApiException(ErrorCode.INVALID_REQUEST, "현재 HOF 분류 양식을 찾지 못했습니다.")
        if (form.submitFields.singleOrNull()?.name != submitField || submitField !in excludedActionFields) {
            throw ApiException(ErrorCode.INVALID_REQUEST, "현재 HOF 분류 양식이 변경되었습니다.")
        }
        val option = form.candidates.singleOrNull { it.id == optionCandidateId }
            ?.takeIf { it.inputName == optionField && it.selectionType == TownSelectionType.SELECT }
            ?: throw ApiException(ErrorCode.INVALID_REQUEST, "현재 HOF에서 선택할 수 없는 분류입니다.")
        val categoryFields = form.candidates.filter { it.selectionType == TownSelectionType.SELECT }
            .map { it.inputName }.distinct()
        if (categoryFields != listOf(optionField)) {
            throw ApiException(ErrorCode.INVALID_REQUEST, "현재 HOF 분류 선택란을 하나로 확인하지 못했습니다.")
        }
        val entries = form.hiddenFields.filterNot { it.name in excludedActionFields }.toMutableList().apply {
            add(HofFormField(option.inputName, option.inputValue))
        }
        val transitioned = executeAuthenticated(
            context.account,
            requestFactory.townForm(form.method, form.actionUrl, entries, HofRequestOrigin.INTERACTIVE),
            context.cookies + current.setCookies,
        )
        val transitionedPage = formParser.parse(transitioned.body, transitioned.finalUrl)
        timeHofStage(log, accountId, "town.projection") { projector(transitioned.body, transitioned.finalUrl, transitionedPage) }
    }

    fun execute(
        accountId: Long,
        pageUrl: String,
        action: TownActionRequest,
        origin: HofRequestOrigin = HofRequestOrigin.INTERACTIVE,
    ): ExecutedTownAction = withAccountActionFence(accountId) {
        val context = authenticatedContext(accountId)
        val current = executeAuthenticated(context.account, requestFactory.townPage(pageUrl, origin), context.cookies)
        val currentPage = formParser.parse(current.body, current.finalUrl)
        val guarded = actionGuard.guard(currentPage, action)
        val actionResponse = executeAuthenticated(
            account = context.account,
            request = requestFactory.townForm(
                method = guarded.form.method,
                actionUrl = guarded.form.actionUrl,
                formEntries = guarded.formEntries,
                origin = origin,
            ),
            cookies = context.cookies + current.setCookies,
        )
        ExecutedTownAction(
            result = resultParser.parse(actionResponse.body),
            page = formParser.parse(actionResponse.body, actionResponse.finalUrl),
        )
    }

    /**
     * 최신 GET에서 의미 action을 고른 뒤 같은 문서의 form을 guard하여 한 번만 제출한다.
     * 기능별 응답 projector에만 HOF HTML을 전달하고 controller DTO에는 포함하지 않는다.
     */
    fun <T> executeProjected(
        accountId: Long,
        pageUrl: String,
        origin: HofRequestOrigin = HofRequestOrigin.INTERACTIVE,
        resolveAction: (html: String, finalUrl: String, page: ParsedTownPage) -> TownActionRequest,
        projector: (
            html: String,
            finalUrl: String,
            result: app.spammy.hof.town.common.model.ParsedTownResult,
            page: ParsedTownPage,
        ) -> T,
    ): T = withAccountActionFence(accountId) { AccountHofGateway.withCookieChain(accountId) {
        submitProjected(loadActionPage(accountId, pageUrl, origin), origin, resolveAction, projector)
    } }

    private fun loadActionPage(accountId: Long, pageUrl: String, origin: HofRequestOrigin): ContinuedObservedPage {
        val context = authenticatedContext(accountId)
        val current = executeAuthenticated(context.account, requestFactory.townPage(pageUrl, origin), context.cookies)
        return ContinuedObservedPage(
            account = context.account,
            cookies = context.cookies + current.setCookies,
            html = current.body,
            finalUrl = current.finalUrl,
            page = formParser.parse(current.body, current.finalUrl),
        )
    }

    private fun <T> submitProjected(
        current: ContinuedObservedPage,
        origin: HofRequestOrigin,
        resolveAction: (String, String, ParsedTownPage) -> TownActionRequest,
        projector: (String, String, app.spammy.hof.town.common.model.ParsedTownResult, ParsedTownPage) -> T,
        expectedSubmitField: String? = null,
    ): T {
        val guarded = actionGuard.guard(current.page, resolveAction(current.html, current.finalUrl, current.page))
        if (expectedSubmitField != null && guarded.form.submitFields.singleOrNull()?.name != expectedSubmitField) {
            throw ApiException(ErrorCode.INVALID_REQUEST, "현재 HOF 작업 양식이 변경되었습니다.")
        }
        val actionResponse = executeAuthenticated(
            account = current.account,
            request = requestFactory.townForm(
                method = guarded.form.method,
                actionUrl = guarded.form.actionUrl,
                formEntries = guarded.formEntries,
                origin = origin,
            ),
            cookies = current.cookies,
        )
        val result = resultParser.parse(actionResponse.body)
        val page = formParser.parse(actionResponse.body, actionResponse.finalUrl)
        return timeHofStage(log, current.account.id, "town.projection") {
            projector(actionResponse.body, actionResponse.finalUrl, result, page)
        }
    }

    /**
     * action 응답이 원래 화면을 포함하지 않는 HOF 기능을 위해, 같은 계정 fence 안에서 최신 GET을 최대 한 번 보충한다.
     * action 결과는 보충 GET으로 덮지 않고 최종 projector에 그대로 전달한다.
     */
    fun <T> executeProjectedWithSingleFallbackGet(
        accountId: Long,
        pageUrl: String,
        origin: HofRequestOrigin = HofRequestOrigin.INTERACTIVE,
        resolveAction: (html: String, finalUrl: String, page: ParsedTownPage) -> TownActionRequest,
        acceptsActionResponse: (T) -> Boolean,
        projector: (
            html: String,
            finalUrl: String,
            result: app.spammy.hof.town.common.model.ParsedTownResult,
            page: ParsedTownPage,
            directActionResponse: Boolean,
        ) -> T,
    ): T = withAccountActionFence(accountId) {
        val context = authenticatedContext(accountId)
        val current = executeAuthenticated(context.account, requestFactory.townPage(pageUrl, origin), context.cookies)
        val currentPage = formParser.parse(current.body, current.finalUrl)
        val guarded = actionGuard.guard(currentPage, resolveAction(current.body, current.finalUrl, currentPage))
        val actionResponse = executeAuthenticated(
            account = context.account,
            request = requestFactory.townForm(
                method = guarded.form.method,
                actionUrl = guarded.form.actionUrl,
                formEntries = guarded.formEntries,
                origin = origin,
            ),
            cookies = context.cookies + current.setCookies,
        )
        val result = resultParser.parse(actionResponse.body)
        val actionPage = formParser.parse(actionResponse.body, actionResponse.finalUrl)
        val projected = timeHofStage(log, accountId, "town.projection") { projector(actionResponse.body, actionResponse.finalUrl, result, actionPage, true) }
        if (acceptsActionResponse(projected)) return@withAccountActionFence projected

        val refreshed = executeAuthenticated(
            context.account,
            requestFactory.townPage(pageUrl, origin),
            context.cookies + current.setCookies + actionResponse.setCookies,
        )
        val refreshedPage = formParser.parse(refreshed.body, refreshed.finalUrl)
        timeHofStage(log, accountId, "town.projection") { projector(refreshed.body, refreshed.finalUrl, result, refreshedPage, false) }
    }

    /**
     * HOF가 radio가 아닌 가격/번호 입력을 요구하는 기능을 위한 좁은 실행 경계다.
     * 호출자가 compile-time 상수 allowlist를 제공하고, 최신 GET의 같은 form에 실제 존재하는 이름만 덮어쓴다.
     */
    fun <T> executeProjectedWithScalars(
        accountId: Long,
        pageUrl: String,
        action: TownActionRequest,
        scalarValues: Map<String, String>,
        requiredScalarFields: Set<String>,
        requiredSubmitField: String?,
        projector: (
            html: String,
            finalUrl: String,
            result: app.spammy.hof.town.common.model.ParsedTownResult,
            page: ParsedTownPage,
        ) -> T,
    ): T = withAccountActionFence(accountId) {
        require(scalarValues.isNotEmpty() && scalarValues.keys == requiredScalarFields)
        require(scalarValues.size <= 8 && scalarValues.values.all { it.length <= 500 })
        val context = authenticatedContext(accountId)
        val current = executeAuthenticated(context.account, requestFactory.townPage(pageUrl, HofRequestOrigin.INTERACTIVE), context.cookies)
        val currentPage = formParser.parse(current.body, current.finalUrl)
        val guarded = actionGuard.guard(currentPage, action)
        if (!matchesSubmitContract(guarded.form, requiredSubmitField)) {
            throw ApiException(ErrorCode.INVALID_REQUEST, "현재 HOF 작업 양식이 변경되었습니다.")
        }
        val document = HofHtmlParser.parse(current.body, current.finalUrl)
        val matchingForms = document.select("form").filter { domForm ->
            val names = domForm.select("input,button,select,textarea")
                .filter { it.closest("form") === domForm && !it.hasAttr("disabled") }
                .map { it.attr("name") }.toSet()
            val semanticForms = formParser.parse(domForm.outerHtml(), current.finalUrl).forms
            scalarValues.keys.all { it in names } &&
                semanticForms.any { it.actionId == guarded.form.actionId && it.method == guarded.form.method && it.actionUrl == guarded.form.actionUrl }
        }
        if (matchingForms.size != 1) throw ApiException(ErrorCode.INVALID_REQUEST, "현재 HOF 입력 양식을 안전하게 확인하지 못했습니다.")
        val controlsByName = matchingForms.single().select("input,select,textarea")
            .filter { !it.hasAttr("disabled") && it.attr("name") in scalarValues.keys }
            .groupBy { it.attr("name") }
        if (scalarValues.keys.any { controlsByName[it].orEmpty().size != 1 }) {
            throw ApiException(ErrorCode.INVALID_REQUEST, "현재 HOF 입력 필드가 변경되었습니다.")
        }
        val replacements = scalarValues.toMutableMap()
        val entries = guarded.formEntries.map { field ->
            replacements.remove(field.name)?.let { field.copy(value = it) } ?: field
        }.toMutableList()
        val submitStart = entries.indexOfFirst { field -> guarded.form.submitFields.any { it.name == field.name && it.value == field.value } }
            .let { if (it < 0) entries.size else it }
        replacements.forEach { (name, value) -> entries.add(submitStart, app.spammy.hof.external.model.HofFormField(name, value)) }
        val actionResponse = executeAuthenticated(
            context.account,
            requestFactory.townForm(guarded.form.method, guarded.form.actionUrl, entries, HofRequestOrigin.INTERACTIVE),
            context.cookies + current.setCookies,
        )
        val result = resultParser.parse(actionResponse.body)
        val page = formParser.parse(actionResponse.body, actionResponse.finalUrl)
        timeHofStage(log, accountId, "town.projection") { projector(actionResponse.body, actionResponse.finalUrl, result, page) }
    }

    /** null은 실제 HOF처럼 이름 없는 submit 하나만 존재하고 제출 필드가 없는 계약을 뜻한다. */
    private fun matchesSubmitContract(form: ParsedTownForm, requiredSubmitField: String?): Boolean =
        if (requiredSubmitField == null) {
            form.submitFields.isEmpty() && form.submitSource == "unnamed-submit"
        } else {
            form.submitFields.singleOrNull()?.name == requiredSubmitField
        }

    /**
     * opaque candidate에서 파생되는 scalar도 최신 GET 안에서만 해석하는 variant다.
     * onclick 등 페이지 관측값을 사전 GET에서 가져와 재사용하지 않도록 action과 scalar를 함께 결정한다.
     */
    fun <T> executeResolvedProjectedWithScalars(
        accountId: Long,
        pageUrl: String,
        requiredScalarFields: Set<String>,
        requiredSubmitField: String,
        resolve: (html: String, finalUrl: String, page: ParsedTownPage) -> Pair<TownActionRequest, Map<String, String>>,
        projector: (
            html: String,
            finalUrl: String,
            result: app.spammy.hof.town.common.model.ParsedTownResult,
            page: ParsedTownPage,
        ) -> T,
    ): T = withAccountActionFence(accountId) {
        val context = authenticatedContext(accountId)
        val current = executeAuthenticated(
            context.account,
            requestFactory.townPage(pageUrl, HofRequestOrigin.INTERACTIVE),
            context.cookies,
        )
        val currentPage = formParser.parse(current.body, current.finalUrl)
        val (action, scalarValues) = resolve(current.body, current.finalUrl, currentPage)
        if (scalarValues.isEmpty() || scalarValues.keys != requiredScalarFields || scalarValues.size > 8 ||
            scalarValues.values.any { it.length > 500 }
        ) throw ApiException(ErrorCode.INVALID_REQUEST, "현재 HOF 입력값을 안전하게 확인하지 못했습니다.")
        val guarded = actionGuard.guard(currentPage, action)
        if (guarded.form.submitFields.singleOrNull()?.name != requiredSubmitField) {
            throw ApiException(ErrorCode.INVALID_REQUEST, "현재 HOF 작업 양식이 변경되었습니다.")
        }
        val document = HofHtmlParser.parse(current.body, current.finalUrl)
        val matchingForms = document.select("form").filter { domForm ->
            val names = domForm.select("input,button,select,textarea")
                .filter { it.closest("form") === domForm && !it.hasAttr("disabled") }
                .map { it.attr("name") }.toSet()
            val semanticForms = formParser.parse(domForm.outerHtml(), current.finalUrl).forms
            scalarValues.keys.all { it in names } && semanticForms.any {
                it.actionId == guarded.form.actionId && it.method == guarded.form.method && it.actionUrl == guarded.form.actionUrl
            }
        }
        if (matchingForms.size != 1) throw ApiException(ErrorCode.INVALID_REQUEST, "현재 HOF 입력 양식을 안전하게 확인하지 못했습니다.")
        val controlsByName = matchingForms.single().select("input,select,textarea")
            .filter { !it.hasAttr("disabled") && it.attr("name") in scalarValues.keys }
            .groupBy { it.attr("name") }
        if (scalarValues.keys.any { controlsByName[it].orEmpty().size != 1 }) {
            throw ApiException(ErrorCode.INVALID_REQUEST, "현재 HOF 입력 필드가 변경되었습니다.")
        }
        val replacements = scalarValues.toMutableMap()
        val entries = guarded.formEntries.map { field ->
            replacements.remove(field.name)?.let { field.copy(value = it) } ?: field
        }.toMutableList()
        val submitStart = entries.indexOfFirst { field -> guarded.form.submitFields.any { it.name == field.name && it.value == field.value } }
            .let { if (it < 0) entries.size else it }
        replacements.forEach { (name, value) -> entries.add(submitStart, app.spammy.hof.external.model.HofFormField(name, value)) }
        val actionResponse = executeAuthenticated(
            context.account,
            requestFactory.townForm(guarded.form.method, guarded.form.actionUrl, entries, HofRequestOrigin.INTERACTIVE),
            context.cookies + current.setCookies,
        )
        val result = resultParser.parse(actionResponse.body)
        val page = formParser.parse(actionResponse.body, actionResponse.finalUrl)
        timeHofStage(log, accountId, "town.projection") { projector(actionResponse.body, actionResponse.finalUrl, result, page) }
    }

    /**
     * HOF가 정적 JavaScript 문자열로 form control을 만드는 페이지를 위한 제한된 실행 경계다.
     * 기능 parser는 JavaScript를 실행하지 않고 최신 GET에서 허용된 control만 materialize하며,
     * executor는 원본 form의 action/submit/scalar 계약이 그대로인지 다시 확인한 뒤 제출한다.
     */
    fun <T> executeMaterializedResolvedProjectedWithScalars(
        accountId: Long,
        pageUrl: String,
        requiredScalarFields: Set<String>,
        requiredSubmitField: String,
        requiredSyntheticFields: Set<String>,
        requiredReplacedFields: Set<String> = emptySet(),
        allowedAbsentRawReplacedFields: Set<String> = emptySet(),
        materialize: (html: String, finalUrl: String) -> String,
        resolve: (html: String, finalUrl: String, page: ParsedTownPage) -> Pair<TownActionRequest, Map<String, String>>,
        projector: (
            html: String,
            finalUrl: String,
            result: app.spammy.hof.town.common.model.ParsedTownResult,
            page: ParsedTownPage,
        ) -> T,
    ): T = withAccountActionFence(accountId) {
        require(requiredSyntheticFields.isNotEmpty())
        require(requiredSyntheticFields.intersect(requiredReplacedFields).isEmpty())
        require(allowedAbsentRawReplacedFields.all { it in requiredReplacedFields })
        require((requiredScalarFields + requiredSyntheticFields + requiredReplacedFields).size <= 8)
        val context = authenticatedContext(accountId)
        val current = executeAuthenticated(
            context.account,
            requestFactory.townPage(pageUrl, HofRequestOrigin.INTERACTIVE),
            context.cookies,
        )
        val materializedHtml = materialize(current.body, current.finalUrl)
        val materializedPage = formParser.parse(materializedHtml, current.finalUrl)
        val (action, scalarValues) = resolve(materializedHtml, current.finalUrl, materializedPage)
        if (scalarValues.keys != requiredScalarFields || scalarValues.values.any { it.length > 500 }) {
            throw ApiException(ErrorCode.INVALID_REQUEST, "현재 HOF 입력값을 안전하게 확인하지 못했습니다.")
        }
        val guarded = actionGuard.guard(materializedPage, action)
        if (guarded.form.submitFields.singleOrNull()?.name != requiredSubmitField) {
            throw ApiException(ErrorCode.INVALID_REQUEST, "현재 HOF 작업 양식이 변경되었습니다.")
        }

        val rawDocument = HofHtmlParser.parse(current.body, current.finalUrl)
        val materializedDocument = HofHtmlParser.parse(materializedHtml, current.finalUrl)
        val rawForms = rawDocument.select("form").filter { rawForm ->
            val semanticForms = formParser.parse(rawForm.outerHtml(), current.finalUrl).forms
            semanticForms.any { raw ->
                raw.method == guarded.form.method && raw.actionUrl == guarded.form.actionUrl &&
                    raw.submitFields == guarded.form.submitFields
            }
        }
        val rawForm = rawForms.singleOrNull()
            ?: throw ApiException(ErrorCode.INVALID_REQUEST, "현재 HOF 원본 양식을 하나로 확인하지 못했습니다.")
        val materializedForms = materializedDocument.select("form").filter { domForm ->
            formParser.parse(domForm.outerHtml(), current.finalUrl).forms.any { it.actionId == guarded.form.actionId }
        }
        val materializedForm = materializedForms.singleOrNull()
            ?: throw ApiException(ErrorCode.INVALID_REQUEST, "현재 HOF 변환 양식을 하나로 확인하지 못했습니다.")

        val rawControls = ownedControlSignatures(rawForm)
        val materializedControls = ownedControlSignatures(materializedForm)
        val ignoredMaterializedFields = requiredSyntheticFields + requiredReplacedFields
        val preservedRawControls = rawControls.filterNot { it.name in requiredReplacedFields }
        val preservedMaterializedControls = materializedControls.filterNot { it.name in ignoredMaterializedFields }
        if (preservedRawControls != preservedMaterializedControls ||
            materializedControls.filter { it.name in requiredSyntheticFields }.map(ControlSignature::name).toSet() != requiredSyntheticFields ||
            requiredReplacedFields.any { name ->
                materializedControls.none { it.name == name } ||
                    (name !in allowedAbsentRawReplacedFields && rawControls.none { it.name == name })
            }
        ) throw ApiException(ErrorCode.INVALID_REQUEST, "현재 HOF 동적 입력 양식이 변경되었습니다.")
        val rawScalarControls = rawForm.select("input,select,textarea").filter { control ->
            control.closest("form") === rawForm && !control.hasAttr("disabled") && control.attr("name") in requiredScalarFields
        }.groupBy { it.attr("name") }
        if (requiredScalarFields.any { rawScalarControls[it].orEmpty().size != 1 }) {
            throw ApiException(ErrorCode.INVALID_REQUEST, "현재 HOF 입력 필드가 변경되었습니다.")
        }

        val replacements = scalarValues.toMutableMap()
        val entries = guarded.formEntries.map { field ->
            replacements.remove(field.name)?.let { field.copy(value = it) } ?: field
        }.toMutableList()
        val submitStart = entries.indexOfFirst { field -> guarded.form.submitFields.any { it.name == field.name && it.value == field.value } }
            .let { if (it < 0) entries.size else it }
        replacements.forEach { (name, value) -> entries.add(submitStart, HofFormField(name, value)) }
        val actionResponse = executeAuthenticated(
            context.account,
            requestFactory.townForm(guarded.form.method, guarded.form.actionUrl, entries, HofRequestOrigin.INTERACTIVE),
            context.cookies + current.setCookies,
        )
        val result = resultParser.parse(actionResponse.body)
        val page = formParser.parse(actionResponse.body, actionResponse.finalUrl)
        timeHofStage(log, accountId, "town.projection") { projector(actionResponse.body, actionResponse.finalUrl, result, page) }
    }

    /**
     * 최신 GET에서 기능이 고른 form과 그 form의 단일 text input만 제출한다.
     * 기능별 의미 검증은 resolve가 소유하고, 공통 guard·control 제약과 요청 fence를 유지한다.
     */
    fun <T> executeResolvedTextProjected(
        accountId: Long,
        pageUrl: String,
        resolve: (String, String, ParsedTownPage) -> Pair<TownActionRequest, HofFormField>,
        projector: (String, String, app.spammy.hof.town.common.model.ParsedTownResult, ParsedTownPage) -> T,
    ): T = withAccountActionFence(accountId) {
        val context = authenticatedContext(accountId)
        val current = executeAuthenticated(
            context.account,
            requestFactory.townPage(pageUrl, HofRequestOrigin.INTERACTIVE),
            context.cookies,
        )
        val currentPage = formParser.parse(current.body, current.finalUrl)
        val (action, field) = resolve(current.body, current.finalUrl, currentPage)
        if (field.name.isBlank() || field.name.length > 80 || field.value.length !in 1..500 || action.values.isNotEmpty()) {
            throw ApiException(ErrorCode.INVALID_REQUEST, "현재 HOF 입력값을 안전하게 확인하지 못했습니다.")
        }
        val guarded = actionGuard.guard(currentPage, action)
        val document = HofHtmlParser.parse(current.body, current.finalUrl)
        val matchingForms = document.select("form").filter { domForm ->
            val semantic = formParser.parse(domForm.outerHtml(), current.finalUrl).forms
            semantic.any { it.actionId == guarded.form.actionId && it.method == guarded.form.method && it.actionUrl == guarded.form.actionUrl }
        }
        if (matchingForms.size != 1) throw ApiException(ErrorCode.INVALID_REQUEST, "현재 HOF 입력 양식을 안전하게 확인하지 못했습니다.")
        val controlsWithName = matchingForms.single().select("input,select,textarea").filter { control ->
            !control.hasAttr("disabled") && control.attr("name") == field.name
        }
        if (controlsWithName.size != 1) throw ApiException(ErrorCode.INVALID_REQUEST, "현재 HOF 입력 필드가 변경되었습니다.")
        val inputs = controlsWithName.filter { input ->
            input.tagName() == "input" &&
                input.attr("type").lowercase() in setOf("", "text") &&
                input.attr("maxlength").toIntOrNull()?.let { field.value.length <= it } == true &&
                !input.hasAttr("readonly") && !input.attr("style").contains("display:none", true)
        }
        if (inputs.size != 1) throw ApiException(ErrorCode.INVALID_REQUEST, "현재 HOF 입력 필드가 변경되었습니다.")
        val entries = guarded.formEntries.toMutableList()
        val submitStart = entries.indexOfFirst { field -> guarded.form.submitFields.any { it.name == field.name && it.value == field.value } }
            .let { if (it < 0) entries.size else it }
        entries.add(submitStart, field)
        val response = executeAuthenticated(
            context.account,
            requestFactory.townForm(guarded.form.method, guarded.form.actionUrl, entries, HofRequestOrigin.INTERACTIVE),
            context.cookies + current.setCookies,
        )
        val result = resultParser.parse(response.body)
        val page = timeHofStage(log, accountId, "town.formParse") { formParser.parse(response.body, response.finalUrl) }
        timeHofStage(log, accountId, "town.projection") { projector(response.body, response.finalUrl, result, page) }
    }

    private fun ownedControlSignatures(form: org.jsoup.nodes.Element): List<ControlSignature> =
        form.select("input,button,select,textarea").filter { it.closest("form") === form && !it.hasAttr("disabled") }
            .map { control ->
                ControlSignature(
                    tag = control.tagName().lowercase(),
                    name = control.attr("name"),
                    type = control.attr("type").lowercase(),
                    value = control.attr("value"),
                )
            }

    private data class ControlSignature(val tag: String, val name: String, val type: String, val value: String)

    /** 최신 GET 안에서 actionId까지 결정해 nonce/hidden field 변화와의 TOCTOU를 막는 variant다. */
    fun <T> executeProjectedWithScalars(
        accountId: Long,
        pageUrl: String,
        resolveAction: (html: String, finalUrl: String, page: ParsedTownPage) -> TownActionRequest,
        scalarValues: Map<String, String>,
        requiredScalarFields: Set<String>,
        requiredSubmitField: String,
        projector: (
            html: String,
            finalUrl: String,
            result: app.spammy.hof.town.common.model.ParsedTownResult,
            page: ParsedTownPage,
        ) -> T,
    ): T = withAccountActionFence(accountId) {
        require(scalarValues.isNotEmpty() && scalarValues.keys == requiredScalarFields)
        require(scalarValues.size <= 8 && scalarValues.values.all { it.length <= 500 })
        val context = authenticatedContext(accountId)
        val current = executeAuthenticated(context.account, requestFactory.townPage(pageUrl, HofRequestOrigin.INTERACTIVE), context.cookies)
        val currentPage = formParser.parse(current.body, current.finalUrl)
        val guarded = actionGuard.guard(currentPage, resolveAction(current.body, current.finalUrl, currentPage))
        if (guarded.form.submitFields.singleOrNull()?.name != requiredSubmitField) {
            throw ApiException(ErrorCode.INVALID_REQUEST, "현재 HOF 작업 양식이 변경되었습니다.")
        }
        val document = HofHtmlParser.parse(current.body, current.finalUrl)
        val matchingForms = document.select("form").filter { domForm ->
            val names = domForm.select("input,button,select,textarea")
                .filter { it.closest("form") === domForm && !it.hasAttr("disabled") }
                .map { it.attr("name") }.toSet()
            val semanticForms = formParser.parse(domForm.outerHtml(), current.finalUrl).forms
            scalarValues.keys.all { it in names } && semanticForms.any {
                it.actionId == guarded.form.actionId && it.method == guarded.form.method && it.actionUrl == guarded.form.actionUrl
            }
        }
        if (matchingForms.size != 1) throw ApiException(ErrorCode.INVALID_REQUEST, "현재 HOF 입력 양식을 안전하게 확인하지 못했습니다.")
        val controlsByName = matchingForms.single().select("input,select,textarea")
            .filter { !it.hasAttr("disabled") && it.attr("name") in scalarValues.keys }
            .groupBy { it.attr("name") }
        if (scalarValues.keys.any { controlsByName[it].orEmpty().size != 1 }) {
            throw ApiException(ErrorCode.INVALID_REQUEST, "현재 HOF 입력 필드가 변경되었습니다.")
        }
        val replacements = scalarValues.toMutableMap()
        val entries = guarded.formEntries.map { field -> replacements.remove(field.name)?.let { field.copy(value = it) } ?: field }.toMutableList()
        val submitStart = entries.indexOfFirst { field -> guarded.form.submitFields.any { it.name == field.name && it.value == field.value } }
            .let { if (it < 0) entries.size else it }
        replacements.forEach { (name, value) -> entries.add(submitStart, app.spammy.hof.external.model.HofFormField(name, value)) }
        val actionResponse = executeAuthenticated(
            context.account,
            requestFactory.townForm(guarded.form.method, guarded.form.actionUrl, entries, HofRequestOrigin.INTERACTIVE),
            context.cookies + current.setCookies,
        )
        val result = resultParser.parse(actionResponse.body)
        val page = formParser.parse(actionResponse.body, actionResponse.finalUrl)
        timeHofStage(log, accountId, "town.projection") { projector(actionResponse.body, actionResponse.finalUrl, result, page) }
    }

    /**
     * 메인 화면의 진입 form과 그 응답에만 존재하는 최종 form을 같은 계정 fence 안에서 연속 검증한다.
     * 어느 단계든 의미 form이나 후보가 없으면 파괴적 최종 action 없이 null을 반환한다.
     */
    fun <T> executeResolvedTwoStepProjected(
        accountId: Long,
        pageUrl: String,
        requiredEntrySubmitField: String,
        requiredFinalSubmitField: String,
        entryAction: (ParsedTownPage) -> TownActionRequest?,
        finalAction: (ParsedTownPage) -> TownActionRequest?,
        projector: (String, String, app.spammy.hof.town.common.model.ParsedTownResult, ParsedTownPage) -> T,
    ): T? = withAccountActionFence(accountId) {
        require(requiredEntrySubmitField.isNotBlank() && requiredFinalSubmitField.isNotBlank())
        val context = authenticatedContext(accountId)
        val main = executeAuthenticated(
            context.account,
            requestFactory.townPage(pageUrl, HofRequestOrigin.INTERACTIVE),
            context.cookies,
        )
        val mainPage = formParser.parse(main.body, main.finalUrl)
        val requestedEntry = entryAction(mainPage) ?: return@withAccountActionFence null
        val guardedEntry = actionGuard.guard(mainPage, requestedEntry)
        if (guardedEntry.form.submitFields.singleOrNull()?.name != requiredEntrySubmitField) {
            throw ApiException(ErrorCode.INVALID_REQUEST, "현재 HOF 1단계 작업 양식이 변경되었습니다.")
        }
        val entryResponse = executeAuthenticated(
            context.account,
            requestFactory.townForm(
                guardedEntry.form.method,
                guardedEntry.form.actionUrl,
                guardedEntry.formEntries,
                HofRequestOrigin.INTERACTIVE,
            ),
            context.cookies + main.setCookies,
        )
        val entryPage = formParser.parse(entryResponse.body, entryResponse.finalUrl)
        val requestedFinal = finalAction(entryPage) ?: return@withAccountActionFence null
        val guardedFinal = actionGuard.guard(entryPage, requestedFinal)
        if (guardedFinal.form.submitFields.singleOrNull()?.name != requiredFinalSubmitField) {
            throw ApiException(ErrorCode.INVALID_REQUEST, "현재 HOF 최종 작업 양식이 변경되었습니다.")
        }
        val finalResponse = executeAuthenticated(
            context.account,
            requestFactory.townForm(
                guardedFinal.form.method,
                guardedFinal.form.actionUrl,
                guardedFinal.formEntries,
                HofRequestOrigin.INTERACTIVE,
            ),
            context.cookies + main.setCookies + entryResponse.setCookies,
        )
        val result = resultParser.parse(finalResponse.body)
        val page = formParser.parse(finalResponse.body, finalResponse.finalUrl)
        timeHofStage(log, accountId, "town.projection") { projector(finalResponse.body, finalResponse.finalUrl, result, page) }
    }

    /**
     * 첫 POST의 직접 응답에만 존재하는 다음 form을 추가 GET 없이 제출한다.
     * 중간 응답 callback은 다음 form 검증 전 관측에, 최종 제출 callback은 guard 검증 뒤 영속 checkpoint에 쓴다.
     */
    fun <T> executeObservedResponseTwoStepProjected(
        accountId: Long,
        pageUrl: String,
        origin: HofRequestOrigin,
        observation: TownObservedPageContinuation? = null,
        entryAction: (String, String, ParsedTownPage) -> TownActionRequest?,
        expectedEntryForm: (ParsedTownForm) -> Boolean,
        observeEntryResponse: (
            String,
            String,
            app.spammy.hof.town.common.model.ParsedTownResult,
            ParsedTownPage,
        ) -> Unit,
        finalAction: (String, String, ParsedTownPage) -> TownActionRequest?,
        expectedFinalForm: (ParsedTownForm) -> Boolean,
        beforeFinalSubmission: () -> Unit,
        entrySubmissionBoundary: TownSubmissionBoundary = TownSubmissionBoundary { it() },
        finalSubmissionBoundary: TownSubmissionBoundary = TownSubmissionBoundary { it() },
        projector: (String, String, app.spammy.hof.town.common.model.ParsedTownResult, ParsedTownPage) -> T,
    ): T? {
        val sequence = sequence@{
            val context = observation?.let { continued ->
                require(continued.account.id == accountId && continued.pageUrl == pageUrl) {
                    "Observed page continuation belongs to another command."
                }
                ContinuedObservedPage(
                    continued.account,
                    continued.cookies,
                    continued.html,
                    continued.finalUrl,
                    continued.page,
                )
            } ?: authenticatedContext(accountId).let { authenticated ->
                val main = executeAuthenticated(
                    authenticated.account,
                    requestFactory.townPage(pageUrl, origin),
                    authenticated.cookies,
                )
                ContinuedObservedPage(
                    authenticated.account,
                    authenticated.cookies + main.setCookies,
                    main.body,
                    main.finalUrl,
                    formParser.parse(main.body, main.finalUrl),
                )
            }
            val requestedEntry = try {
                entryAction(context.html, context.finalUrl, context.page)
            } catch (error: ApiException) {
                throw ObservedTownActionPreconditionChangedException(
                    "현재 HOF 1단계 작업을 더 이상 실행할 수 없습니다.",
                    error,
                )
            } ?: return@sequence null
            val guardedEntry = try {
                actionGuard.guard(context.page, requestedEntry)
            } catch (error: ApiException) {
                throw ObservedTownActionPreconditionChangedException(
                    "현재 HOF 1단계 작업 양식이 변경되었습니다.",
                    error,
                )
            }
            if (!expectedEntryForm(guardedEntry.form)) {
                throw ObservedTownActionPreconditionChangedException("현재 HOF 1단계 작업 양식이 변경되었습니다.")
            }
            val entryResponse = entrySubmissionBoundary.submit {
                executeAuthenticated(
                    context.account,
                    requestFactory.townForm(
                        guardedEntry.form.method,
                        guardedEntry.form.actionUrl,
                        guardedEntry.formEntries,
                        origin,
                    ),
                    context.cookies,
                )
            }
            val entryResult = resultParser.parse(entryResponse.body)
            val entryPage = formParser.parse(entryResponse.body, entryResponse.finalUrl)
            observeEntryResponse(entryResponse.body, entryResponse.finalUrl, entryResult, entryPage)
            val requestedFinal = try {
                finalAction(entryResponse.body, entryResponse.finalUrl, entryPage)
            } catch (error: ApiException) {
                throw ObservedTownActionPreconditionChangedException(
                    "현재 HOF 최종 작업을 더 이상 실행할 수 없습니다.",
                    error,
                )
            } ?: return@sequence null
            val guardedFinal = try {
                actionGuard.guard(entryPage, requestedFinal)
            } catch (error: ApiException) {
                throw ObservedTownActionPreconditionChangedException(
                    "현재 HOF 최종 작업 양식이 변경되었습니다.",
                    error,
                )
            }
            if (!expectedFinalForm(guardedFinal.form)) {
                throw ObservedTownActionPreconditionChangedException("현재 HOF 최종 작업 양식이 변경되었습니다.")
            }
            beforeFinalSubmission()
            val finalResponse = finalSubmissionBoundary.submit {
                executeAuthenticated(
                    context.account,
                    requestFactory.townForm(
                        guardedFinal.form.method,
                        guardedFinal.form.actionUrl,
                        guardedFinal.formEntries,
                        origin,
                    ),
                    context.cookies + entryResponse.setCookies,
                )
            }
            val result = resultParser.parse(finalResponse.body)
            val page = formParser.parse(finalResponse.body, finalResponse.finalUrl)
            timeHofStage(log, accountId, "town.projection") { projector(finalResponse.body, finalResponse.finalUrl, result, page) }
        }
        return if (observation != null) {
            mutationFence.executeObserved(accountId, observation.fenceRevision, sequence)
        } else {
            withAccountActionFence(accountId, sequence)
        }
    }

    /** 판단 GET의 form을 추가 GET 없이 한 번 제출하며, 중간 계정 mutation이 있으면 폐기한다. */
    fun <T> executeObservedProjected(
        accountId: Long,
        pageUrl: String,
        origin: HofRequestOrigin,
        observation: TownObservedPageContinuation,
        resolveAction: (String, String, ParsedTownPage) -> TownActionRequest,
        expectedForm: (ParsedTownForm) -> Boolean,
        projector: (String, String, app.spammy.hof.town.common.model.ParsedTownResult, ParsedTownPage) -> T,
    ): T = mutationFence.executeObserved(accountId, observation.fenceRevision) {
        require(observation.account.id == accountId && observation.pageUrl == pageUrl) {
            "Observed page continuation belongs to another command."
        }
        val requested = try {
            resolveAction(observation.html, observation.finalUrl, observation.page)
        } catch (error: ApiException) {
            throw ObservedTownActionPreconditionChangedException(
                "현재 HOF 작업을 더 이상 실행할 수 없습니다.",
                error,
            )
        }
        val guarded = try {
            actionGuard.guard(observation.page, requested)
        } catch (error: ApiException) {
            throw ObservedTownActionPreconditionChangedException("현재 HOF 작업 양식이 변경되었습니다.", error)
        }
        if (!expectedForm(guarded.form)) {
            throw ObservedTownActionPreconditionChangedException("현재 HOF 작업 양식이 변경되었습니다.")
        }
        val response = executeAuthenticated(
            observation.account,
            requestFactory.townForm(
                guarded.form.method,
                guarded.form.actionUrl,
                guarded.formEntries,
                origin,
            ),
            observation.cookies,
        )
        val result = resultParser.parse(response.body)
        val page = timeHofStage(log, accountId, "town.formParse") { formParser.parse(response.body, response.finalUrl) }
        timeHofStage(log, accountId, "town.projection") { projector(response.body, response.finalUrl, result, page) }
    }

    /**
     * 최신 캐릭터 화면에 직접 item form이 있으면 한 번 제출하고, 없으면 같은 GET에서 확인한
     * reset 진입 form과 그 응답의 최종 form을 연속 제출한다. 두 경로 모두 같은 계정 fence와
     * cookie chain을 사용하며 최종 응답만 기능 module에 투영한다.
     */
    fun <T> executeResolvedDirectOrTwoStepProjected(
        accountId: Long,
        pageUrl: String,
        requiredDirectSubmitField: String,
        directAction: (ParsedTownPage) -> TownActionRequest?,
        requiredEntrySubmitField: String,
        entryAction: (ParsedTownPage) -> TownActionRequest?,
        requiredFinalSubmitField: String,
        finalAction: (ParsedTownPage) -> TownActionRequest?,
        projector: (String, String, app.spammy.hof.town.common.model.ParsedTownResult, ParsedTownPage) -> T,
    ): T? = withAccountActionFence(accountId) {
        require(
            requiredDirectSubmitField.isNotBlank() &&
                requiredEntrySubmitField.isNotBlank() &&
                requiredFinalSubmitField.isNotBlank(),
        )
        val context = authenticatedContext(accountId)
        val main = executeAuthenticated(
            context.account,
            requestFactory.townPage(pageUrl, HofRequestOrigin.INTERACTIVE),
            context.cookies,
        )
        val mainPage = formParser.parse(main.body, main.finalUrl)
        val direct = directAction(mainPage)
        val finalResponse = if (direct != null) {
            val guarded = actionGuard.guard(mainPage, direct)
            if (!guarded.form.submitFields.singleOrNull()?.name.equals(requiredDirectSubmitField, true)) {
                throw ApiException(ErrorCode.INVALID_REQUEST, "현재 HOF 직접 작업 양식이 변경되었습니다.")
            }
            executeAuthenticated(
                context.account,
                requestFactory.townForm(
                    guarded.form.method,
                    guarded.form.actionUrl,
                    guarded.formEntries,
                    HofRequestOrigin.INTERACTIVE,
                ),
                context.cookies + main.setCookies,
            )
        } else {
            val requestedEntry = entryAction(mainPage) ?: return@withAccountActionFence null
            val guardedEntry = actionGuard.guard(mainPage, requestedEntry)
            if (!guardedEntry.form.submitFields.singleOrNull()?.name.equals(requiredEntrySubmitField, true)) {
                throw ApiException(ErrorCode.INVALID_REQUEST, "현재 HOF 1단계 작업 양식이 변경되었습니다.")
            }
            val entryResponse = executeAuthenticated(
                context.account,
                requestFactory.townForm(
                    guardedEntry.form.method,
                    guardedEntry.form.actionUrl,
                    guardedEntry.formEntries,
                    HofRequestOrigin.INTERACTIVE,
                ),
                context.cookies + main.setCookies,
            )
            val entryPage = formParser.parse(entryResponse.body, entryResponse.finalUrl)
            val requestedFinal = finalAction(entryPage) ?: return@withAccountActionFence null
            val guardedFinal = actionGuard.guard(entryPage, requestedFinal)
            if (!guardedFinal.form.submitFields.singleOrNull()?.name.equals(requiredFinalSubmitField, true)) {
                throw ApiException(ErrorCode.INVALID_REQUEST, "현재 HOF 최종 작업 양식이 변경되었습니다.")
            }
            executeAuthenticated(
                context.account,
                requestFactory.townForm(
                    guardedFinal.form.method,
                    guardedFinal.form.actionUrl,
                    guardedFinal.formEntries,
                    HofRequestOrigin.INTERACTIVE,
                ),
                context.cookies + main.setCookies + entryResponse.setCookies,
            )
        }
        val result = resultParser.parse(finalResponse.body)
        val page = formParser.parse(finalResponse.body, finalResponse.finalUrl)
        timeHofStage(log, accountId, "town.projection") { projector(finalResponse.body, finalResponse.finalUrl, result, page) }
    }

    /**
     * 각 POST 응답에만 존재하는 다음 확인 form을 재조회 없이 연속 제출한다.
     * 단계 이름은 서버 기능 코드가 고정하며, 어느 단계든 정확히 하나의 form으로 관측되지 않으면 중단한다.
     */
    fun <T> executeResolvedFormSequenceProjected(
        accountId: Long,
        pageUrl: String,
        requiredSubmitFields: List<String>,
        projector: (String, String, app.spammy.hof.town.common.model.ParsedTownResult, ParsedTownPage) -> T,
    ): T? = withAccountActionFence(accountId) {
        executeResolvedFormSequence(
            accountId,
            pageUrl,
            requiredSubmitFields,
            followupUrl = null,
            deferCharacterRosterObservation = false,
        )?.let { executed ->
            timeHofStage(log, accountId, "town.projection") { projector(executed.actionBody, executed.actionUrl, executed.actionResult, executed.actionPage) }
        }
    }

    /** 마지막 확인 POST의 갱신 쿠키를 유지한 채 후속 권위 화면까지 같은 계정 fence에서 관측한다. */
    fun <T> executeResolvedFormSequenceWithFollowupProjected(
        accountId: Long,
        pageUrl: String,
        requiredSubmitFields: List<String>,
        followupUrl: String,
        onFinalSubmissionUnconfirmed: (observedAt: Instant) -> T,
        projector: (
            actionResult: app.spammy.hof.town.common.model.ParsedTownResult,
            followupHtml: String?,
            followupFinalUrl: String?,
            followupPage: ParsedTownPage?,
            followupRosterObservedAt: Instant,
            continuation: TownRequestContinuation,
        ) -> T,
    ): T? = withAccountActionFence(accountId) {
        try {
            executeResolvedFormSequence(
                accountId,
                pageUrl,
                requiredSubmitFields,
                followupUrl,
                deferCharacterRosterObservation = true,
            )?.let { executed ->
                projector(
                    executed.actionResult,
                    executed.followupBody,
                    executed.followupUrl,
                    executed.followupPage,
                    requireNotNull(executed.followupRosterObservedAt ?: executed.actionRosterObservedAt),
                    TownRequestContinuation(
                        executed.account,
                        executed.continuationCookies,
                    ),
                )
            }
        } catch (unconfirmed: FinalResolvedFormSubmissionUnconfirmed) {
            onFinalSubmissionUnconfirmed(unconfirmed.observedAt)
        }
    }

    /** 직전 의미 명령에서 확인된 cookie chain으로 같은 계정의 후속 화면을 읽는다. */
    fun <T> continueLoadProjected(
        continuation: TownRequestContinuation,
        pageUrl: String,
        projector: (html: String, finalUrl: String, page: ParsedTownPage) -> T,
    ): T = withAccountActionFence(continuation.account.id) {
        val response = executeAuthenticated(
            continuation.account,
            requestFactory.townPage(pageUrl, HofRequestOrigin.INTERACTIVE),
            continuation.cookies,
        )
        timeHofStage(log, continuation.account.id, "town.projection") { projector(response.body, response.finalUrl, formParser.parse(response.body, response.finalUrl)) }
    }

    private fun executeResolvedFormSequence(
        accountId: Long,
        pageUrl: String,
        requiredSubmitFields: List<String>,
        followupUrl: String?,
        deferCharacterRosterObservation: Boolean,
    ): ResolvedFormSequenceResult? {
        require(requiredSubmitFields.size in 2..8)
        require(requiredSubmitFields.all(String::isNotBlank))
        require(requiredSubmitFields.map(String::lowercase).distinct().size == requiredSubmitFields.size)

        val context = authenticatedContext(accountId)
        var response = executeAuthenticatedForResolvedSequence(
            context.account,
            requestFactory.townPage(pageUrl, HofRequestOrigin.INTERACTIVE),
            context.cookies,
            deferCharacterRosterObservation,
        )
        var cookies = context.cookies + response.response.setCookies
        var page = formParser.parse(response.response.body, response.response.finalUrl)

        requiredSubmitFields.forEachIndexed { index, requiredSubmitField ->
            val form = page.forms.singleOrNull {
                it.submitSource.equals(requiredSubmitField, ignoreCase = true)
            } ?: return null
            val guarded = actionGuard.guard(page, TownActionRequest(form.actionId))
            if (!guarded.form.submitFields.singleOrNull()?.name.equals(requiredSubmitField, ignoreCase = true)) {
                throw ApiException(ErrorCode.INVALID_REQUEST, "현재 HOF ${index + 1}단계 작업 양식이 변경되었습니다.")
            }
            response = try {
                executeAuthenticatedForResolvedSequence(
                    context.account,
                    requestFactory.townForm(
                        guarded.form.method,
                        guarded.form.actionUrl,
                        guarded.formEntries,
                        HofRequestOrigin.INTERACTIVE,
                    ),
                    cookies,
                    deferCharacterRosterObservation,
                )
            } catch (error: DeferredCharacterRosterRequestException) {
                if (deferCharacterRosterObservation && index == requiredSubmitFields.lastIndex) {
                    throw FinalResolvedFormSubmissionUnconfirmed(error.failureObservedAt, error)
                }
                throw error
            }
            cookies = cookies + response.response.setCookies
            page = formParser.parse(response.response.body, response.response.finalUrl)
        }

        var followupFailureObservedAt: Instant? = null
        val followup = followupUrl?.let { url ->
            try {
                executeAuthenticatedForResolvedSequence(
                    context.account,
                    requestFactory.townPage(url, HofRequestOrigin.INTERACTIVE),
                    cookies,
                    deferCharacterRosterObservation,
                )
            } catch (error: DeferredCharacterRosterRequestException) {
                followupFailureObservedAt = error.failureObservedAt
                null
            } catch (_: Exception) {
                null
            }
        }
        return ResolvedFormSequenceResult(
            account = context.account,
            actionBody = response.response.body,
            actionUrl = response.response.finalUrl,
            actionResult = resultParser.parse(response.response.body),
            actionPage = page,
            followupBody = followup?.response?.body,
            followupUrl = followup?.response?.finalUrl,
            followupPage = followup?.let { observed ->
                runCatching { formParser.parse(observed.response.body, observed.response.finalUrl) }.getOrNull()
            },
            followupRosterObservedAt = followup?.deferredRosterObservedAt ?: followupFailureObservedAt,
            actionRosterObservedAt = response.deferredRosterObservedAt,
            continuationCookies = cookies + followup?.response?.setCookies.orEmpty(),
        )
    }

    /**
     * 메인 화면의 진입 form과 그 응답에만 존재하는 최종 form을 하나의 계정 fence 안에서 연속 검증한다.
     * 중간 응답을 클라이언트 토큰으로 신뢰하지 않고 매 실행마다 HOF에서 다시 획득한다.
     */
    fun <T> executeTwoStepProjectedWithScalars(
        accountId: Long,
        pageUrl: String,
        entryAction: (ParsedTownPage) -> TownActionRequest,
        finalAction: (ParsedTownPage) -> TownActionRequest,
        scalarValues: Map<String, String>,
        requiredScalarFields: Set<String>,
        requiredFinalSubmitField: String,
        projector: (String, String, app.spammy.hof.town.common.model.ParsedTownResult, ParsedTownPage) -> T,
    ): T = withAccountActionFence(accountId) {
        require(scalarValues.isNotEmpty() && scalarValues.keys == requiredScalarFields)
        require(scalarValues.size <= 8 && scalarValues.values.all { it.length <= 500 })
        val context = authenticatedContext(accountId)
        val main = executeAuthenticated(context.account, requestFactory.townPage(pageUrl, HofRequestOrigin.INTERACTIVE), context.cookies)
        val mainPage = formParser.parse(main.body, main.finalUrl)
        val guardedEntry = actionGuard.guard(mainPage, entryAction(mainPage))
        val entryResponse = executeAuthenticated(
            context.account,
            requestFactory.townForm(guardedEntry.form.method, guardedEntry.form.actionUrl, guardedEntry.formEntries, HofRequestOrigin.INTERACTIVE),
            context.cookies + main.setCookies,
        )
        val entryPage = formParser.parse(entryResponse.body, entryResponse.finalUrl)
        val guardedFinal = actionGuard.guard(entryPage, finalAction(entryPage))
        if (guardedFinal.form.submitFields.singleOrNull()?.name != requiredFinalSubmitField) {
            throw ApiException(ErrorCode.INVALID_REQUEST, "현재 HOF 최종 작업 양식이 변경되었습니다.")
        }
        val document = HofHtmlParser.parse(entryResponse.body, entryResponse.finalUrl)
        val matchingForms = document.select("form").filter { domForm ->
            val names = domForm.select("input,button,select,textarea")
                .filter { it.closest("form") === domForm && !it.hasAttr("disabled") }
                .map { it.attr("name") }.toSet()
            val semanticForms = formParser.parse(domForm.outerHtml(), entryResponse.finalUrl).forms
            scalarValues.keys.all { it in names } && semanticForms.any {
                it.actionId == guardedFinal.form.actionId && it.method == guardedFinal.form.method && it.actionUrl == guardedFinal.form.actionUrl
            }
        }
        if (matchingForms.size != 1) throw ApiException(ErrorCode.INVALID_REQUEST, "현재 HOF 최종 입력 양식을 안전하게 확인하지 못했습니다.")
        val controlsByName = matchingForms.single().select("input,select,textarea")
            .filter { !it.hasAttr("disabled") && it.attr("name") in scalarValues.keys }
            .groupBy { it.attr("name") }
        if (scalarValues.keys.any { controlsByName[it].orEmpty().size != 1 }) {
            throw ApiException(ErrorCode.INVALID_REQUEST, "현재 HOF 최종 입력 필드가 변경되었습니다.")
        }
        controlsByName.forEach { (name, controls) ->
            val control = controls.single()
            if (control.tagName() == "select" && control.select("option").none { it.attr("value") == scalarValues[name] }) {
                throw ApiException(ErrorCode.INVALID_REQUEST, "현재 HOF에서 허용하지 않는 선택값입니다.")
            }
        }
        val replacements = scalarValues.toMutableMap()
        val entries = guardedFinal.formEntries.map { field -> replacements.remove(field.name)?.let { field.copy(value = it) } ?: field }.toMutableList()
        val submitStart = entries.indexOfFirst { field -> guardedFinal.form.submitFields.any { it.name == field.name && it.value == field.value } }
            .let { if (it < 0) entries.size else it }
        replacements.forEach { (name, value) -> entries.add(submitStart, app.spammy.hof.external.model.HofFormField(name, value)) }
        val finalResponse = executeAuthenticated(
            context.account,
            requestFactory.townForm(guardedFinal.form.method, guardedFinal.form.actionUrl, entries, HofRequestOrigin.INTERACTIVE),
            context.cookies + main.setCookies + entryResponse.setCookies,
        )
        val result = resultParser.parse(finalResponse.body)
        val page = formParser.parse(finalResponse.body, finalResponse.finalUrl)
        timeHofStage(log, accountId, "town.projection") { projector(finalResponse.body, finalResponse.finalUrl, result, page) }
    }

    /**
     * 파괴적 최종 action 없이 HOF의 선택 1단계만 실행하고 그 응답을 구조화한다.
     * 카드 강화/변화처럼 베이스 선택 후에만 재료 후보가 나타나는 form에 사용한다.
     */
    fun <T> loadSecondStageProjected(
        accountId: Long,
        pageUrl: String,
        requiredEntrySubmitField: String,
        entryAction: (String, String, ParsedTownPage) -> TownActionRequest,
        projector: (String, String, ParsedTownPage) -> T,
    ): T = withAccountActionFence(accountId) {
        val context = authenticatedContext(accountId)
        val main = executeAuthenticated(
            context.account,
            requestFactory.townPage(pageUrl, HofRequestOrigin.INTERACTIVE),
            context.cookies,
        )
        val mainPage = formParser.parse(main.body, main.finalUrl)
        val guardedEntry = actionGuard.guard(mainPage, entryAction(main.body, main.finalUrl, mainPage))
        if (guardedEntry.form.submitFields.singleOrNull()?.name != requiredEntrySubmitField) {
            throw ApiException(ErrorCode.INVALID_REQUEST, "현재 HOF 1단계 작업 양식이 변경되었습니다.")
        }
        val entryResponse = executeAuthenticated(
            context.account,
            requestFactory.townForm(
                guardedEntry.form.method,
                guardedEntry.form.actionUrl,
                guardedEntry.formEntries,
                HofRequestOrigin.INTERACTIVE,
            ),
            context.cookies + main.setCookies,
        )
        val entryPage = formParser.parse(entryResponse.body, entryResponse.finalUrl)
        timeHofStage(log, accountId, "town.projection") { projector(entryResponse.body, entryResponse.finalUrl, entryPage) }
    }

    /** 최신 GET과 그 응답의 두 form을 같은 계정 fence 안에서 각각 다시 해석하는 variant다. */
    fun <T> executeResolvedTwoStepProjectedWithScalars(
        accountId: Long,
        pageUrl: String,
        requiredEntrySubmitField: String,
        entryAction: (String, String, ParsedTownPage) -> TownActionRequest,
        finalAction: (String, String, ParsedTownPage) -> TownActionRequest,
        scalarValues: Map<String, String>,
        requiredScalarFields: Set<String>,
        requiredFinalSubmitField: String,
        projector: (String, String, app.spammy.hof.town.common.model.ParsedTownResult, ParsedTownPage) -> T,
    ): T = withAccountActionFence(accountId) {
        require(scalarValues.isNotEmpty() && scalarValues.keys == requiredScalarFields)
        require(scalarValues.size <= 8 && scalarValues.values.all { it.length <= 500 })
        val context = authenticatedContext(accountId)
        val main = executeAuthenticated(context.account, requestFactory.townPage(pageUrl, HofRequestOrigin.INTERACTIVE), context.cookies)
        val mainPage = formParser.parse(main.body, main.finalUrl)
        val guardedEntry = actionGuard.guard(mainPage, entryAction(main.body, main.finalUrl, mainPage))
        if (guardedEntry.form.submitFields.singleOrNull()?.name != requiredEntrySubmitField) {
            throw ApiException(ErrorCode.INVALID_REQUEST, "현재 HOF 1단계 작업 양식이 변경되었습니다.")
        }
        val entryResponse = executeAuthenticated(
            context.account,
            requestFactory.townForm(guardedEntry.form.method, guardedEntry.form.actionUrl, guardedEntry.formEntries, HofRequestOrigin.INTERACTIVE),
            context.cookies + main.setCookies,
        )
        val entryPage = formParser.parse(entryResponse.body, entryResponse.finalUrl)
        val guardedFinal = actionGuard.guard(entryPage, finalAction(entryResponse.body, entryResponse.finalUrl, entryPage))
        if (guardedFinal.form.submitFields.singleOrNull()?.name != requiredFinalSubmitField) {
            throw ApiException(ErrorCode.INVALID_REQUEST, "현재 HOF 최종 작업 양식이 변경되었습니다.")
        }
        val matchingForms = HofHtmlParser.parse(entryResponse.body, entryResponse.finalUrl).select("form").filter { domForm ->
            val controls = domForm.select("input,button,select,textarea")
                .filter { it.closest("form") === domForm && !it.hasAttr("disabled") }
            val names = controls.map { it.attr("name") }.toSet()
            val semanticForms = formParser.parse(domForm.outerHtml(), entryResponse.finalUrl).forms
            scalarValues.keys.all { it in names } && semanticForms.any {
                it.actionId == guardedFinal.form.actionId && it.method == guardedFinal.form.method && it.actionUrl == guardedFinal.form.actionUrl
            }
        }
        if (matchingForms.size != 1) throw ApiException(ErrorCode.INVALID_REQUEST, "현재 HOF 최종 입력 양식을 안전하게 확인하지 못했습니다.")
        val controlsByName = matchingForms.single().select("input,select,textarea")
            .filter { !it.hasAttr("disabled") && it.attr("name") in scalarValues.keys }
            .groupBy { it.attr("name") }
        if (scalarValues.keys.any { controlsByName[it].orEmpty().size != 1 }) {
            throw ApiException(ErrorCode.INVALID_REQUEST, "현재 HOF 최종 입력 필드가 변경되었습니다.")
        }
        val replacements = scalarValues.toMutableMap()
        val entries = guardedFinal.formEntries.map { field -> replacements.remove(field.name)?.let { field.copy(value = it) } ?: field }.toMutableList()
        val submitStart = entries.indexOfFirst { field -> guardedFinal.form.submitFields.any { it.name == field.name && it.value == field.value } }
            .let { if (it < 0) entries.size else it }
        replacements.forEach { (name, value) -> entries.add(submitStart, app.spammy.hof.external.model.HofFormField(name, value)) }
        val finalResponse = executeAuthenticated(
            context.account,
            requestFactory.townForm(guardedFinal.form.method, guardedFinal.form.actionUrl, entries, HofRequestOrigin.INTERACTIVE),
            context.cookies + main.setCookies + entryResponse.setCookies,
        )
        val result = resultParser.parse(finalResponse.body)
        val page = formParser.parse(finalResponse.body, finalResponse.finalUrl)
        timeHofStage(log, accountId, "town.projection") { projector(finalResponse.body, finalResponse.finalUrl, result, page) }
    }

    private fun <T> withAccountActionFence(accountId: Long, action: () -> T): T =
        mutationFence.execute(accountId, action)

    private fun authenticatedContext(accountId: Long): AuthenticatedContext {
        val account = accountQueryRepository.findById(accountId)
            ?: throw ApiException(ErrorCode.RESOURCE_NOT_FOUND, "HOF 계정을 찾지 못했습니다.")
        val cookies = cookieQueryRepository.findValueMapByAccountId(accountId).ifEmpty {
            throw ApiException(ErrorCode.HOF_SESSION_EXPIRED, "저장된 HOF 로그인 쿠키가 없습니다.")
        }
        return AuthenticatedContext(account, cookies)
    }

    private fun executeAuthenticated(
        account: HofAccountEntity,
        request: app.spammy.hof.external.model.HofRequest,
        cookies: Map<String, String>,
    ): HofHttpResponse {
        val response = gateway.execute(account.id, request, cookies)
        requireSuccessfulResponse(response)
        val login = loginStateParser.parse(response.body)
        if (login.hasLoginForm && !login.isLoggedIn) {
            throw ApiException(ErrorCode.HOF_SESSION_EXPIRED, "HOF 로그인 세션이 만료되었습니다.")
        }
        return response
    }

    private fun executeAuthenticatedWithoutCharacterRosterObservation(
        account: HofAccountEntity,
        request: app.spammy.hof.external.model.HofRequest,
        cookies: Map<String, String>,
    ): DeferredCharacterRosterHofResponse {
        val deferred = gateway.executeWithoutCharacterRosterObservation(account.id, request, cookies)
        requireSuccessfulResponse(deferred.response)
        val login = loginStateParser.parse(deferred.response.body)
        if (login.hasLoginForm && !login.isLoggedIn) {
            throw ApiException(ErrorCode.HOF_SESSION_EXPIRED, "HOF 로그인 세션이 만료되었습니다.")
        }
        return deferred
    }

    private fun requireSuccessfulResponse(response: HofHttpResponse) {
        if (response.statusCode in 200..299) return
        throw ApiException(
            ErrorCode.HOF_REQUEST_FAILED,
            "HOF 서버 응답을 확인할 수 없습니다. status=${response.statusCode}",
        )
    }

    private fun executeAuthenticatedForResolvedSequence(
        account: HofAccountEntity,
        request: app.spammy.hof.external.model.HofRequest,
        cookies: Map<String, String>,
        deferCharacterRosterObservation: Boolean,
    ): ResolvedSequenceResponse = if (deferCharacterRosterObservation) {
        executeAuthenticatedWithoutCharacterRosterObservation(account, request, cookies).let { deferred ->
            ResolvedSequenceResponse(deferred.response, deferred.responseObservedAt)
        }
    } else {
        ResolvedSequenceResponse(executeAuthenticated(account, request, cookies), null)
    }

    private data class AuthenticatedContext(
        val account: HofAccountEntity,
        val cookies: Map<String, String>,
    )

    private data class ContinuedObservedPage(
        val account: HofAccountEntity,
        val cookies: Map<String, String>,
        val html: String,
        val finalUrl: String,
        val page: ParsedTownPage,
    )

    private data class ContinuableProjection<T>(
        val value: T,
        val account: HofAccountEntity,
        val cookies: Map<String, String>,
        val html: String,
        val finalUrl: String,
        val page: ParsedTownPage,
    )

    private data class ResolvedFormSequenceResult(
        val account: HofAccountEntity,
        val actionBody: String,
        val actionUrl: String,
        val actionResult: app.spammy.hof.town.common.model.ParsedTownResult,
        val actionPage: ParsedTownPage,
        val followupBody: String?,
        val followupUrl: String?,
        val followupPage: ParsedTownPage?,
        val followupRosterObservedAt: Instant?,
        val actionRosterObservedAt: Instant?,
        val continuationCookies: Map<String, String>,
    )

    private data class ResolvedSequenceResponse(
        val response: HofHttpResponse,
        val deferredRosterObservedAt: Instant?,
    )

    private class FinalResolvedFormSubmissionUnconfirmed(
        val observedAt: Instant,
        cause: Throwable,
    ) : RuntimeException(cause)
}

class TownRequestContinuation internal constructor(
    internal val account: HofAccountEntity,
    internal val cookies: Map<String, String>,
)

data class TownProjectedObservation<T>(
    val value: T,
    val continuation: TownObservedPageContinuation,
)

internal class TownOptionSelection(
    val candidateId: String,
    val field: String,
    val submitField: String,
    val excludedActionFields: Set<String>,
    val resolveFormId: (html: String, finalUrl: String, page: ParsedTownPage) -> String?,
)

class TownObservedPageContinuation internal constructor(
    internal val account: HofAccountEntity,
    internal val pageUrl: String,
    internal val html: String,
    internal val finalUrl: String,
    internal val page: ParsedTownPage,
    internal val cookies: Map<String, String>,
    internal val fenceRevision: Long,
)

class ObservedTownActionPreconditionChangedException(
    message: String,
    cause: Throwable? = null,
) : RuntimeException(message, cause)
