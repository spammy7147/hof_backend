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
import java.util.UUID
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.TimeUnit
import kotlin.test.*
import kotlin.random.Random
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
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
    private var passValid = false
    private val requests = CopyOnWriteArrayList<HofRequest>()
    private val tasks = CopyOnWriteArrayList<CompletableFuture<Void>>()
    private val characters = listOf("900001", "900002")

    @BeforeEach
    fun prepare() {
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
            val body = when {
                request.url.contains("menu=police") && request.method == HofHttpMethod.POST -> {
                    passValid = true
                    "통행증이 발급되었습니다."
                }
                request.url.contains("menu=police") -> """<form action='index.php?menu=police' method='post'>
                    <img src='captcha.png'><input name='captcha'><input type='submit' value='인증'></form>"""
                request.url.contains("?char=") -> if (passValid) {
                    app.spammy.hof.character.service.currentPatternForm() + app.spammy.hof.character.service.savedPatternLoadForm(1)
                } else "자경단에서 통행증을 발급받아주세요."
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

    private fun menu(): String = if (passValid) "<div id='menu'>0:30:00</div>"
        else "<div id='menu'><font color='red'>자경단</font></div>"
}
