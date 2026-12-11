package app.spammy.hof.captcha.service

import app.spammy.hof.account.entity.HofAccountEntity
import app.spammy.hof.account.repository.AccountQueryRepository
import app.spammy.hof.captcha.dto.CaptchaPassMaintenanceResponse
import app.spammy.hof.captcha.dto.CaptchaPassMaintenanceLifecycleState
import app.spammy.hof.captcha.entity.CaptchaPassMaintenanceEntity
import app.spammy.hof.captcha.repository.CaptchaPassMaintenanceCommandRepository
import app.spammy.hof.captcha.repository.CaptchaPassMaintenanceQueryRepository
import app.spammy.hof.common.error.ApiException
import app.spammy.hof.common.error.ErrorCode
import app.spammy.hof.common.time.TimeProvider
import java.time.Duration
import java.time.Instant
import java.util.UUID
import kotlin.random.Random
import org.jsoup.Jsoup
import org.springframework.context.ApplicationEventPublisher
import org.springframework.stereotype.Service
import org.springframework.transaction.annotation.Propagation
import org.springframework.transaction.annotation.Transactional

/** 모든 HOF 응답에서 계정 전역 통행증 상태를 관측하고 자동 갱신 정책 상태를 소유한다. */
@Service
class CaptchaPassMaintenanceService(
    private val accounts: AccountQueryRepository,
    private val queries: CaptchaPassMaintenanceQueryRepository,
    private val commands: CaptchaPassMaintenanceCommandRepository,
    private val parser: CaptchaChallengeParser,
    private val timeProvider: TimeProvider,
    private val events: ApplicationEventPublisher,
    private val random: Random = Random.Default,
) {
    @Transactional(propagation = Propagation.REQUIRES_NEW)
    fun observe(
        accountId: Long,
        html: String,
        requestStartedAt: Instant,
        responseObservedAt: Instant,
    ): Boolean {
        val observed = parseObservation(html) ?: return false
        val account = accounts.findByIdForUpdate(accountId) ?: return false
        return recordObservationLocked(account, observed, requestStartedAt, responseObservedAt)
    }

    internal fun parseObservation(html: String): VigilantePassState? =
        parser.parseVigilantePassState(Jsoup.parse(html)).takeIf { it.required || it.remainingSeconds != null }

    internal fun recordObservationLocked(
        account: HofAccountEntity,
        observed: VigilantePassState,
        requestStartedAt: Instant,
        responseObservedAt: Instant,
        onValidPassCommitted: (() -> Unit)? = null,
    ): Boolean {
        val accountId = account.id
        val existing = queries.findByAccountId(accountId)
        if (existing?.observedAt?.isAfter(requestStartedAt) == true) return false

        val state = existing ?: CaptchaPassMaintenanceEntity(
            account = account,
            updatedAt = responseObservedAt,
        )
        // 새 응답의 최소 만료도 이전 관측의 최대 만료를 넘는 경우만 외부 재발급이다.
        // 응답 지연이나 카운트다운 반올림만으로 같은 통행증의 예약을 다시 뽑지 않는다.
        val externallyRenewed = !observed.required && (
            state.passState == CaptchaPassMaintenanceEntity.PASS_REQUIRED ||
                state.validUntil?.let { previousUntil ->
                    requestStartedAt.plusSeconds(requireNotNull(observed.remainingSeconds).toLong())
                        .isAfter(previousUntil.plusSeconds(1))
                } == true
            )
        if (state.nextAuthenticationAt == null || externallyRenewed) scheduleAuthentication(state, responseObservedAt)
        state.observedAt = requestStartedAt
        state.updatedAt = responseObservedAt
        if (observed.required) {
            state.passState = CaptchaPassMaintenanceEntity.PASS_REQUIRED
            state.remainingSeconds = null
            state.validUntil = null
            if (
                state.enabled &&
                !state.authSuspended &&
                state.lastResult !in PARKED_RESULTS
            ) {
                state.nextRefreshAt = state.nextAuthenticationAt
            }
        } else {
            val remaining = requireNotNull(observed.remainingSeconds)
            val validUntil = responseObservedAt.plusSeconds(remaining.toLong())
            state.passState = CaptchaPassMaintenanceEntity.PASS_VALID
            state.remainingSeconds = remaining
            state.validUntil = validUntil
            if (state.enabled && !state.authSuspended) {
                state.nextRefreshAt = maxOf(requireNotNull(state.nextAuthenticationAt), validUntil.plusSeconds(1))
            }
            state.retryCount = 0
            state.lastResult = if (state.lastAttemptAt == null) state.lastResult else RESULT_VALID_CONFIRMED
            state.manualChallengeId = null
            state.notificationKey = null
        }
        commands.save(state)
        if (!observed.required) events.publishEvent(CaptchaPassValidObservedEvent(accountId, onValidPassCommitted))
        return true
    }

    internal fun isLatestValidObservation(accountId: Long, observedAt: Instant): Boolean =
        queries.findByAccountId(accountId)?.let {
            it.passState == CaptchaPassMaintenanceEntity.PASS_VALID && it.observedAt == observedAt &&
                it.validUntil?.isAfter(timeProvider.now()) == true
        } == true

    @Transactional(readOnly = true)
    fun get(accountId: Long): CaptchaPassMaintenanceResponse {
        accounts.findById(accountId)
            ?: throw ApiException(ErrorCode.RESOURCE_NOT_FOUND, "HOF 계정을 찾지 못했습니다.")
        return queries.findByAccountId(accountId)
            ?.let { state -> state.toResponse(timeProvider.now()) }
            ?: CaptchaPassMaintenanceResponse(
                enabled = true,
                authSuspended = false,
                passState = CaptchaPassMaintenanceEntity.PASS_UNKNOWN,
                remainingSeconds = null,
                validUntil = null,
                observedAt = null,
                nextRefreshAt = null,
                lastAttemptAt = null,
                lastResult = null,
                manualChallengeId = null,
                lifecycleState = CaptchaPassMaintenanceLifecycleState.UNKNOWN,
                userActionRequired = false,
            )
    }

    /** 답안 commit과 함께 예약을 보존해 후속 callback 유실에도 다음 회차를 복구한다. */
    @Transactional
    fun recordAuthenticationSuccess(accountId: Long, challengeId: Long, answeredAt: Instant) {
        val account = accounts.findByIdForUpdate(accountId) ?: return
        val state = queries.findByAccountId(accountId) ?: CaptchaPassMaintenanceEntity(
            account = account,
            updatedAt = answeredAt,
        )
        if (state.lastAnsweredChallengeId?.let { it >= challengeId } == true) return
        scheduleAuthentication(state, answeredAt)
        state.lastAnsweredChallengeId = challengeId
        // 이전 필요 표식이나 카운트다운은 새 답안의 사후 상태가 아니다.
        state.passState = CaptchaPassMaintenanceEntity.PASS_UNKNOWN
        state.remainingSeconds = null
        state.validUntil = null
        state.retryCount = 0
        state.lastResult = RESULT_RENEWED
        state.manualChallengeId = null
        state.notificationKey = null
        state.nextRefreshAt = answeredAt.takeIf { state.enabled && !state.authSuspended }
        state.updatedAt = timeProvider.now()
        commands.save(state)
    }

    @Transactional
    fun setEnabled(accountId: Long, enabled: Boolean): CaptchaPassMaintenanceResponse {
        val now = timeProvider.now()
        val account = accounts.findByIdForUpdate(accountId)
            ?: throw ApiException(ErrorCode.RESOURCE_NOT_FOUND, "HOF 계정을 찾지 못했습니다.")
        val state = queries.findByAccountId(accountId) ?: CaptchaPassMaintenanceEntity(
            account = account,
            updatedAt = now,
        )
        state.enabled = enabled
        state.updatedAt = now
        if (enabled) {
            resumeCheck(state, now)
        } else {
            if (state.runPhase !in setOf(RUN_SUBMITTING, RUN_RECONCILING)) clearLease(state, now)
            if (state.lastResult != RESULT_MANUAL_REQUIRED) state.lastResult = RESULT_DISABLED
        }
        return commands.save(state).toResponse(now)
    }

    /** 실행 직전 계정 row와 상태 row를 잠그고 동일 계정의 만료 갱신을 한 작업자에게만 임대한다. */
    @Transactional
    fun claimDue(accountId: Long): CaptchaPassMaintenanceClaim? {
        val now = timeProvider.now()
        val account = accounts.findByIdForUpdate(accountId) ?: return null
        val state = queries.findByAccountId(accountId) ?: CaptchaPassMaintenanceEntity(
            account = account,
            nextRefreshAt = now.plusSeconds(bootstrapJitterSeconds(accountId)),
            updatedAt = now,
        ).also(commands::save)
        if (!state.enabled || state.authSuspended) return null

        if (state.nextRefreshAt == null) {
            state.nextRefreshAt = now.plusSeconds(bootstrapJitterSeconds(accountId))
            state.updatedAt = now
            commands.save(state)
            return null
        }
        if (state.nextRefreshAt?.isAfter(now) == true || state.leaseUntil?.isAfter(now) == true) return null

        val token = UUID.randomUUID().toString()
        state.leaseToken = token
        state.leaseUntil = now.plusSeconds(LEASE_SECONDS)
        state.runPhase = RUN_PREPARING
        state.lastAttemptAt = now
        state.updatedAt = now
        commands.save(state)
        return CaptchaPassMaintenanceClaim(accountId, token)
    }

    @Transactional
    fun finishValid(accountId: Long, token: String, renewed: Boolean) {
        withLease(accountId, token) { state, now ->
            state.retryCount = 0
            state.lastResult = if (renewed) RESULT_RENEWED else RESULT_VALID_CONFIRMED
            state.nextRefreshAt = authenticationCheckAt(state)
            clearLease(state, now)
        }
    }

    /** 첫 상태 확인이나 직접 인증과 경합해도 예정 시각 전에 자동 준비를 시작하지 않는다. */
    @Transactional
    fun deferUntilScheduled(accountId: Long, token: String): Boolean {
        var deferred = false
        withLease(accountId, token) { state, now ->
            if (state.nextAuthenticationAt == null) scheduleAuthentication(state, now)
            if (requireNotNull(state.nextAuthenticationAt).isAfter(now)) {
                state.nextRefreshAt = authenticationCheckAt(state)
                clearLease(state, now)
                deferred = true
            }
        }
        return deferred
    }

    @Transactional
    fun finishOcrConfigurationRequired(accountId: Long, token: String) {
        withLease(accountId, token) { state, now ->
            state.lastResult = RESULT_OCR_CONFIGURATION_REQUIRED
            state.nextRefreshAt = null
            clearLease(state, now)
        }
    }

    @Transactional
    fun finishManualRequired(accountId: Long, token: String, challengeId: Long): Boolean =
        withLease(accountId, token) { state, now ->
            state.lastResult = RESULT_MANUAL_REQUIRED
            state.manualChallengeId = challengeId
            state.nextRefreshAt = null
            clearLease(state, now)
        }

    @Transactional
    fun finishLoginRequired(accountId: Long, token: String): Boolean =
        withLease(accountId, token) { state, now ->
            state.lastResult = RESULT_HOF_LOGIN_REQUIRED
            state.nextRefreshAt = null
            clearLease(state, now)
        }

    @Transactional
    fun scheduleRetry(accountId: Long, token: String, reason: String) {
        withLease(accountId, token) { state, now ->
            val delay = RETRY_DELAYS_SECONDS.getOrElse(state.retryCount) { RETRY_DELAYS_SECONDS.last() }
            state.retryCount += 1
            state.lastResult = RESULT_RETRY_SCHEDULED
            state.nextRefreshAt = now.plusSeconds(delay)
            state.notificationKey = reason.take(100)
            clearLease(state, now)
        }
    }

    @Transactional(readOnly = true)
    fun findDueAccountIds(now: Instant): List<Long> = queries.findDueAccountIds(now)

    @Transactional
    fun beginSubmission(accountId: Long, token: String): Boolean = authorizeSubmission(accountId, token)

    /** challenge 준비를 마치고 OCR 단계에 진입했음을 별도 상태로 노출한다. */
    @Transactional
    fun beginRecognition(accountId: Long, token: String): Boolean {
        accounts.findByIdForUpdate(accountId) ?: return false
        val state = queries.findByAccountId(accountId)
            ?.takeIf {
                it.leaseToken == token &&
                    it.runPhase == RUN_PREPARING &&
                    it.enabled &&
                    !it.authSuspended &&
                    it.nextAuthenticationAt?.isAfter(timeProvider.now()) != true
            }
            ?: return false
        state.runPhase = RUN_RECOGNIZING
        state.updatedAt = timeProvider.now()
        commands.save(state)
        return true
    }

    /** OCR이 만든 답안을 원격 제출하기 직전마다 설정과 인증 권한을 다시 검사한다. */
    @Transactional
    fun authorizeSubmission(accountId: Long, token: String): Boolean {
        accounts.findByIdForUpdate(accountId) ?: return false
        val state = queries.findByAccountId(accountId)
            ?.takeIf {
                it.leaseToken == token &&
                    it.runPhase in setOf(RUN_PREPARING, RUN_RECOGNIZING, RUN_SUBMITTING) &&
                    it.enabled &&
                    !it.authSuspended &&
                    it.nextAuthenticationAt?.isAfter(timeProvider.now()) != true
            }
            ?: return false
        if (state.runPhase in setOf(RUN_PREPARING, RUN_RECOGNIZING)) {
            state.runPhase = RUN_SUBMITTING
            state.updatedAt = timeProvider.now()
            commands.save(state)
        }
        return true
    }

    @Transactional
    fun beginReconciliation(accountId: Long, token: String): Boolean {
        accounts.findByIdForUpdate(accountId) ?: return false
        val state = queries.findByAccountId(accountId)
            ?.takeIf {
                it.leaseToken == token &&
                    (
                        it.runPhase == RUN_SUBMITTING ||
                            (it.runPhase in setOf(RUN_PREPARING, RUN_RECOGNIZING) &&
                                it.enabled && !it.authSuspended)
                    )
            }
            ?: return false
        state.runPhase = RUN_RECONCILING
        state.updatedAt = timeProvider.now()
        commands.save(state)
        return true
    }

    /** 제출 직전 권한이 사라졌으면 원격 변경 없이 현재 정책 상태로 임대를 닫는다. */
    @Transactional
    fun finishCancelled(accountId: Long, token: String) {
        withLease(accountId, token) { state, now ->
            state.nextRefreshAt = authenticationCheckAt(state)
            when {
                state.authSuspended && state.lastResult != RESULT_MANUAL_REQUIRED ->
                    state.lastResult = RESULT_AUTH_SUSPENDED
                !state.enabled && state.lastResult != RESULT_MANUAL_REQUIRED ->
                    state.lastResult = RESULT_DISABLED
            }
            clearLease(state, now)
        }
    }

    @Transactional
    fun finishSuspended(accountId: Long, token: String) {
        withLease(accountId, token) { state, now ->
            if (state.lastResult != RESULT_MANUAL_REQUIRED) state.lastResult = RESULT_AUTH_SUSPENDED
            clearLease(state, now)
        }
    }

    @Transactional
    fun suspendForAuthentication(accountId: Long) {
        val now = timeProvider.now()
        val account = accounts.findByIdForUpdate(accountId) ?: return
        val state = queries.findByAccountId(accountId) ?: CaptchaPassMaintenanceEntity(
            account = account,
            updatedAt = now,
        )
        state.authSuspended = true
        if (state.lastResult != RESULT_MANUAL_REQUIRED) state.lastResult = RESULT_AUTH_SUSPENDED
        if (state.runPhase !in setOf(RUN_SUBMITTING, RUN_RECONCILING)) clearLease(state, now)
        state.updatedAt = now
        commands.save(state)
    }

    @Transactional
    fun resumeAfterAuthentication(accountId: Long) {
        val now = timeProvider.now()
        val account = accounts.findByIdForUpdate(accountId) ?: return
        val state = queries.findByAccountId(accountId) ?: CaptchaPassMaintenanceEntity(
            account = account,
            updatedAt = now,
        )
        state.authSuspended = false
        if (state.enabled && state.runPhase == null) {
            resumeCheck(state, now)
        }
        if (state.lastResult == RESULT_AUTH_SUSPENDED) state.lastResult = null
        state.updatedAt = now
        commands.save(state)
    }

    /** 수동 답안은 성공했지만 사후 상태 GET이 실패했을 때 다음 실행도 반드시 상태 조회부터 시작하게 한다. */
    @Transactional(propagation = Propagation.REQUIRES_NEW)
    fun scheduleConfirmationRetry(accountId: Long, reason: String) {
        val now = timeProvider.now()
        val account = accounts.findByIdForUpdate(accountId) ?: return
        val state = queries.findByAccountId(accountId) ?: CaptchaPassMaintenanceEntity(
            account = account,
            updatedAt = now,
        )
        state.manualChallengeId = null
        state.retryCount = 1
        state.lastResult = RESULT_RETRY_SCHEDULED
        state.notificationKey = reason.take(100)
        state.nextRefreshAt = now.plusSeconds(RETRY_DELAYS_SECONDS.first())
        // A common answer-completion hook can run while proactive renewal still owns the lease.
        // Its fresh GET is authoritative, so hand the run back to the scheduler instead of
        // letting the coordinator apply a second retry decision to the same failure.
        clearLease(state, now)
        commands.save(state)
    }

    private fun withLease(
        accountId: Long,
        token: String,
        update: (CaptchaPassMaintenanceEntity, Instant) -> Unit,
    ): Boolean {
        accounts.findByIdForUpdate(accountId) ?: return false
        val state = queries.findByAccountId(accountId)?.takeIf { it.leaseToken == token } ?: return false
        update(state, timeProvider.now())
        commands.save(state)
        return true
    }

    private fun clearLease(state: CaptchaPassMaintenanceEntity, now: Instant) {
        state.leaseToken = null
        state.leaseUntil = null
        state.runPhase = null
        state.updatedAt = now
    }

    private fun scheduleAuthentication(state: CaptchaPassMaintenanceEntity, basisAt: Instant) {
        state.authenticationBasisAt = basisAt
        state.nextAuthenticationAt = basisAt.plusSeconds(random.nextLong(1_800L, 7_201L))
    }

    /** 중단 중에도 저장한 실패 대기 기한은 유지하고 실제 실행 여부는 enabled/authSuspended로 제한한다. */
    private fun resumeCheck(state: CaptchaPassMaintenanceEntity, now: Instant) {
        if (state.retryCount > 0 && state.nextRefreshAt != null) {
            state.nextRefreshAt = maxOf(now, requireNotNull(state.nextRefreshAt))
            state.lastResult = RESULT_RETRY_SCHEDULED
        } else {
            state.nextRefreshAt = now
            if (state.lastResult == RESULT_DISABLED) state.lastResult = null
        }
    }

    private fun authenticationCheckAt(state: CaptchaPassMaintenanceEntity): Instant? {
        if (!state.enabled || state.authSuspended) return null
        val planned = state.nextAuthenticationAt ?: return null
        return maxOf(planned, state.validUntil?.plusSeconds(1) ?: planned)
    }

    private fun bootstrapJitterSeconds(accountId: Long): Long =
        Math.floorMod(accountId, BOOTSTRAP_WINDOW_SECONDS).toLong()

    private fun CaptchaPassMaintenanceEntity.toResponse(now: Instant): CaptchaPassMaintenanceResponse {
        val currentRemaining = validUntil?.let { until ->
            Duration.between(now, until).seconds.coerceAtLeast(0).coerceAtMost(Int.MAX_VALUE.toLong()).toInt()
        }
        return CaptchaPassMaintenanceResponse.from(this).copy(
            remainingSeconds = if (passState == CaptchaPassMaintenanceEntity.PASS_VALID) {
                currentRemaining
            } else {
                null
            },
        )
    }

    companion object {
        const val RESULT_VALID_CONFIRMED = "VALID_CONFIRMED"
        const val RESULT_DISABLED = "DISABLED"
        const val RESULT_RENEWED = "RENEWED"
        const val RESULT_OCR_CONFIGURATION_REQUIRED = "OCR_CONFIGURATION_REQUIRED"
        const val RESULT_MANUAL_REQUIRED = "MANUAL_REQUIRED"
        const val RESULT_HOF_LOGIN_REQUIRED = "HOF_LOGIN_REQUIRED"
        const val RESULT_RETRY_SCHEDULED = "RETRY_SCHEDULED"
        const val RESULT_AUTH_SUSPENDED = "AUTH_SUSPENDED"
        const val RUN_PREPARING = "PREPARING"
        const val RUN_RECOGNIZING = "RECOGNIZING"
        const val RUN_SUBMITTING = "SUBMITTING"
        const val RUN_RECONCILING = "RECONCILING"
        private const val LEASE_SECONDS = 120L
        private const val BOOTSTRAP_WINDOW_SECONDS = 300
        private val RETRY_DELAYS_SECONDS = listOf(60L, 300L, 900L)
        private val PARKED_RESULTS = setOf(
            RESULT_MANUAL_REQUIRED,
            RESULT_OCR_CONFIGURATION_REQUIRED,
            RESULT_HOF_LOGIN_REQUIRED,
            RESULT_RETRY_SCHEDULED,
        )
    }
}

data class CaptchaPassMaintenanceClaim(
    val accountId: Long,
    val token: String,
)

data class CaptchaPassValidObservedEvent(val accountId: Long, val onCommitted: (() -> Unit)? = null)
