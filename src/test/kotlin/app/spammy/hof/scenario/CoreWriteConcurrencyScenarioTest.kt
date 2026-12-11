package app.spammy.hof.scenario

import app.spammy.hof.account.entity.HofAccountEntity
import app.spammy.hof.auth.dto.AuthClientType
import app.spammy.hof.auth.repository.RefreshTokenQueryRepository
import app.spammy.hof.auth.service.AccountExecutionAuthorizationReader
import app.spammy.hof.auth.service.RefreshTokenService
import app.spammy.hof.automation.entity.AutomationEntryEntity
import app.spammy.hof.automation.entity.AutomationType
import app.spammy.hof.automation.entity.AutomationWaitReason
import app.spammy.hof.automation.entity.TypedAutomationActionRunEntity
import app.spammy.hof.automation.entity.TypedAutomationActionStatus
import app.spammy.hof.automation.entity.TypedAutomationLifecycle
import app.spammy.hof.automation.entity.TypedAutomationRuntimeStateEntity
import app.spammy.hof.automation.lease.AccountAutomationLeaseService
import app.spammy.hof.automation.outbox.AutomationOutboxQueryRepository
import app.spammy.hof.automation.outbox.AutomationOutboxService
import app.spammy.hof.automation.repository.TypedAutomationQueryRepository
import app.spammy.hof.automation.service.StoredTypedActionPayload
import app.spammy.hof.automation.service.StoredTypedAutomationAction
import app.spammy.hof.automation.service.StoredTypedAutomationActionCodec
import app.spammy.hof.automation.service.TypedAutomationRuntimeService
import app.spammy.hof.automation.service.TypedRuntimeAcquisition
import app.spammy.hof.automation.service.TypedRuntimeOutcome
import app.spammy.hof.automation.service.TypedRuntimeSubmission
import app.spammy.hof.common.error.ApiException
import app.spammy.hof.common.error.ErrorCode
import jakarta.persistence.EntityManager
import java.time.Duration
import java.time.Instant
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.http.MediaType
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post
import org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath
import org.springframework.test.web.servlet.result.MockMvcResultMatchers.status
import org.springframework.transaction.PlatformTransactionManager
import org.springframework.transaction.support.TransactionTemplate

class CoreWriteConcurrencyScenarioTest(
    @Autowired private val entities: EntityManager,
    @Autowired private val transactions: PlatformTransactionManager,
    @Autowired private val jdbc: JdbcTemplate,
    @Autowired private val refreshTokens: RefreshTokenService,
    @Autowired private val refreshTokenQueries: RefreshTokenQueryRepository,
    @Autowired private val authorization: AccountExecutionAuthorizationReader,
    @Autowired private val leaseService: AccountAutomationLeaseService,
    @Autowired private val runtime: TypedAutomationRuntimeService,
    @Autowired private val typedQueries: TypedAutomationQueryRepository,
    @Autowired private val outboxQueries: AutomationOutboxQueryRepository,
    @Autowired private val actionCodec: StoredTypedAutomationActionCodec,
) : ScenarioTestSupport() {

    @Test
    fun `동일 리프레시 토큰의 동시 회전은 한 건만 성공하고 나머지는 409 재시도를 요구하며 유예 이후 재사용은 패밀리를 폐기한다`() {
        val baseTime = Instant.parse("2026-09-05T00:00:00Z")
        clock.fix(baseTime)
        val account = createAccount("refresh-race-user")
        val original = refreshTokens.issue(account, AuthClientType.NATIVE.name)

        val ready = CountDownLatch(2)
        val start = CountDownLatch(1)
        val executor = Executors.newFixedThreadPool(2)
        try {
            val futures = List(2) {
                CompletableFuture.supplyAsync({
                    ready.countDown()
                    check(start.await(10, TimeUnit.SECONDS))
                    runCatching { refreshTokens.rotate(original.value) }
                }, executor)
            }
            assertTrue(ready.await(10, TimeUnit.SECONDS))
            start.countDown()

            val results = futures.map { it.get(10, TimeUnit.SECONDS) }
            val succeeded = results.filter { it.isSuccess }
            val failed = results.filter { it.isFailure }
            assertEquals(1, succeeded.size, "동시 회전 요청 중 정확히 하나만 성공해야 한다.")
            assertEquals(1, failed.size, "동시 회전 요청 중 나머지 하나는 충돌로 거절되어야 한다.")

            val conflict = assertIs<ApiException>(failed.single().exceptionOrNull())
            assertEquals(ErrorCode.REFRESH_RETRY_REQUIRED, conflict.errorCode)
            assertEquals(409, conflict.errorCode.status.value())

            val activeCount = TransactionTemplate(transactions).execute {
                refreshTokenQueries.countActiveByAccountId(account.id, clock.now())
            }
            assertEquals(1L, activeCount)
            assertTrue(authorization.isExecutionAllowed(account.id))

            // 유예 시간(10s) 이내 재요청은 HTTP 409 REFRESH_RETRY_REQUIRED로 패밀리를 유지한다.
            mvc.perform(
                post("/api/auth/refresh")
                    .contentType(MediaType.APPLICATION_JSON)
                    .content("""{"refreshToken":"${original.value}"}"""),
            )
                .andExpect(status().isConflict)
                .andExpect(jsonPath("$.code").value("REFRESH_RETRY_REQUIRED"))

            // 유예 시간(10s) 경과 후 이미 회전된 토큰을 재사용하면 HTTP 401과 함께 패밀리 전체 폐기가 커밋된다.
            clock.advance(Duration.ofSeconds(11))
            mvc.perform(
                post("/api/auth/refresh")
                    .contentType(MediaType.APPLICATION_JSON)
                    .content("""{"refreshToken":"${original.value}"}"""),
            )
                .andExpect(status().isUnauthorized)
                .andExpect(jsonPath("$.code").value("REFRESH_TOKEN_REUSED"))

            val remainingAfterReuse = TransactionTemplate(transactions).execute {
                refreshTokenQueries.countActiveByAccountId(account.id, clock.now())
            }
            assertEquals(0L, remainingAfterReuse, "재사용 탐지 예외에서도 패밀리 폐기가 롤백되지 않아야 한다.")
            val rotatedWinner = succeeded.single().getOrThrow()
            val error = assertFailsWith<ApiException> { refreshTokens.rotate(rotatedWinner.value) }
            assertEquals(ErrorCode.AUTH_TOKEN_INVALID, error.errorCode)
        } finally {
            start.countDown()
            executor.shutdownNow()
            assertTrue(executor.awaitTermination(10, TimeUnit.SECONDS))
        }
    }

    @Test
    fun `자동화 작업권 동시 획득 경합에서는 정확히 한 워커만 성공하고 만료 또는 소유자 해제 뒤에만 인계된다`() {
        val now = Instant.parse("2026-09-05T01:00:00Z")
        clock.fix(now)
        val account = createAccount("lease-race-user")

        val workerCount = 8
        val ready = CountDownLatch(workerCount)
        val start = CountDownLatch(1)
        val executor = Executors.newFixedThreadPool(workerCount)
        try {
            val attempts = (1..workerCount).map { index ->
                val ownerId = "worker-$index"
                CompletableFuture.supplyAsync({
                    ready.countDown()
                    check(start.await(10, TimeUnit.SECONDS))
                    ownerId to leaseService.tryAcquire(account.id, ownerId, now, Duration.ofSeconds(30))
                }, executor)
            }
            assertTrue(ready.await(10, TimeUnit.SECONDS))
            start.countDown()

            val results = attempts.map { it.get(10, TimeUnit.SECONDS) }
            val winners = results.filter { it.second }.map { it.first }
            assertEquals(1, winners.size, "동시 작업권 획득에서는 정확히 한 워커만 성공해야 한다: $results")
            val winner = winners.single()

            // 만료 전에는 다른 워커가 획득할 수 없고, 비소유자의 release도 무시된다.
            assertFalse(leaseService.tryAcquire(account.id, "intruder", now.plusSeconds(29), Duration.ofSeconds(30)))
            leaseService.release(account.id, "intruder")
            assertFalse(leaseService.tryAcquire(account.id, "intruder", now.plusSeconds(29), Duration.ofSeconds(30)))

            // 만료 시각에 도달하면 다른 워커가 작업권을 인계받을 수 있다.
            assertTrue(leaseService.tryAcquire(account.id, "takeover-worker", now.plusSeconds(30), Duration.ofSeconds(30)))
            assertFalse(leaseService.tryAcquire(account.id, winner, now.plusSeconds(31), Duration.ofSeconds(30)))

            // 소유자 해제 후 즉시 다른 워커가 획득할 수 있다.
            leaseService.release(account.id, "takeover-worker")
            assertTrue(leaseService.tryAcquire(account.id, "next-worker", now.plusSeconds(31), Duration.ofSeconds(30)))
        } finally {
            start.countDown()
            executor.shutdownNow()
            assertTrue(executor.awaitTermination(10, TimeUnit.SECONDS))
        }
    }

    @Test
    fun `런타임 실행권 경합과 완료-outbox 깨우기 기록은 원자적으로 수행되고 중복 완료는 추가 깨우기를 만들지 않는다`() {
        val now = Instant.parse("2026-09-05T02:00:00Z")
        clock.fix(now)
        val fixture = createRuntimeWithPreparedAction("runtime-wake-race")

        // 4개 워커가 동시에 runtime.acquire를 시도하면 정확히 1개만 Acquired, 나머지는 Busy
        val workerCount = 4
        val ready = CountDownLatch(workerCount)
        val start = CountDownLatch(1)
        val executor = Executors.newFixedThreadPool(workerCount)
        val winnerExecution = try {
            val attempts = List(workerCount) {
                CompletableFuture.supplyAsync({
                    ready.countDown()
                    check(start.await(10, TimeUnit.SECONDS))
                    runtime.acquire(fixture.accountId)
                }, executor)
            }
            assertTrue(ready.await(10, TimeUnit.SECONDS))
            start.countDown()

            val results = attempts.map { it.get(10, TimeUnit.SECONDS) }
            val acquired = results.filterIsInstance<TypedRuntimeAcquisition.Acquired>()
            val busy = results.filterIsInstance<TypedRuntimeAcquisition.Busy>()
            assertEquals(1, acquired.size, "동시 런타임 획득에서 정확히 하나만 실행권을 얻어야 한다.")
            assertEquals(workerCount - 1, busy.size)
            acquired.single().execution
        } finally {
            start.countDown()
            executor.shutdownNow()
            assertTrue(executor.awaitTermination(10, TimeUnit.SECONDS))
        }

        // 전송 시작 후 ActionSucceeded + 미래 convergenceRecheckAt 완료 -> 상태·해제·두 outbox 행이 원자 커밋
        assertIs<TypedRuntimeSubmission.Started>(runtime.beginSubmission(winnerExecution))
        val probeAt = now.plusSeconds(15)
        val firstCompletion = runtime.complete(
            winnerExecution,
            TypedRuntimeOutcome.ActionSucceeded("TYPED_ACTION_COMPLETED"),
            convergenceRecheckAt = probeAt,
        )
        assertTrue(firstCompletion.applied)

        val actionStatus = jdbc.queryForObject(
            "select status from typed_automation_action_runs where id = ?",
            String::class.java,
            fixture.actionId,
        )
        assertEquals("SUCCEEDED", actionStatus)
        val stateAfterSuccess = requireNotNull(typedQueries.findRuntimeState(fixture.accountId))
        assertNull(stateAfterSuccess.leaseToken)

        val immediateWakes = outboxQueries.findUnpublished(now.plusSeconds(1), topics = setOf(AutomationOutboxService.WAKEUP_TOPIC))
            .filter { it.account.id == fixture.accountId }
        val allWakes = outboxQueries.findUnpublished(probeAt, topics = setOf(AutomationOutboxService.WAKEUP_TOPIC))
            .filter { it.account.id == fixture.accountId }
        assertEquals(1, immediateWakes.size)
        assertEquals(2, allWakes.size, "즉시 깨우기와 미래 수렴 재확인 깨우기가 서로 덮어쓰지 않고 함께 기록되어야 한다.")
        val reasons = allWakes.map { mapper.readTree(it.payload)["reason"].asString() }.toSet()
        assertEquals(setOf("TYPED_ACTION_COMPLETED", "TYPED_CONVERGENCE_PROBE"), reasons)

        // 같은 실행권으로 중복 complete 호출 시 반영되지 않으며 추가 outbox 행을 만들지 않는다.
        val duplicate = runtime.complete(
            winnerExecution,
            TypedRuntimeOutcome.ActionSucceeded("DUPLICATE_WAKE"),
            convergenceRecheckAt = probeAt.plusSeconds(5),
        )
        assertFalse(duplicate.applied)
        assertEquals(
            2,
            outboxQueries.findUnpublished(probeAt.plusSeconds(10), topics = setOf(AutomationOutboxService.WAKEUP_TOPIC))
                .count { it.account.id == fixture.accountId },
        )

        // 다음 라운드 완료 시 기본 간격(3초)과 outbox 깨우기가 함께 커밋된다.
        val roundExecution = assertIs<TypedRuntimeAcquisition.Acquired>(runtime.acquire(fixture.accountId)).execution
        val roundResult = runtime.complete(roundExecution, TypedRuntimeOutcome.RoundCompleted())
        assertTrue(roundResult.applied)
        assertEquals(now.plusSeconds(3), roundResult.nextAttemptAt)
        val stateAfterRound = requireNotNull(typedQueries.findRuntimeState(fixture.accountId))
        assertEquals(AutomationWaitReason.LOOP_INTERVAL, stateAfterRound.waitReason)
        assertNull(stateAfterRound.leaseToken)
        assertIs<TypedRuntimeAcquisition.Busy>(runtime.acquire(fixture.accountId))
        val roundWakeCount = outboxQueries.findUnpublished(now.plusSeconds(3), topics = setOf(AutomationOutboxService.WAKEUP_TOPIC))
            .filter { it.account.id == fixture.accountId }
            .count { mapper.readTree(it.payload)["reason"].asString() == "TYPED_NEXT_ROUND" }
        assertEquals(1, roundWakeCount)
    }

    private fun createAccount(loginId: String): HofAccountEntity = requireNotNull(
        TransactionTemplate(transactions).execute {
            HofAccountEntity(loginId = loginId, encryptedPassword = "fixture", createdAt = clock.now()).also {
                entities.persist(it)
                entities.flush()
            }
        },
    )

    private fun createRuntimeWithPreparedAction(loginId: String): RuntimeActionFixture = requireNotNull(
        TransactionTemplate(transactions).execute {
            val now = clock.now()
            val account = HofAccountEntity(loginId = loginId, encryptedPassword = "fixture", createdAt = now)
            entities.persist(account)
            entities.flush()
            val entry = AutomationEntryEntity(
                account = account,
                type = AutomationType.QUEST,
                singletonTypeMarker = AutomationType.QUEST,
                priority = 0,
                enabled = true,
                createdAt = now,
                updatedAt = now,
            )
            entities.persist(entry)
            entities.flush()
            entities.persist(
                TypedAutomationRuntimeStateEntity(
                    accountId = account.id,
                    account = account,
                    lifecycleStatus = TypedAutomationLifecycle.RUNNING,
                    createdAt = now,
                    updatedAt = now,
                ),
            )
            val stored = StoredTypedAutomationAction(
                entryId = entry.id,
                executionIdentity = "exec-$loginId",
                payload = StoredTypedActionPayload.QuestClaim("quest-1", "claim-1"),
                settingsRevision = entry.settingsRevision,
            )
            val encoded = actionCodec.encode(stored)
            val action = TypedAutomationActionRunEntity(
                account = account,
                entry = entry,
                executionIdentity = stored.executionIdentity,
                actionKind = "QUEST_CLAIM",
                payloadJson = encoded.json,
                actionFingerprint = encoded.fingerprint,
                status = TypedAutomationActionStatus.PREPARED,
                leaseToken = "initial-prepare",
                createdAt = now,
                updatedAt = now,
            )
            entities.persist(action)
            entities.flush()
            RuntimeActionFixture(account.id, action.id)
        },
    )

    private data class RuntimeActionFixture(val accountId: Long, val actionId: Long)
}
