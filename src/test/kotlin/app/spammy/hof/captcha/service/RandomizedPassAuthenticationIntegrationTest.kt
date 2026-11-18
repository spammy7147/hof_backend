package app.spammy.hof.captcha.service

import app.spammy.hof.account.entity.HofAccountEntity
import app.spammy.hof.account.entity.HofCookieEntity
import app.spammy.hof.auth.service.AccountExecutionAuthorizationReader
import app.spammy.hof.automation.convergence.ConvergenceStore
import app.spammy.hof.automation.entity.AutomationEntryEntity
import app.spammy.hof.automation.entity.AutomationType
import app.spammy.hof.automation.entity.PresetSelectionMode
import app.spammy.hof.automation.entity.TypedAutomationLifecycle
import app.spammy.hof.automation.entity.TypedAutomationRuntimeStateEntity
import app.spammy.hof.automation.outbox.AutomationOutboxPublisher
import app.spammy.hof.automation.port.AutomationWakeupPort
import app.spammy.hof.automation.service.*
import app.spammy.hof.battle.dto.BattlePatternLoadRequest
import app.spammy.hof.captcha.controller.CaptchaController
import app.spammy.hof.captcha.dto.SubmitCaptchaAnswerRequest
import app.spammy.hof.captcha.entity.CaptchaChallengeEntity
import app.spammy.hof.character.entity.CharacterEntity
import app.spammy.hof.external.client.HofBinaryGateway
import app.spammy.hof.external.client.HofGateway
import app.spammy.hof.external.model.HofBinaryResponse
import app.spammy.hof.external.model.HofHttpMethod
import app.spammy.hof.external.model.HofHttpResponse
import app.spammy.hof.external.model.HofRequest
import app.spammy.hof.external.model.HofRequestOrigin
import app.spammy.hof.external.client.HofRequestFactory
import app.spammy.hof.status.entity.HofStatusSnapshotEntity
import jakarta.persistence.EntityManager
import java.time.LocalDate
import java.time.Instant
import java.time.Duration
import java.util.UUID
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.TimeUnit
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import kotlin.test.*
import kotlin.random.Random
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.EnumSource
import org.junit.jupiter.params.provider.ValueSource
import app.spammy.hof.auth.service.AccountAuthenticationLifecycleService
import org.mockito.Mockito
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.context.annotation.Import
import org.springframework.core.task.SyncTaskExecutor
import org.springframework.core.task.TaskExecutor
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.test.context.ActiveProfiles
import org.springframework.test.context.bean.override.mockito.MockitoBean
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean
import org.springframework.transaction.PlatformTransactionManager
import org.springframework.transaction.support.TransactionTemplate

@SpringBootTest(properties = [
    "hof.automation-convergence.mode=ACTIVE",
    "hof.captcha-auto-solve.enabled=true",
    "hof.captcha-auto-solve.base-url=https://ocr.example.test",
    "hof.captcha-auto-solve.token=aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa",
    "hof.captcha-auto-solve.ocr-retry-delay=0ms",
])
@ActiveProfiles("test")
@Import(AutomationRecoveryIntegrationTest.Config::class)
class RandomizedPassAuthenticationIntegrationTest {
    @Autowired private lateinit var entityManager: EntityManager
    @Autowired private lateinit var transactions: PlatformTransactionManager
    @Autowired private lateinit var jdbc: JdbcTemplate
    @Autowired private lateinit var clock: AutomationRecoveryIntegrationTest.RecoveryClock
    @Autowired private lateinit var maintenance: CaptchaPassMaintenanceService
    @Autowired private lateinit var renewal: CaptchaPassRenewalCoordinator
    @Autowired private lateinit var publisher: AutomationOutboxPublisher
    @Autowired private lateinit var wakeups: AutomationWakeupPort
    @Autowired private lateinit var transport: AutomationRecoveryIntegrationTest.ConsumerReplayTransport
    @Autowired private lateinit var convergence: ConvergenceStore
    @MockitoSpyBean private lateinit var captcha: CaptchaService
    @Autowired private lateinit var controller: CaptchaController
    @Autowired private lateinit var automaticListener: CaptchaAutoSolveListener
    @Autowired private lateinit var statusRefresher: CaptchaPassStatusRefresher
    @Autowired private lateinit var authentication: AccountAuthenticationLifecycleService
    @MockitoBean private lateinit var gateway: HofGateway
    @MockitoBean private lateinit var images: HofBinaryGateway
    @MockitoBean private lateinit var recognizer: CaptchaImageRecognizer
    @MockitoBean private lateinit var preflight: AutomationDailyPreflight
    @MockitoBean private lateinit var random: Random
    @MockitoBean(name = "captchaAutoSolveTaskExecutor") private lateinit var captchaExecutor: TaskExecutor
    @MockitoSpyBean private lateinit var authorization: AccountExecutionAuthorizationReader
    @MockitoSpyBean private lateinit var decisions: AutomationDecisionSource
    private var accountId = 0L
    private var entryId = 0L
    @Volatile private var passValidUntil: Instant? = null
    private val passValid: Boolean get() = passValidUntil?.isAfter(clock.now()) == true
    private val requests = CopyOnWriteArrayList<HofRequest>()
    private val tasks = CopyOnWriteArrayList<CompletableFuture<Void>>()
    private val characters = listOf("900001", "900002")
    private var homeFailures = 0
    private var loseAnswerResponse = false
    private var failAnswerBeforeApply = false
    private var preparations = 0
    private var ambiguousAnswerStatus: Int? = null

    @BeforeEach
    fun prepare() {
        clock.current = Instant.parse("2026-09-04T00:00:00Z")
        transport.delivered.clear()
        Mockito.`when`(random.nextLong(1_800L, 7_201L)).thenReturn(5_400L)
        TransactionTemplate(transactions).executeWithoutResult {
            val account = HofAccountEntity(loginId = "random-pass-${UUID.randomUUID()}", encryptedPassword = "test", createdAt = clock.now())
            entityManager.persist(account)
            entityManager.flush()
            accountId = account.id
            val entry = AutomationEntryEntity(account = account, type = AutomationType.UNION, priority = 0,
                enabled = true, createdAt = clock.now(), updatedAt = clock.now())
            entityManager.persist(entry)
            entityManager.flush()
            entryId = entry.id
            entityManager.persist(HofCookieEntity(account = account, name = "PHPSESSID", value = "test-session", updatedAt = clock.now()))
            entityManager.persist(HofStatusSnapshotEntity(account = account, playerName = "테스트", funds = 1,
                timeCurrent = 100, timeMax = 100, work = "", auction = "", observedAt = clock.now()))
            entityManager.persist(TypedAutomationRuntimeStateEntity(accountId = accountId, account = account,
                lifecycleStatus = TypedAutomationLifecycle.RUNNING, createdAt = clock.now(), updatedAt = clock.now()))
            characters.forEach { id -> entityManager.persist(CharacterEntity(account = account, hofCharacterId = id,
                name = id, job = "Knight", updatedAt = clock.now())) }
        }
        Mockito.doReturn(true).`when`(authorization).isExecutionAllowed(accountId)
        Mockito.`when`(preflight.ensureReady(accountId)).thenReturn(AutomationDailyPreflight.Result.Ready)
        Mockito.doAnswer {
            AutomationCoordination.Runnable(entryId, BattleMapAutomationAction(
                accountId, LocalDate.of(2026, 9, 4), "union", "0003", PresetSelectionMode.EXPLICIT,
                1L, 1, UUID.randomUUID().toString(), source = BattleAutomationActionSource.UNION_AUTOMATION,
                resolvedParty = ResolvedAutomationParty(characters, characters.map { BattlePatternLoadRequest(it, 1) }),
                mapName = "도적소탕",
            ), emptyList())
        }.`when`(decisions).select(accountId)
        Mockito.doAnswer { invocation ->
            val work = invocation.getArgument<Runnable>(0)
            tasks += CompletableFuture.runAsync(work)
            null
        }.`when`(captchaExecutor).execute(Mockito.any(Runnable::class.java))
        Mockito.`when`(recognizer.recognize(Mockito.any(CaptchaImageResponse::class.java) ?: CaptchaImageResponse("image/png", byteArrayOf(1))))
            .thenReturn(CaptchaRecognition("1234", "test"))
        Mockito.`when`(images.get(Mockito.eq(accountId), Mockito.any(HofRequestOrigin::class.java) ?: HofRequestOrigin.CAPTCHA, Mockito.anyString(), Mockito.anyMap()))
            .thenReturn(HofBinaryResponse(200, "https://hof.zerosic.com/captcha.png", "image/png", byteArrayOf(1)))
        Mockito.doAnswer { invocation ->
            val request = invocation.getArgument<HofRequest>(1)
            requests += request
            if (request.url.contains("menu=police") && request.method == HofHttpMethod.POST && ambiguousAnswerStatus != null) {
                return@doAnswer HofHttpResponse(requireNotNull(ambiguousAnswerStatus), request.url,
                    if (ambiguousAnswerStatus == 500) "통행증이 발급되었습니다." else "", emptyMap())
            }
            if (!request.url.contains("menu=police") && homeFailures > 0) {
                homeFailures--
                throw IllegalStateException("controlled home transport failure")
            }
            val body = when {
                request.url.contains("menu=police") && request.method == HofHttpMethod.POST -> {
                    if (failAnswerBeforeApply) {
                        failAnswerBeforeApply = false
                        throw IllegalStateException("controlled answer transport failure before apply")
                    }
                    passValidUntil = clock.now().plusSeconds(1_800)
                    if (loseAnswerResponse) {
                        loseAnswerResponse = false
                        throw IllegalStateException("controlled response lost after remote commit")
                    }
                    "통행증이 발급되었습니다."
                }
                request.url.contains("menu=police") && passValid -> "통행증이 발급되었습니다."
                request.url.contains("menu=police") -> """<form action='index.php?menu=police' method='post'>
                    <input type='hidden' name='nonce' value='${++preparations}'>
                    <img src='captcha.png'><input name='captcha'><input type='submit' value='인증'></form>"""
                request.url.contains("?char=") -> if (passValid) {
                    app.spammy.hof.character.service.currentPatternForm() + app.spammy.hof.character.service.savedPatternLoadForm(1)
                } else "자경단에서 통행증을 발급받아주세요."
                request.method == HofHttpMethod.POST && !passValid -> "자경단에서 통행증을 발급받아주세요."
                request.method == HofHttpMethod.POST -> """<h2>Show Detail( 1 turns. )</h2><h1>테스트은(는) 승리했다!</h1>
                    <div>남은 HP : 0/100 생존자 : 0/1 총 데미지 : 0</div>
                    <div>남은 HP : 100/100 생존자 : 1/1 총 데미지 : 100 턴 : 1/100 획득 경험치 : 1 획득 Funds : $ 1</div>"""
                else -> "<a href='index.php?union=0003'>도적소탕</a>" +
                    characters.joinToString("") { "<a href='index.php?char=$it'>$it</a>" }
            }
            HofHttpResponse(200, request.url, menu() + "<div id='menu2'>Funds : $ 1 Time : 100/100</div>" + body, emptyMap())
        }.`when`(gateway).execute(Mockito.eq(accountId), Mockito.any(HofRequest::class.java) ?: HofRequestFactory().home(), Mockito.anyMap())
    }

    @AfterEach
    fun cleanup() {
        tasks.forEach { it.get(10, TimeUnit.SECONDS) }
        transport.delivered.forEach { jdbc.update("delete from automation_consumed_events where event_id = ?", it) }
        if (accountId != 0L) jdbc.update("delete from hof_accounts where id = ?", accountId)
    }

    @ParameterizedTest
    @ValueSource(strings = ["DETECT", "PREPARE"])
    fun `예약 검사 뒤 외부 인증을 관측해도 남은 자동 작업은 새 준비와 인식을 시작하지 않는다`(boundary: String) {
        maintenance.observe(accountId, menu(), clock.now().minusSeconds(5_400), clock.now().minusSeconds(5_400))
        val reached = CountDownLatch(1)
        val resume = CountDownLatch(1)
        val pause = org.mockito.stubbing.Answer<Any?> { invocation ->
            reached.countDown()
            assertTrue(resume.await(10, TimeUnit.SECONDS))
            invocation.callRealMethod()
        }
        if (boundary == "DETECT") {
            Mockito.doAnswer(pause).`when`(captcha).detectAndRecord(Mockito.any(HofAccountEntity::class.java)
                ?: HofAccountEntity(loginId = "matcher", encryptedPassword = "test", createdAt = clock.now()),
                Mockito.eq(CaptchaPassRenewalCoordinator.REQUIRED_PASS_HTML) ?: "", Mockito.anyString(), Mockito.eq(false))
        } else {
            Mockito.doAnswer(pause).`when`(captcha).prepareScheduledCurrent(accountId)
        }
        val worker = Executors.newSingleThreadExecutor()
        try {
            val automatic = worker.submit { renewal.runDue(accountId) }
            assertTrue(reached.await(10, TimeUnit.SECONDS))
            passValidUntil = clock.now().plusSeconds(1_800)
            statusRefresher.refresh(accountId)
            assertEquals(if (boundary == "DETECT") "PREPARING" else "RECOGNIZING",
                jdbc.queryForObject("select run_phase from captcha_pass_maintenance where account_id = ?", String::class.java, accountId))
            val before = requests.size
            resume.countDown()
            automatic.get(10, TimeUnit.SECONDS)
            assertEquals(before, requests.size, "새 미래 예약을 저장한 뒤 자동 준비 GET도 보내지 않는다.")
            assertNull(captcha.findCurrent(accountId), "성공 뒤 늦은 합성 관측으로 새 challenge를 만들지 않는다.")
            Mockito.verifyNoInteractions(recognizer)
            assertEquals(clock.now().plusSeconds(5_400), maintenance.get(accountId).nextAuthenticationAt)
        } finally {
            resume.countDown()
            worker.shutdownNow()
            worker.awaitTermination(10, TimeUnit.SECONDS)
        }
    }

    @ParameterizedTest
    @ValueSource(ints = [200, 500])
    fun `미확정 또는 오류 답안 응답은 성공 회차를 만들지 않고 짧게 재확인한다`(status: Int) {
        maintenance.observe(accountId, menu(), clock.now().minusSeconds(5_400), clock.now().minusSeconds(5_400))
        val original = maintenance.get(accountId).nextAuthenticationAt
        ambiguousAnswerStatus = status
        val scheduler = CaptchaPassMaintenanceScheduler(maintenance, renewal, clock, SyncTaskExecutor())
        scheduler.runDue()
        assertEquals(original, maintenance.get(accountId).nextAuthenticationAt)
        assertEquals(clock.now().plusSeconds(60), maintenance.get(accountId).nextRefreshAt)
        assertFalse(passValid)
        ambiguousAnswerStatus = null
        clock.current = assertNotNull(maintenance.get(accountId).nextRefreshAt)
        scheduler.runDue()
        assertTrue(passValid)
        assertEquals(clock.now().plusSeconds(5_400), maintenance.get(accountId).nextAuthenticationAt)
    }

    @ParameterizedTest
    @ValueSource(strings = ["ANSWER", "OCR"])
    fun `직접 답안 응답 유실도 기존 예약을 바꾸지 않고 상태 재확인부터 복구한다`(source: String) {
        maintenance.observe(accountId, menu(), clock.now(), clock.now())
        wakeups.wake(accountId, "LOST_MANUAL_PASS_TEST")
        publisher.publishBatch()
        val original = maintenance.get(accountId).nextAuthenticationAt
        val prepared = controller.prepareCurrent(accountId)
        loseAnswerResponse = true
        if (source == "ANSWER") {
            assertFailsWith<app.spammy.hof.common.error.ApiException> {
                controller.submitAnswer(accountId, prepared.id, SubmitCaptchaAnswerRequest("1234", prepared.preparationVersion))
            }
        } else controller.retryAutomaticSolve(accountId, prepared.id)
        assertEquals(original, maintenance.get(accountId).nextAuthenticationAt)
        assertEquals(clock.now().plusSeconds(60), maintenance.get(accountId).nextRefreshAt)
        clock.current = assertNotNull(maintenance.get(accountId).nextRefreshAt)
        CaptchaPassMaintenanceScheduler(maintenance, renewal, clock, SyncTaskExecutor()).runDue()
        assertEquals(1, requests.count { it.url.contains("menu=police") && it.method == HofHttpMethod.POST })
        assertEquals(clock.now().plusSeconds(5_400), maintenance.get(accountId).nextAuthenticationAt)
        assertNull(TransactionTemplate(transactions).execute { convergence.activeBattleGate(accountId) })
        publisher.publishBatch()
        Mockito.verify(decisions, Mockito.atLeast(2)).select(accountId)
    }

    @Test
    fun `원격 적용 전 답안 실패도 새 상태와 새 준비 양식으로만 재시도한다`() {
        maintenance.observe(accountId, menu(), clock.now().minusSeconds(5_400), clock.now().minusSeconds(5_400))
        failAnswerBeforeApply = true
        val scheduler = CaptchaPassMaintenanceScheduler(maintenance, renewal, clock, SyncTaskExecutor())
        scheduler.runDue()
        assertFalse(passValid)
        clock.current = assertNotNull(maintenance.get(accountId).nextRefreshAt)
        val before = requests.size
        scheduler.runDue()
        assertFalse(requests[before].url.contains("menu=police"))
        val answers = requests.filter { it.url.contains("menu=police") && it.method == HofHttpMethod.POST }
        assertEquals(2, answers.size)
        assertNotEquals(answers[0].formFields["nonce"], answers[1].formFields["nonce"])
        assertTrue(passValid)
        assertEquals(clock.now().plusSeconds(5_400), maintenance.get(accountId).nextAuthenticationAt)
    }

    @Test
    fun `통신 실패 재확인은 기존 scheduler에서 1 5 15 15분을 소비하고 성공 전 재추첨하지 않는다`() {
        maintenance.observe(accountId, menu(), clock.now().minusSeconds(5_400), clock.now().minusSeconds(5_400))
        val original = maintenance.get(accountId).nextAuthenticationAt
        homeFailures = 4
        val scheduler = CaptchaPassMaintenanceScheduler(maintenance, renewal, clock, SyncTaskExecutor())
        for (delay in listOf(60L, 300L, 900L, 900L)) {
            scheduler.runDue()
            val retry = clock.now().plusSeconds(delay)
            assertEquals(retry, maintenance.get(accountId).nextRefreshAt)
            assertEquals(original, maintenance.get(accountId).nextAuthenticationAt)
            assertNull(TransactionTemplate(transactions).execute { convergence.activeBattleGate(accountId) })
            clock.current = retry.minusSeconds(1)
            val before = requests.size
            scheduler.runDue()
            assertEquals(before, requests.size)
            clock.current = retry
        }
        scheduler.runDue()
        assertEquals(1, requests.count { it.url.contains("menu=police") && it.method == HofHttpMethod.POST })
        assertEquals(clock.now().plusSeconds(5_400), maintenance.get(accountId).nextAuthenticationAt)
    }

    @ParameterizedTest
    @ValueSource(strings = ["LOGIN", "DISABLE"])
    fun `재로그인과 유지 재허용은 실패 재확인 대기를 앞당기지 않는다`(boundary: String) {
        maintenance.observe(accountId, menu(), clock.now().minusSeconds(5_400), clock.now().minusSeconds(5_400))
        val original = maintenance.get(accountId).nextAuthenticationAt
        homeFailures = 1
        val scheduler = CaptchaPassMaintenanceScheduler(maintenance, renewal, clock, SyncTaskExecutor())
        scheduler.runDue()
        val retry = assertNotNull(maintenance.get(accountId).nextRefreshAt)
        clock.current = clock.now().plusSeconds(10)
        if (boundary == "LOGIN") {
            assertTrue(authentication.suspendIfNoActiveSessions(accountId))
            authentication.activate(accountId, newLoginFamily = true)
        } else {
            maintenance.setEnabled(accountId, false)
            maintenance.setEnabled(accountId, true)
        }
        assertEquals(retry, maintenance.get(accountId).nextRefreshAt)
        val before = requests.size
        scheduler.recoverOnStartup()
        assertEquals(before, requests.size)
        assertEquals(original, maintenance.get(accountId).nextAuthenticationAt)
        clock.current = retry
        scheduler.runDue()
        assertEquals(1, requests.count { it.url.contains("menu=police") && it.method == HofHttpMethod.POST })
    }

    @Test
    fun `답안 응답 유실은 상태 확인부터 복구해 답안을 반복하지 않고 새 판단과 전투를 실행한다`() {
        maintenance.observe(accountId, menu(), clock.now().minusSeconds(5_400), clock.now().minusSeconds(5_400))
        wakeups.wake(accountId, "LOST_PASS_ANSWER_TEST")
        publisher.publishBatch()
        assertNotNull(TransactionTemplate(transactions).execute { convergence.activeBattleGate(accountId) })
        val original = maintenance.get(accountId).nextAuthenticationAt
        loseAnswerResponse = true
        val scheduler = CaptchaPassMaintenanceScheduler(maintenance, renewal, clock, SyncTaskExecutor())
        scheduler.runDue()
        assertEquals(original, maintenance.get(accountId).nextAuthenticationAt)
        assertEquals(1, requests.count { it.url.contains("menu=police") && it.method == HofHttpMethod.POST })
        clock.current = assertNotNull(maintenance.get(accountId).nextRefreshAt)
        val before = requests.size
        scheduler.runDue()
        assertFalse(requests[before].url.contains("menu=police"))
        assertEquals(1, requests.count { it.url.contains("menu=police") && it.method == HofHttpMethod.POST })
        assertEquals(clock.now().plusSeconds(5_400), maintenance.get(accountId).nextAuthenticationAt)
        assertNull(TransactionTemplate(transactions).execute { convergence.activeBattleGate(accountId) })
        publisher.publishBatch()
        Mockito.verify(decisions, Mockito.atLeast(2)).select(accountId)
        assertTrue(requests.any { it.method == HofHttpMethod.POST && !it.url.contains("menu=police") && !it.url.contains("?char=") })
    }

    @Test
    fun `OCR 소진은 한 수동 대기로 멈추고 직접 해결 뒤 실제 다음 판단을 실행한다`() {
        maintenance.observe(accountId, menu(), clock.now().minusSeconds(5_400), clock.now().minusSeconds(5_400))
        wakeups.wake(accountId, "MANUAL_PASS_RECOVERY_TEST")
        publisher.publishBatch()
        val original = maintenance.get(accountId).nextAuthenticationAt
        Mockito.doReturn(null).`when`(recognizer).recognize(Mockito.any(CaptchaImageResponse::class.java) ?: CaptchaImageResponse("image/png", byteArrayOf(1)))
        val scheduler = CaptchaPassMaintenanceScheduler(maintenance, renewal, clock, SyncTaskExecutor())
        scheduler.runDue()
        val parked = maintenance.get(accountId)
        assertEquals("MANUAL_INPUT_REQUIRED", parked.lifecycleState.name)
        assertNotNull(parked.manualChallengeId)
        assertNull(parked.nextRefreshAt)
        assertEquals(original, parked.nextAuthenticationAt)
        Mockito.verify(recognizer, Mockito.times(3)).recognize(Mockito.any(CaptchaImageResponse::class.java) ?: CaptchaImageResponse("image/png", byteArrayOf(1)))
        val before = requests.size
        clock.current = clock.now().plusSeconds(900)
        scheduler.runDue()
        assertEquals(before, requests.size)
        assertTrue(requests.none { it.url.contains("menu=police") && it.method == HofHttpMethod.POST })
        val prepared = controller.prepareCurrent(accountId)
        assertEquals(parked.manualChallengeId, prepared.id)
        controller.submitAnswer(accountId, prepared.id, SubmitCaptchaAnswerRequest("1234", prepared.preparationVersion))
        assertNull(TransactionTemplate(transactions).execute { convergence.activeBattleGate(accountId) })
        publisher.publishBatch()
        Mockito.verify(decisions, Mockito.atLeast(2)).select(accountId)
        assertEquals(clock.now().plusSeconds(5_400), maintenance.get(accountId).nextAuthenticationAt)
        assertTrue(requests.any { it.method == HofHttpMethod.POST && !it.url.contains("menu=police") && !it.url.contains("?char=") })
    }

    @Test
    fun `이전 만료 예약만 있는 계정은 첫 새 관측으로 예약하고 자동 인증을 미룬다`() {
        maintenance.setEnabled(accountId, true)
        jdbc.update("update captcha_pass_maintenance set pass_state = 'VALID', valid_until = ?, observed_at = ?, authentication_basis_at = null, next_authentication_at = null where account_id = ?",
            java.sql.Timestamp.from(clock.now().minusSeconds(60)), java.sql.Timestamp.from(clock.now().minusSeconds(1_860)), accountId)

        CaptchaPassMaintenanceScheduler(maintenance, renewal, clock, SyncTaskExecutor()).runDue()

        val state = maintenance.get(accountId)
        assertEquals(clock.now().plusSeconds(5_400), state.nextAuthenticationAt)
        assertEquals(state.nextAuthenticationAt, state.nextRefreshAt)
        assertEquals("REQUIRED", state.passState)
        assertTrue(requests.none { it.url.contains("menu=police") })
        Mockito.verifyNoInteractions(recognizer, images)
        assertNull(TransactionTemplate(transactions).execute { convergence.activeBattleGate(accountId) })
    }

    @ParameterizedTest
    @EnumSource(value = TypedAutomationLifecycle::class, names = ["PAUSED", "STOPPED"])
    fun `콘텐츠 사용자 정지 중에도 인증만 갱신하며 콘텐츠를 시작하지 않는다`(lifecycle: TypedAutomationLifecycle) {
        jdbc.update("update typed_automation_runtime_states set lifecycle_status = ?, stop_reason = ? where account_id = ?",
            lifecycle.name, if (lifecycle == TypedAutomationLifecycle.STOPPED) "MANUAL_STOP" else null, accountId)
        maintenance.observe(accountId, menu(), clock.now().minusSeconds(5_400), clock.now().minusSeconds(5_400))

        CaptchaPassMaintenanceScheduler(maintenance, renewal, clock, SyncTaskExecutor()).runDue()
        publisher.publishBatch()

        assertEquals(1, requests.count { it.url.contains("menu=police") && it.method == HofHttpMethod.POST })
        assertEquals(lifecycle.name, jdbc.queryForObject("select lifecycle_status from typed_automation_runtime_states where account_id = ?", String::class.java, accountId))
        assertTrue(requests.none { it.method == HofHttpMethod.POST && !it.url.contains("menu=police") })
        Mockito.verify(decisions, Mockito.never()).select(accountId)
    }

    @Test
    fun `외부 인증 뒤 과거 답안의 미완료 관문 해소는 새 인증 예약을 덮어쓰지 않는다`() {
        maintenance.observe(accountId, menu(), clock.now(), clock.now())
        TransactionTemplate(transactions).executeWithoutResult {
            val account = entityManager.find(HofAccountEntity::class.java, accountId)
            val old = CaptchaChallengeEntity(account = account, status = "ANSWERED",
                prompt = CaptchaChallengeParser.VIGILANTE_PASS_PROMPT,
                challengeKind = CaptchaChallengeEntity.KIND_VIGILANTE_PASS,
                imageUrl = null, sourceUrl = "https://hof.zerosic.com/index.php", answer = "old-answer",
                createdAt = clock.now().minusSeconds(3_700), answeredAt = clock.now().minusSeconds(3_600))
            entityManager.persist(old)
            entityManager.flush()
            convergence.openBattleGate(accountId, old.id, "CAPTCHA_REQUIRED", clock.now())
        }
        clock.current = clock.now().plusSeconds(600)
        passValidUntil = clock.now().plusSeconds(1_800)

        statusRefresher.refresh(accountId)

        val state = maintenance.get(accountId)
        assertEquals(clock.now().plusSeconds(5_400), state.nextAuthenticationAt)
        assertEquals("VALID", state.passState)
        assertNull(TransactionTemplate(transactions).execute { convergence.activeBattleGate(accountId) })
        assertTrue(requests.none { it.url.contains("menu=police") })
    }

    @Test
    fun `외부 새 인증은 관측 시각부터 한 번 예약하고 관문을 풀어 실제 다음 판단을 실행한다`() {
        maintenance.observe(accountId, menu(), clock.now(), clock.now())
        val original = assertNotNull(maintenance.get(accountId).nextAuthenticationAt)
        wakeups.wake(accountId, "EXTERNAL_PASS_TEST")
        publisher.publishBatch()
        assertNotNull(TransactionTemplate(transactions).execute { convergence.activeBattleGate(accountId) })

        clock.current = clock.now().plusSeconds(600)
        passValidUntil = clock.now().plusSeconds(1_800)
        statusRefresher.refresh(accountId)

        val scheduled = assertNotNull(maintenance.get(accountId).nextAuthenticationAt)
        assertEquals(clock.now().plusSeconds(5_400), scheduled)
        assertTrue(scheduled > original)
        assertNull(TransactionTemplate(transactions).execute { convergence.activeBattleGate(accountId) })
        publisher.publishBatch()
        Mockito.verify(decisions, Mockito.atLeast(2)).select(accountId)
        assertTrue(requests.any { it.method == HofHttpMethod.POST && !it.url.contains("menu=police") && !it.url.contains("?char=") })

        clock.current = clock.now().plusSeconds(10)
        statusRefresher.refresh(accountId)
        assertEquals(scheduled, maintenance.get(accountId).nextAuthenticationAt)
        assertTrue(requests.none { it.url.contains("menu=police") })
    }

    @Test
    fun `예약 자동 인식 중 직접 답안이 성공하면 자동 답안을 중복 제출하지 않는다`() {
        maintenance.observe(accountId, menu(), clock.now().minusSeconds(5_400), clock.now().minusSeconds(5_400))
        val prepared = controller.prepareCurrent(accountId)
        val recognizing = CountDownLatch(1)
        val releaseRecognition = CountDownLatch(1)
        Mockito.doAnswer {
            recognizing.countDown()
            assertTrue(releaseRecognition.await(10, TimeUnit.SECONDS))
            CaptchaRecognition("1234", "test")
        }.`when`(recognizer).recognize(Mockito.any(CaptchaImageResponse::class.java) ?: CaptchaImageResponse("image/png", byteArrayOf(1)))
        val worker = Executors.newSingleThreadExecutor()
        try {
            val automatic = worker.submit { renewal.runDue(accountId) }
            assertTrue(recognizing.await(10, TimeUnit.SECONDS))

            val answered = controller.submitAnswer(accountId, prepared.id, SubmitCaptchaAnswerRequest("1234", prepared.preparationVersion))
            assertEquals("ANSWERED", answered.status)
            releaseRecognition.countDown()
            automatic.get(10, TimeUnit.SECONDS)

            assertEquals(1, requests.count { it.url.contains("menu=police") && it.method == HofHttpMethod.POST })
            val state = maintenance.get(accountId)
            assertEquals(clock.now().plusSeconds(5_400), state.nextAuthenticationAt)
            assertEquals(state.nextAuthenticationAt, state.nextRefreshAt)
            assertFalse(maintenance.findDueAccountIds(clock.now()).contains(accountId))
            val before = requests.size
            CaptchaPassMaintenanceScheduler(maintenance, renewal, clock, SyncTaskExecutor()).runDue()
            assertEquals(before, requests.size)
        } finally {
            releaseRecognition.countDown()
            worker.shutdownNow()
            worker.awaitTermination(10, TimeUnit.SECONDS)
        }
    }

    @Test
    fun `이미 대기열에 들어온 자동 감지 사건도 현재 통행증의 예약을 우회하지 않는다`() {
        maintenance.observe(accountId, menu(), clock.now(), clock.now())
        val account = TransactionTemplate(transactions).execute { entityManager.find(HofAccountEntity::class.java, accountId) }!!
        val challenge = assertNotNull(captcha.detectAndRecord(account, menu(), "https://hof.zerosic.com/index.php"))

        automaticListener.onDetected(AutomationCaptchaDetectedEvent(account, challenge.id))
        tasks.forEach { it.get(10, TimeUnit.SECONDS) }

        assertTrue(requests.isEmpty(), "현재 자경단 통행증인 자동 사건은 준비·인식·제출을 시작하지 않는다.")
        Mockito.verifyNoInteractions(recognizer, images)
    }

    @Test
    fun `인증 필요를 완전히 관측했다면 기존 challenge 없이도 직접 인증을 준비할 수 있다`() {
        maintenance.observe(accountId, menu(), clock.now(), clock.now())
        val original = assertNotNull(maintenance.get(accountId).nextAuthenticationAt)
        assertNull(captcha.findCurrent(accountId))
        assertTrue(requests.isEmpty())

        clock.current = clock.now().plusSeconds(300)
        val prepared = controller.prepareCurrent(accountId)
        val answered = controller.submitAnswer(accountId, prepared.id, SubmitCaptchaAnswerRequest("1234", prepared.preparationVersion))

        assertEquals("ANSWERED", answered.status)
        assertEquals(1, requests.count { it.url.contains("menu=police") && it.method == HofHttpMethod.POST })
        assertTrue(assertNotNull(maintenance.get(accountId).nextAuthenticationAt) > original)
    }

    @Test
    fun `예약 전 직접 인증은 즉시 허용하고 성공한 시각부터 기존 예약을 교체한다`() {
        maintenance.observe(accountId, menu(), clock.now(), clock.now())
        val original = assertNotNull(maintenance.get(accountId).nextAuthenticationAt)
        val account = TransactionTemplate(transactions).execute { entityManager.find(HofAccountEntity::class.java, accountId) }!!
        val detected = assertNotNull(captcha.detectAndRecord(account, menu(), "https://hof.zerosic.com/index.php"))
        assertEquals(detected.id, captcha.findCurrent(accountId)?.id)
        assertTrue(requests.isEmpty())

        clock.current = clock.now().plusSeconds(300)
        val prepared = controller.prepareCurrent(accountId)
        val answered = controller.submitAnswer(accountId, prepared.id, SubmitCaptchaAnswerRequest("1234", prepared.preparationVersion))

        assertEquals("ANSWERED", answered.status)
        assertEquals(1, requests.count { it.url.contains("menu=police") && it.method == HofHttpMethod.POST })
        assertEquals(clock.now().plusSeconds(5_400), maintenance.get(accountId).nextAuthenticationAt)
        assertTrue(assertNotNull(maintenance.get(accountId).nextAuthenticationAt) > original)
        assertNull(maintenance.get(accountId).manualChallengeId)

        clock.current = original
        CaptchaPassMaintenanceScheduler(maintenance, renewal, clock, SyncTaskExecutor()).runDue()
        assertEquals(1, requests.count { it.url.contains("menu=police") && it.method == HofHttpMethod.POST })
    }

    @Test
    fun `전투 차단은 즉시 인증하지 않고 예약 소비와 인증 뒤 실제 새 판단 및 전투로 이어진다`() {
        maintenance.observe(accountId, "<div id='menu'>0:01:00</div>", clock.now(), clock.now())
        val scheduled = assertNotNull(maintenance.get(accountId).nextAuthenticationAt)
        clock.current = clock.now().plusSeconds(70)
        wakeups.wake(accountId, "RANDOM_PASS_TEST")
        publisher.publishBatch()
        tasks.forEach { it.get(10, TimeUnit.SECONDS) }

        assertTrue(requests.none { it.url.contains("menu=police") }, "예약 전 전투 감지는 인증 준비도 시작하지 않는다.")
        assertNotNull(TransactionTemplate(transactions).execute { convergence.activeBattleGate(accountId) })
        val scheduler = CaptchaPassMaintenanceScheduler(maintenance, renewal, clock, SyncTaskExecutor())
        clock.current = scheduled.minusSeconds(1)
        scheduler.runDue()
        assertTrue(requests.none { it.url.contains("menu=police") })

        clock.current = scheduled
        scheduler.runDue()

        assertEquals(1, requests.count { it.url.contains("menu=police") && it.method == HofHttpMethod.POST })
        assertNull(TransactionTemplate(transactions).execute { convergence.activeBattleGate(accountId) })
        assertTrue(assertNotNull(maintenance.get(accountId).nextAuthenticationAt) >= scheduled.plusSeconds(1_800))
        assertTrue(assertNotNull(maintenance.get(accountId).nextRefreshAt) >= assertNotNull(maintenance.get(accountId).nextAuthenticationAt))
        publisher.publishBatch()
        Mockito.verify(decisions, Mockito.atLeast(2)).select(accountId)
        assertTrue(requests.any { it.method == HofHttpMethod.POST && !it.url.contains("menu=police") && !it.url.contains("?char=") })
        assertTrue(transport.delivered.isNotEmpty())
    }

    private fun menu(): String {
        if (!passValid) return "<div id='menu'><font color='red'>자경단</font></div>"
        val seconds = Duration.between(clock.now(), passValidUntil).seconds
        return "<div id='menu'>${seconds / 3_600}:${(seconds % 3_600 / 60).toString().padStart(2, '0')}:${(seconds % 60).toString().padStart(2, '0')}</div>"
    }
}
