package app.spammy.hof.scenario

import app.spammy.hof.account.entity.HofAccountEntity
import app.spammy.hof.account.entity.HofCookieEntity
import app.spammy.hof.auth.dto.AuthClientType
import app.spammy.hof.auth.service.RefreshTokenService
import app.spammy.hof.automation.entity.AdventureDailyRefreshEntity
import app.spammy.hof.automation.entity.AutomationEntryEntity
import app.spammy.hof.automation.entity.AutomationType
import app.spammy.hof.automation.entity.TypedAutomationLifecycle
import app.spammy.hof.automation.entity.TypedAutomationRuntimeStateEntity
import app.spammy.hof.automation.history.AutomationDecisionJournal
import app.spammy.hof.automation.history.AutomationHistoryEventKind
import app.spammy.hof.automation.history.AutomationHistoryQuery
import app.spammy.hof.automation.outbox.AutomationOutboxPublisher
import app.spammy.hof.automation.outbox.AutomationOutboxQueryRepository
import app.spammy.hof.automation.outbox.AutomationOutboxService
import app.spammy.hof.automation.port.AutomationWakeupPort
import app.spammy.hof.automation.recovery.AutomationRecoveryDueAccountQuery
import app.spammy.hof.automation.recovery.AutomationRecoveryScheduler
import app.spammy.hof.external.client.HofGateway
import app.spammy.hof.external.model.HofHttpMethod
import app.spammy.hof.external.model.HofHttpResponse
import app.spammy.hof.external.model.HofRequest
import app.spammy.hof.status.entity.HofStatusSnapshotEntity
import jakarta.persistence.EntityManager
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.transaction.PlatformTransactionManager
import org.springframework.transaction.support.TransactionTemplate

class AutomationRecoveryScenarioTest : ScenarioTestSupport() {
    @Autowired private lateinit var entities: EntityManager
    @Autowired private lateinit var transactions: PlatformTransactionManager
    @Autowired private lateinit var refreshTokens: RefreshTokenService
    @Autowired private lateinit var dueAccounts: AutomationRecoveryDueAccountQuery
    @Autowired private lateinit var wakeups: AutomationWakeupPort
    @Autowired private lateinit var publisher: AutomationOutboxPublisher
    @Autowired private lateinit var outbox: AutomationOutboxQueryRepository
    @Autowired private lateinit var journal: AutomationDecisionJournal

    @Test
    fun `시작 복구가 중단된 계정을 깨워 낚시를 한 번 마치고 후속 판단을 실행한다`() {
        clock.fix(Instant.parse("2026-09-04T00:00:00Z"))
        val fishing = FishingGateway()
        hofGateway.routeTo(fishing)

        val accountId = prepareInterruptedAccount()
        AutomationRecoveryScheduler(dueAccounts, wakeups, clock).recoverOnStartup()
        publisher.publishBatch()

        val firstCycle = journal.page(accountId, AutomationHistoryQuery()).cycles.single()
        val successes = firstCycle.events.filter { it.kind == AutomationHistoryEventKind.ACTION_SUCCEEDED }
        assertEquals(listOf("FISHING_START_APPLIED", "FISHING_CATCH_APPLIED"), successes.map { it.reasonCode })
        assertEquals(listOf("FStart", "FCatch"), fishing.actions)

        val pending = outbox.findUnpublished(clock.now().plusSeconds(30), topics = setOf(AutomationOutboxService.WAKEUP_TOPIC))
        val nextWakeAt = pending.filter { it.account.id == accountId }.minOfOrNull { it.availableAt }
        clock.fix(maxOf(clock.now(), assertNotNull(nextWakeAt, "낚시 완료 후 다음 판단이 예약되어야 한다")))
        publisher.publishBatch()
        assertTrue(journal.page(accountId, AutomationHistoryQuery()).cycles.any { it.id > firstCycle.id })
        assertEquals(listOf("FStart", "FCatch"), fishing.actions)
    }

    private fun prepareInterruptedAccount(): Long = requireNotNull(TransactionTemplate(transactions).execute {
        val now = clock.now()
        val account = HofAccountEntity(loginId = "scenario-fishing", encryptedPassword = "fixture", createdAt = now)
        entities.persist(account)
        entities.flush()
        refreshTokens.issue(account, AuthClientType.NATIVE.name)
        entities.persist(HofCookieEntity(account = account, name = "PHPSESSID", value = "fixture", updatedAt = now))
        entities.persist(HofStatusSnapshotEntity(account = account, playerName = "테스트", funds = 1, timeCurrent = 100,
            timeMax = 100, work = "", auction = "", observedAt = now))
        entities.persist(AdventureDailyRefreshEntity(account = account,
            refreshDate = LocalDate.ofInstant(now, ZoneId.of("Asia/Seoul")), refreshedAt = now))
        entities.persist(AutomationEntryEntity(account = account, type = AutomationType.FISHING,
            singletonTypeMarker = AutomationType.FISHING, priority = 0, enabled = true, createdAt = now, updatedAt = now))
        entities.persist(TypedAutomationRuntimeStateEntity(accountId = account.id, account = account,
            lifecycleStatus = TypedAutomationLifecycle.RUNNING, leaseToken = "previous-worker",
            leaseUntil = now.minusSeconds(1), nextAttemptAt = now.minusSeconds(1), createdAt = now, updatedAt = now))
        account.id
    })

    private class FishingGateway : HofGateway {
        val actions = mutableListOf<String>()

        override fun execute(accountId: Long, request: HofRequest, cookies: Map<String, String>): HofHttpResponse {
            val body = when {
                request.method == HofHttpMethod.POST && request.url.endsWith("?menu=fishing") -> {
                    val action = request.formFields.keys.single { it == "FStart" || it == "FCatch" }
                    actions += action
                    fixture(if (action == "FStart") "waiting" else "caught")
                }
                request.method == HofHttpMethod.GET && request.url.endsWith("?menu=fishing") ->
                    if ("FCatch" in actions) fixture("reset").replace("18회", "0회") else fixture("reset")
                request.method == HofHttpMethod.GET && request.url.endsWith("?hunt") ->
                    """<div id="contents"><div id="mapgroup1"><a href="index.php?common=0001">일반 맵</a></div></div>
                       <div id="foot"><h5>Copy Right fixture</h5><h6>H.O.F Korean Ver fixture</h6><img src="image/zerohof.gif"></div>"""
                else -> error("예상하지 않은 낚시 시나리오 요청: ${request.method} ${request.url}")
            }
            val header = """<table id="menu2"><tr><td>《테스트》테스트</td><td>Funds : $ 1<br>Work : Nothing</td>
                <td>Time : 100/100<br>Auction : Nothing</td></tr></table>"""
            return HofHttpResponse(200, request.url, header + body, emptyMap())
        }

        private fun fixture(name: String) = requireNotNull(javaClass.getResource("/fixtures/town/fishing/$name.html")).readText()
    }
}
