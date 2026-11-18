package app.spammy.hof.captcha.service

import app.spammy.hof.auth.service.AccountExecutionAuthorizationReader
import app.spammy.hof.auth.service.AccountExecutionSubmissionGate
import app.spammy.hof.captcha.config.CaptchaAutoSolveProperties
import app.spammy.hof.captcha.dto.CaptchaChallengeResponse
import app.spammy.hof.common.error.ApiException
import app.spammy.hof.common.error.ErrorCode
import app.spammy.hof.external.client.HofCaptchaRetryException
import org.slf4j.LoggerFactory
import org.springframework.stereotype.Service
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock

enum class CaptchaAutoSolveOutcome {
    SOLVED,
    MANUAL_INPUT_REQUIRED,
    NO_PENDING_CHALLENGE,
    CANCELLED,
}

@Service
class CaptchaAutoSolveCoordinator(
    private val captchaService: CaptchaService,
    private val recognizer: CaptchaImageRecognizer,
    private val properties: CaptchaAutoSolveProperties,
    private val executionAuthorization: AccountExecutionAuthorizationReader? = null,
    private val submissionGate: AccountExecutionSubmissionGate? = null,
    private val passMaintenance: CaptchaPassMaintenanceService? = null,
) {
    private val log = LoggerFactory.getLogger(javaClass)
    private val accountLocks = Array(LOCK_STRIPES) { ReentrantLock() }

    fun solve(accountId: Long, challengeId: Long): CaptchaAutoSolveOutcome =
        solveWithManualFallback(accountId, challengeId, allowVigilantePass = true)

    /** 지연된 일반 캡차 사건이 통행증 인증으로 바뀌어도 예약 실행을 우회하지 않는다. */
    fun solveDetected(accountId: Long, challengeId: Long): CaptchaAutoSolveOutcome =
        solveWithManualFallback(accountId, challengeId, allowVigilantePass = false)

    private fun solveWithManualFallback(accountId: Long, challengeId: Long, allowVigilantePass: Boolean): CaptchaAutoSolveOutcome =
        accountLock(accountId).withLock {
            if (!allowVigilantePass && captchaService.isVigilantePassChallenge(accountId, challengeId)) {
                return@withLock CaptchaAutoSolveOutcome.CANCELLED
            }
            solveLocked(
                accountId,
                challengeId,
                authorizeSubmission = {
                    hasActiveSessionWithoutSubmissionGate(accountId) &&
                        (allowVigilantePass || !captchaService.isVigilantePassChallenge(accountId, challengeId))
                },
                manualInputRequired = { attemptCount ->
                    captchaService.markManualInputRequired(accountId, challengeId, attemptCount)
                },
                propagateInfrastructureFailure = false,
                allowVigilantePass = allowVigilantePass,
            )
        }

    /** 선제 갱신은 실제 HOF 답안 POST 직전에 영속 실행 권한을 다시 확인한다. */
    fun solve(
        accountId: Long,
        challengeId: Long,
        authorizeSubmission: (() -> Boolean)?,
    ): CaptchaAutoSolveOutcome = solve(accountId, challengeId, authorizeSubmission, null)

    /** 선제 갱신 terminal callback은 유지보수 상태와 수동 challenge 안내를 한 commit으로 묶는다. */
    fun solve(
        accountId: Long,
        challengeId: Long,
        authorizeSubmission: (() -> Boolean)?,
        manualInputRequired: ((Int) -> Unit)?,
    ): CaptchaAutoSolveOutcome =
        accountLock(accountId).withLock {
            solveLocked(
                accountId,
                challengeId,
                authorizeSubmission = {
                    hasActiveSessionWithoutSubmissionGate(accountId) &&
                        requireNotNull(authorizeSubmission).invoke()
                },
                manualInputRequired = manualInputRequired ?: { attemptCount ->
                    captchaService.markManualInputRequired(accountId, challengeId, attemptCount)
                },
                propagateInfrastructureFailure = true,
                scheduled = true,
            )
        }

    private fun solveLocked(
        accountId: Long,
        challengeId: Long,
        authorizeSubmission: () -> Boolean,
        manualInputRequired: (Int) -> Unit,
        propagateInfrastructureFailure: Boolean,
        allowVigilantePass: Boolean = true,
        scheduled: Boolean = false,
    ): CaptchaAutoSolveOutcome {
        if (!properties.enabled) return CaptchaAutoSolveOutcome.MANUAL_INPUT_REQUIRED

        var challenge = captchaService.findCurrent(accountId)
            ?.takeIf { it.id == challengeId }
            ?: return CaptchaAutoSolveOutcome.NO_PENDING_CHALLENGE

        var hofFailureCount = 0
        var consecutiveOcrFailureCount = 0
        try {
            while (hofFailureCount < properties.maxAttempts) {
                challenge = prepareIfRequired(accountId, challenge, allowVigilantePass, scheduled)
                if (challenge.status == STATUS_ANSWERED) return CaptchaAutoSolveOutcome.SOLVED
                if (challenge.id != challengeId) return CaptchaAutoSolveOutcome.NO_PENDING_CHALLENGE

                val image = captchaService.loadImage(accountId, challengeId, challenge.preparationVersion)
                val recognition = try {
                    recognizer.recognize(image)
                } catch (error: Exception) {
                    consecutiveOcrFailureCount += 1
                    log.warn(
                        "CAPTCHA OCR request failed accountId={} challengeId={} consecutiveOcrFailures={} errorType={}",
                        accountId,
                        challengeId,
                        consecutiveOcrFailureCount,
                        error.javaClass.name,
                    )
                    if (consecutiveOcrFailureCount >= properties.maxOcrFailures) {
                        manualInputRequired(0)
                        return CaptchaAutoSolveOutcome.MANUAL_INPUT_REQUIRED
                    }
                    waitBeforeOcrRetry()
                    continue
                }
                if (recognition == null) {
                    consecutiveOcrFailureCount += 1
                    log.info(
                        "CAPTCHA OCR returned no answer accountId={} challengeId={} consecutiveOcrFailures={}",
                        accountId,
                        challengeId,
                        consecutiveOcrFailureCount,
                    )
                    if (consecutiveOcrFailureCount >= properties.maxOcrFailures) {
                        manualInputRequired(0)
                        return CaptchaAutoSolveOutcome.MANUAL_INPUT_REQUIRED
                    }
                    captchaService.invalidateCurrentPreparation(accountId)
                    challenge = captchaService.findCurrent(accountId)
                        ?: return CaptchaAutoSolveOutcome.NO_PENDING_CHALLENGE
                    waitBeforeOcrRetry()
                    continue
                }
                consecutiveOcrFailureCount = 0

                log.info(
                    "Submitting CAPTCHA OCR answer accountId={} challengeId={} hofAttempt={}",
                    accountId,
                    challengeId,
                    hofFailureCount + 1,
                )
                while (true) {
                    try {
                        challenge = submitAutomaticAnswer(
                            accountId,
                            challengeId,
                            recognition,
                            challenge.preparationVersion,
                            authorizeSubmission,
                        ) ?: return CaptchaAutoSolveOutcome.CANCELLED
                        break
                    } catch (_: CaptchaSubmissionAuthorizationCancelledException) {
                        return CaptchaAutoSolveOutcome.CANCELLED
                    } catch (_: HofCaptchaRetryException) {
                        // Governor가 다음 CAPTCHA 호출에 전용 간격을 적용한 뒤 권한부터 다시 확인한다.
                    }
                }
                if (challenge.status == STATUS_ANSWERED) return CaptchaAutoSolveOutcome.SOLVED
                hofFailureCount += 1
            }
        } catch (error: Exception) {
            if (error is CaptchaSubmissionAuthorizationCancelledException) return CaptchaAutoSolveOutcome.CANCELLED
            if (propagateInfrastructureFailure) throw error
            if (error is ApiException && error.errorCode == ErrorCode.HOF_REQUEST_FAILED &&
                captchaService.isVigilantePassChallenge(accountId, challengeId)
            ) {
                captchaService.invalidatePreparation(accountId, challengeId)
                passMaintenance?.scheduleConfirmationRetry(accountId, "explicit-ocr-answer-result-unknown")
                return CaptchaAutoSolveOutcome.CANCELLED
            }
            log.warn(
                "CAPTCHA automatic solve failed accountId={} challengeId={} errorType={} message={}",
                accountId,
                challengeId,
                error.javaClass.name,
                error.message,
            )
            manualInputRequired(0)
            return CaptchaAutoSolveOutcome.MANUAL_INPUT_REQUIRED
        }

        manualInputRequired(properties.maxAttempts)
        return CaptchaAutoSolveOutcome.MANUAL_INPUT_REQUIRED
        }

    /** 분산 gate가 있으면 shared lock 안의 사전 검사가 권위이며 제출 transaction 안에서 새 connection을 열지 않는다. */
    private fun hasActiveSessionWithoutSubmissionGate(accountId: Long): Boolean =
        submissionGate != null || executionAuthorization?.isExecutionAllowed(accountId) != false

    /** 앱 세션 로그아웃과 실제 CAPTCHA POST를 분산 shared/exclusive lock으로 직렬화한다. */
    private fun submitAutomaticAnswer(
        accountId: Long,
        challengeId: Long,
        recognition: CaptchaRecognition,
        preparationVersion: Int,
        authorizeSubmission: () -> Boolean,
    ): CaptchaChallengeResponse? {
        val gate = submissionGate ?: return captchaService.submitAutomaticAnswer(
            accountId,
            challengeId,
            recognition,
            preparationVersion,
            authorizeSubmission,
        )
        var response: CaptchaChallengeResponse? = null
        val authorized = gate.executeIfAuthorized(accountId, Runnable {
            response = captchaService.submitAutomaticAnswer(
                accountId,
                challengeId,
                recognition,
                preparationVersion,
                authorizeSubmission,
            )
        })
        return if (authorized) requireNotNull(response) else null
    }

    private fun prepareIfRequired(
        accountId: Long,
        challenge: CaptchaChallengeResponse,
        allowVigilantePass: Boolean,
        scheduled: Boolean,
    ): CaptchaChallengeResponse =
        if (challenge.status == STATUS_DETECTED) retryCaptcha503 {
            if (scheduled) captchaService.prepareScheduledCurrent(accountId)
            else captchaService.prepareCurrent(accountId, allowVigilantePass)
        } else challenge

    private fun <T> retryCaptcha503(action: () -> T): T {
        while (true) {
            try {
                return action()
            } catch (_: HofCaptchaRetryException) {
                // Governor가 다음 CAPTCHA 호출에 전용 간격을 적용하고 이전 transaction은 이미 종료됐다.
            }
        }
    }

    private fun waitBeforeOcrRetry() {
        if (properties.ocrRetryDelay.isZero) return
        try {
            Thread.sleep(properties.ocrRetryDelay.toMillis())
        } catch (error: InterruptedException) {
            Thread.currentThread().interrupt()
            throw IllegalStateException("Interrupted while waiting to retry OCR", error)
        }
    }

    private fun accountLock(accountId: Long): ReentrantLock =
        accountLocks[Math.floorMod(accountId.hashCode(), accountLocks.size)]

    private companion object {
        const val LOCK_STRIPES = 64
        const val STATUS_DETECTED = "DETECTED"
        const val STATUS_ANSWERED = "ANSWERED"
    }
}
