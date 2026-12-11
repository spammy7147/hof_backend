package app.spammy.hof.status.service

import app.spammy.hof.account.entity.HofAccountEntity
import app.spammy.hof.captcha.service.CaptchaPassMaintenanceService
import app.spammy.hof.captcha.service.CaptchaService
import app.spammy.hof.captcha.service.VigilantePassState
import app.spammy.hof.character.service.CharacterRosterObservationTransaction
import app.spammy.hof.external.model.HofCharacter
import app.spammy.hof.external.model.HofMainStatus
import app.spammy.hof.town.common.service.AccountHofMutationFence
import jakarta.annotation.PreDestroy
import java.time.Instant
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import org.slf4j.LoggerFactory
import org.slf4j.MDC
import org.springframework.stereotype.Service

/** 홈 요청 스레드 밖에서 계정별 최신 관측을 상태, 통행증, 명단 순서로 반영한다. */
@Service
class DeferredHomeObservations(
    private val snapshots: HofStatusSnapshotService,
    private val passMaintenance: CaptchaPassMaintenanceService,
    private val captcha: CaptchaService,
    private val roster: CharacterRosterObservationTransaction,
    private val mutationFence: AccountHofMutationFence,
    private val transactions: DeferredHomeObservationTransaction,
) {
    private val log = LoggerFactory.getLogger(javaClass)
    private val pending = ConcurrentHashMap<Long, PendingObservations>()
    private val executor = Executors.newSingleThreadScheduledExecutor { task ->
        Thread(task, "hof-home-observations").apply { isDaemon = true }
    }.also {
        it.scheduleWithFixedDelay(::reconcilePending, 0, RETRY_DELAY_MILLIS, TimeUnit.MILLISECONDS)
    }

    fun submit(accountId: Long, observation: DeferredHomeObservation): Instant? {
        val timing = ObservationTiming(observation, System.nanoTime(), MDC.get("requestId"))
        val pass = runCatching { passMaintenance.parseObservation(observation.html) }
            .onFailure { error -> log.warn("HOF home pass parsing failed accountId={}", accountId, error) }
            .getOrNull()
        val incoming = PendingObservations(
            status = observation.status?.let { Projection(timing, it) },
            pass = pass?.let { PendingPass(Projection(timing, it)) },
            roster = observation.roster?.let { Projection(timing, it) },
        )
        if (!incoming.isEmpty()) pending.merge(accountId, incoming, PendingObservations::merge)
        return observation.requestStartedAt.takeIf { observation.roster != null }
    }

    /** 상태·통행증을 이미 동기 반영한 호출자가 캐릭터 명단 관측만 비동기로 위임한다. */
    fun submitRoster(
        accountId: Long,
        roster: List<HofCharacter>,
        requestStartedAt: Instant,
        responseObservedAt: Instant,
        lastHofLoginAt: Instant?,
    ): Instant {
        val timing = ObservationTiming(
            requestStartedAt = requestStartedAt,
            responseObservedAt = responseObservedAt,
            lastHofLoginAt = lastHofLoginAt,
            queuedAt = System.nanoTime(),
            requestId = MDC.get("requestId"),
        )
        val incoming = PendingObservations(status = null, pass = null, roster = Projection(timing, roster))
        pending.merge(accountId, incoming, PendingObservations::merge)
        return requestStartedAt
    }

    fun isRosterPending(accountId: Long): Boolean = pending[accountId]?.roster != null

    /** 테스트 격리 시 대기 관측을 비우고 진행 중인 백그라운드 반영이 끝날 때까지 대기한다. */
    internal fun clearPending() {
        pending.clear()
        executor.submit {}.get(5, TimeUnit.SECONDS)
        pending.clear()
    }

    private fun reconcilePending() {
        pending.forEach(::reconcile)
    }

    private fun reconcile(accountId: Long, observations: PendingObservations) {
        observations.status?.let { status ->
            val done = attempt(accountId, status.timing, "status") {
                record(accountId, status) { account ->
                    snapshots.recordLocked(account, status.value, status.timing.requestStartedAt)
                } != null
            }
            if (!done) return
            finish(accountId) { if (it.status === status) it.copy(status = null) else it }
        }
        observations.pass?.let { pass ->
            if (!reconcilePass(accountId, pass)) return
            finish(accountId) { if (it.pass === pass) it.copy(pass = null) else it }
        }
        val rosterObservation = observations.roster ?: return
        val done = attempt(accountId, rosterObservation.timing, "roster") {
            mutationFence.tryExecuteChange(accountId) {
                val current = pending[accountId]
                if (current?.roster !== rosterObservation) return@tryExecuteChange false
                if (current.status != null || current.pass != null) return@tryExecuteChange null
                record(accountId, rosterObservation) { account ->
                    roster.recordLocked(account, rosterObservation.value, rosterObservation.timing.requestStartedAt, preserveNewerRecords = true)
                }
            }
        }
        if (done) finish(accountId) { if (it.roster === rosterObservation) it.copy(roster = null) else it }
    }

    private fun reconcilePass(accountId: Long, pass: PendingPass): Boolean {
        val observation = pass.observation
        val timing = observation.timing
        if (!pass.committed) {
            val done = attempt(accountId, timing, "pass") {
                record(accountId, observation) { account ->
                    passMaintenance.recordObservationLocked(account, observation.value, timing.requestStartedAt, timing.responseObservedAt) {
                        pass.resolveChallenge = true
                    }
                } != null
            }
            if (!done) return false
            pass.committed = true
        }
        if (!pass.resolveChallenge) return true
        return attempt(accountId, timing, "pass-challenge") {
            record(accountId, observation) {
                if (pending[accountId]?.pass !== pass) return@record false
                if (!passMaintenance.isLatestValidObservation(accountId, timing.requestStartedAt)) return@record false
                captcha.resolveCurrentPassChallengeLocked(accountId, timing.responseObservedAt)
            } != null
        }
    }

    private fun record(accountId: Long, projection: Projection<*>, write: (HofAccountEntity) -> Boolean): Boolean? =
        transactions.record(accountId, projection.timing.lastHofLoginAt, write)

    private fun finish(accountId: Long, clear: (PendingObservations) -> PendingObservations) {
        pending.computeIfPresent(accountId) { _, current -> clear(current).takeUnless(PendingObservations::isEmpty) }
    }

    private fun attempt(accountId: Long, timing: ObservationTiming, stage: String, write: () -> Boolean): Boolean {
        if (System.nanoTime() - timing.queuedAt >= MAX_WAIT_NANOS) return true
        return timing.requestId?.let { MDC.putCloseable("requestId", it) }.use {
            try {
                write()
            } catch (error: Exception) {
                log.warn("HOF home observation failed accountId={} observedAt={} stage={}", accountId, timing.requestStartedAt, stage, error)
                true
            }
        }
    }

    @PreDestroy
    fun stop() {
        executor.shutdownNow()
    }

    private data class PendingObservations(
        val status: Projection<HofMainStatus>?,
        val pass: PendingPass?,
        val roster: Projection<List<HofCharacter>>?,
    ) {
        fun isEmpty(): Boolean = status == null && pass == null && roster == null

        fun merge(newer: PendingObservations): PendingObservations = PendingObservations(
            status = newer.status?.takeIf { it.timing.isNewerThan(status?.timing) } ?: status,
            pass = newer.pass?.takeIf { it.observation.timing.isNewerThan(pass?.observation?.timing) } ?: pass,
            roster = newer.roster?.takeIf { it.timing.isNewerThan(roster?.timing) } ?: roster,
        )
    }

    private class PendingPass(val observation: Projection<VigilantePassState>) {
        var committed = false
        var resolveChallenge = false
    }

    private data class Projection<T>(val timing: ObservationTiming, val value: T)

    private class ObservationTiming(
        val requestStartedAt: Instant,
        val responseObservedAt: Instant,
        val lastHofLoginAt: Instant?,
        val queuedAt: Long,
        val requestId: String?,
    ) {
        constructor(observation: DeferredHomeObservation, queuedAt: Long, requestId: String?) : this(
            requestStartedAt = observation.requestStartedAt,
            responseObservedAt = observation.responseObservedAt,
            lastHofLoginAt = observation.lastHofLoginAt,
            queuedAt = queuedAt,
            requestId = requestId,
        )

        fun isNewerThan(other: ObservationTiming?): Boolean = other == null || requestStartedAt.isAfter(other.requestStartedAt)
    }

    private companion object {
        const val RETRY_DELAY_MILLIS = 100L
        val MAX_WAIT_NANOS = TimeUnit.MINUTES.toNanos(2)
    }
}

data class DeferredHomeObservation(
    val status: HofMainStatus?,
    val html: String,
    val roster: List<HofCharacter>?,
    val requestStartedAt: Instant,
    val responseObservedAt: Instant,
    val lastHofLoginAt: Instant?,
)
