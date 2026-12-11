package app.spammy.hof.character.service

import app.spammy.hof.external.model.HofCharacter
import app.spammy.hof.town.common.service.AccountHofMutationFence
import jakarta.annotation.PreDestroy
import java.time.Instant
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import org.slf4j.LoggerFactory
import org.slf4j.MDC
import org.springframework.stereotype.Service

/** 홈 상태가 읽은 명단을 계정별 최신 한 건만 보관하고 기존 변경 잠금에서 반영한다. */
@Service
class DeferredHomeRosterObservations(
    private val rosterObservations: CharacterRosterObservationService,
    private val mutationFence: AccountHofMutationFence,
    private val transactions: CharacterRosterObservationTransaction,
) {
    private val log = LoggerFactory.getLogger(javaClass)
    private val pending = ConcurrentHashMap<Long, PendingObservation>()
    private val executor = Executors.newSingleThreadScheduledExecutor { task ->
        Thread(task, "hof-home-roster").apply { isDaemon = true }
    }.also {
        it.scheduleWithFixedDelay(::reconcilePending, 0, RETRY_DELAY_MILLIS, TimeUnit.MILLISECONDS)
    }

    fun submit(accountId: Long, observation: DeferredHomeRosterObservation): Instant? {
        if (!rosterObservations.isHofHome(observation.finalUrl)) return null
        val incoming = PendingObservation(observation, System.nanoTime(), MDC.get("requestId"))
        pending.merge(accountId, incoming) { existing, newer ->
            if (newer.observation.requestStartedAt.isAfter(existing.observation.requestStartedAt)) newer else existing
        }
        return observation.requestStartedAt
    }

    fun isPending(accountId: Long): Boolean = pending.containsKey(accountId)

    private fun reconcilePending() {
        pending.forEach { (accountId, item) ->
            if (System.nanoTime() - item.queuedAt >= MAX_WAIT_NANOS || reconcile(accountId, item)) {
                pending.remove(accountId, item)
            }
        }
    }

    private fun reconcile(accountId: Long, item: PendingObservation): Boolean {
        val requestContext = item.requestId?.let { MDC.putCloseable("requestId", it) }
        return requestContext.use {
            try {
                mutationFence.tryExecuteChange(accountId) {
                    if (pending[accountId] !== item) return@tryExecuteChange false
                    transactions.recordDeferred(accountId, item.observation)
                }
            } catch (error: Exception) {
                log.warn(
                    "HOF home roster observation failed accountId={} observedAt={}",
                    accountId, item.observation.requestStartedAt, error,
                )
                // 다음 정상 홈 조회는 원본 명단을 다시 읽으므로 실패한 관측은 유지하지 않는다.
                true
            }
        }
    }

    @PreDestroy
    fun stop() {
        executor.shutdownNow()
    }

    private data class PendingObservation(
        val observation: DeferredHomeRosterObservation,
        val queuedAt: Long,
        val requestId: String?,
    )

    private companion object {
        const val RETRY_DELAY_MILLIS = 100L
        val MAX_WAIT_NANOS = TimeUnit.MINUTES.toNanos(2)
    }
}

data class DeferredHomeRosterObservation(
    val finalUrl: String,
    val roster: List<HofCharacter>,
    val requestStartedAt: Instant,
    val lastHofLoginAt: Instant?,
)
