package app.spammy.hof.captcha.service

import app.spammy.hof.account.entity.HofAccountEntity
import app.spammy.hof.account.repository.AccountQueryRepository
import app.spammy.hof.account.repository.HofAccountRepository
import app.spammy.hof.captcha.repository.CaptchaPassMaintenanceQueryRepository
import app.spammy.hof.captcha.repository.CaptchaChallengeRepository
import app.spammy.hof.captcha.entity.CaptchaChallengeEntity
import app.spammy.hof.captcha.dto.CaptchaPassMaintenanceLastResult
import app.spammy.hof.common.persistence.QueryDslConfig
import app.spammy.hof.common.time.TimeProvider
import java.time.Instant
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.data.jpa.test.autoconfigure.DataJpaTest
import org.springframework.context.annotation.Import
import org.springframework.boot.test.context.TestConfiguration
import org.springframework.context.annotation.Bean
import org.springframework.test.context.ActiveProfiles
import org.springframework.transaction.annotation.Propagation
import org.springframework.transaction.annotation.Transactional
import org.junit.jupiter.api.BeforeEach

@DataJpaTest
@ActiveProfiles("test")
@Transactional(propagation = Propagation.NOT_SUPPORTED)
@Import(
    QueryDslConfig::class,
    AccountQueryRepository::class,
    CaptchaPassMaintenanceQueryRepository::class,
    CaptchaChallengeParser::class,
    CaptchaPassMaintenanceService::class,
    CaptchaPassMaintenanceServiceTest.Config::class,
)
class CaptchaPassMaintenanceServiceTest {
    @Autowired private lateinit var accounts: HofAccountRepository
    @Autowired private lateinit var accountQueries: AccountQueryRepository
    @Autowired private lateinit var service: CaptchaPassMaintenanceService
    @Autowired private lateinit var challenges: CaptchaChallengeRepository
    @Autowired private lateinit var clock: TestClock

    @BeforeEach
    fun resetClock() {
        clock.current = RESPONSE_OBSERVED_AT
    }

    @Test
    fun `응답 지연과 1초 반올림은 같은 통행증이며 확실한 만료 연장만 새 예약을 만든다`() {
        val account = account("pass-external-countdown")
        val start = clock.now()
        service.observe(account.id, "<div id='menu'>0:30:00</div>", start, start.plusSeconds(10))
        val original = service.get(account.id).nextAuthenticationAt
        clock.current = start.plusSeconds(100)
        service.observe(account.id, "<div id='menu'>0:28:21</div>", clock.now(), clock.now().plusSeconds(20))
        assertEquals(original, service.get(account.id).nextAuthenticationAt)
        assertFalse(service.observe(account.id, "<div>0:30:00</div>", clock.now(), clock.now()))
        assertEquals(original, service.get(account.id).nextAuthenticationAt)

        clock.current = start.plusSeconds(200)
        service.observe(account.id, "<div id='menu'>0:30:00</div>", clock.now(), clock.now())
        val renewed = kotlin.test.assertNotNull(service.get(account.id).nextAuthenticationAt)
        assertTrue(renewed >= clock.now().plusSeconds(1_800))
        assertTrue(renewed <= clock.now().plusSeconds(7_200))
        clock.current = clock.now().plusSeconds(10)
        service.observe(account.id, "<div id='menu'>0:29:50</div>", clock.now(), clock.now())
        assertEquals(renewed, service.get(account.id).nextAuthenticationAt)
    }

    @Test
    fun `active countdown from a complete menu becomes the authoritative account pass state`() {
        val account = account("pass-active")

        assertTrue(
            service.observe(
                account.id,
                "<div id='menu'>Top | 0:26:09 | 전투</div>",
                REQUEST_STARTED_AT,
                RESPONSE_OBSERVED_AT,
            ),
        )

        val actual = service.get(account.id)
        assertEquals("VALID", actual.passState)
        assertEquals(1_569, actual.remainingSeconds)
        assertEquals(RESPONSE_OBSERVED_AT.plusSeconds(1_569), actual.validUntil)
        assertEquals(REQUEST_STARTED_AT, actual.observedAt)
    }

    @Test
    fun `첫 완전 관측은 랜덤 인증을 예약하고 필요 표식도 기존 예약을 앞당기지 않는다`() {
        val account = account("pass-random-schedule")
        val firstObservedAt = clock.now()
        service.observe(
            account.id,
            "<div id='menu'>0:01:00</div>",
            firstObservedAt,
            firstObservedAt,
        )
        val scheduledAt = kotlin.test.assertNotNull(service.get(account.id).nextRefreshAt)
        assertTrue(scheduledAt >= firstObservedAt.plusSeconds(1_800))
        assertTrue(scheduledAt <= firstObservedAt.plusSeconds(7_200))

        clock.current = firstObservedAt.plusSeconds(70)
        service.observe(
            account.id,
            "<div id='menu'><font color='red'>자경단</font></div>",
            clock.now(),
            clock.now(),
        )

        assertEquals(scheduledAt, service.get(account.id).nextRefreshAt)
        assertFalse(service.findDueAccountIds(clock.now()).contains(account.id))
    }

    @Test
    fun `인증 성공은 성공 시각부터 다음 예약을 만들고 같은 완료 사건은 재추첨하지 않는다`() {
        val account = account("pass-answer-once")
        val answeredAt = clock.now()

        service.recordAuthenticationSuccess(account.id, 91L, answeredAt)

        val next = kotlin.test.assertNotNull(service.get(account.id).nextAuthenticationAt)
        assertTrue(next >= answeredAt.plusSeconds(1_800))
        assertTrue(next <= answeredAt.plusSeconds(7_200))
        clock.current = answeredAt.plusSeconds(120)
        service.recordAuthenticationSuccess(account.id, 91L, clock.now())
        assertEquals(next, service.get(account.id).nextAuthenticationAt)
    }

    @Test
    fun `red pass marker records that a pass is required`() {
        val account = account("pass-required")

        assertTrue(
            service.observe(
                account.id,
                "<div id='menu'><font color='red'>통행증</font></div>",
                REQUEST_STARTED_AT,
                RESPONSE_OBSERVED_AT,
            ),
        )

        val actual = service.get(account.id)
        assertEquals("REQUIRED", actual.passState)
        assertNull(actual.remainingSeconds)
        assertNull(actual.validUntil)
    }

    @Test
    fun `partial response and an older complete response preserve the latest state`() {
        val account = account("pass-order")
        service.observe(
            account.id,
            "<div id='menu'>Top | 0:20:00 | 전투</div>",
            REQUEST_STARTED_AT.plusSeconds(2),
            RESPONSE_OBSERVED_AT.plusSeconds(2),
        )

        assertFalse(
            service.observe(
                account.id,
                "<html>captcha response without menu</html>",
                REQUEST_STARTED_AT.plusSeconds(3),
                RESPONSE_OBSERVED_AT.plusSeconds(3),
            ),
        )
        assertFalse(
            service.observe(
                account.id,
                "<div id='menu'>Top | 0:29:00 | 전투</div>",
                REQUEST_STARTED_AT,
                RESPONSE_OBSERVED_AT.plusSeconds(4),
            ),
        )

        val actual = service.get(account.id)
        assertEquals(1_202, actual.remainingSeconds)
        assertEquals(REQUEST_STARTED_AT.plusSeconds(2), actual.observedAt)
    }

    @Test
    fun `an account without an observation is returned as unknown and enabled`() {
        val account = account("pass-unknown")

        val actual = service.get(account.id)

        assertTrue(actual.enabled)
        assertEquals("UNKNOWN", actual.passState)
        assertNull(actual.remainingSeconds)
        assertNull(actual.observedAt)
    }

    @Test
    fun `account setting stops future refreshes and enabling it schedules an immediate check`() {
        val account = account("pass-setting")

        val disabled = service.setEnabled(account.id, false)
        assertFalse(disabled.enabled)
        assertNull(disabled.nextRefreshAt)

        val enabled = service.setEnabled(account.id, true)
        assertTrue(enabled.enabled)
        assertEquals(RESPONSE_OBSERVED_AT, enabled.nextRefreshAt)
    }

    @Test
    fun `a due refresh is leased once and network retries follow one five fifteen minute backoff`() {
        val account = account("pass-lease")
        service.setEnabled(account.id, true)

        val first = service.claimDue(account.id)
        kotlin.test.assertNotNull(first)
        assertNull(service.claimDue(account.id))

        service.scheduleRetry(account.id, first.token, "network")
        assertEquals(RESPONSE_OBSERVED_AT.plusSeconds(60), service.get(account.id).nextRefreshAt)

        clock.current = RESPONSE_OBSERVED_AT.plusSeconds(60)
        val second = kotlin.test.assertNotNull(service.claimDue(account.id))
        service.scheduleRetry(account.id, second.token, "network")
        assertEquals(RESPONSE_OBSERVED_AT.plusSeconds(60 + 300), service.get(account.id).nextRefreshAt)

        clock.current = RESPONSE_OBSERVED_AT.plusSeconds(60 + 300)
        val third = kotlin.test.assertNotNull(service.claimDue(account.id))
        service.scheduleRetry(account.id, third.token, "network")
        assertEquals(RESPONSE_OBSERVED_AT.plusSeconds(60 + 300 + 900), service.get(account.id).nextRefreshAt)
    }

    @Test
    fun `an unrelated required observation does not collapse an active connection backoff`() {
        val account = account("pass-backoff-observation")
        service.setEnabled(account.id, true)
        val claim = kotlin.test.assertNotNull(service.claimDue(account.id))
        service.scheduleRetry(account.id, claim.token, "network")
        val retryAt = service.get(account.id).nextRefreshAt

        service.observe(
            account.id,
            "<div id='menu'><font color='red'>통행증</font></div>",
            REQUEST_STARTED_AT.plusSeconds(10),
            RESPONSE_OBSERVED_AT.plusSeconds(10),
        )

        assertEquals(retryAt, service.get(account.id).nextRefreshAt)
    }

    @Test
    fun `answer confirmation failure closes an active lease and schedules one minute retry`() {
        val account = account("pass-confirmation-retry")
        service.setEnabled(account.id, true)
        val claim = kotlin.test.assertNotNull(service.claimDue(account.id))
        assertTrue(service.beginSubmission(account.id, claim.token))

        service.scheduleConfirmationRetry(account.id, "pass-not-confirmed")

        val actual = service.get(account.id)
        assertEquals(RESPONSE_OBSERVED_AT.plusSeconds(60), actual.nextRefreshAt)
        assertEquals(
            app.spammy.hof.captcha.dto.CaptchaPassMaintenanceLifecycleState.CONNECTION_RETRY_WAIT,
            actual.lifecycleState,
        )
        assertFalse(service.beginReconciliation(account.id, claim.token))
    }

    @Test
    fun `terminal handoff with no next time is not mistaken for an uninitialized bootstrap row`() {
        val account = account("pass-terminal")
        service.setEnabled(account.id, true)
        val claim = kotlin.test.assertNotNull(service.claimDue(account.id))

        service.finishOcrConfigurationRequired(account.id, claim.token)

        assertFalse(service.findDueAccountIds(RESPONSE_OBSERVED_AT.plusSeconds(600)).contains(account.id))
    }

    @Test
    fun `pass required observations do not restart a parked manual handoff`() {
        val account = account("pass-manual-terminal")
        service.setEnabled(account.id, true)
        val claim = kotlin.test.assertNotNull(service.claimDue(account.id))
        val challenge = challenges.save(
            CaptchaChallengeEntity(
                account = account,
                status = "READY",
                prompt = CaptchaChallengeParser.VIGILANTE_PASS_PROMPT,
                challengeKind = CaptchaChallengeEntity.KIND_VIGILANTE_PASS,
                imageUrl = null,
                sourceUrl = "https://hof.example/index.php",
                answer = null,
                createdAt = RESPONSE_OBSERVED_AT,
                answeredAt = null,
            ),
        )
        service.finishManualRequired(account.id, claim.token, challenge.id)

        service.observe(
            account.id,
            "<div id='menu'><font color='red'>통행증</font></div>",
            REQUEST_STARTED_AT.plusSeconds(10),
            RESPONSE_OBSERVED_AT.plusSeconds(10),
        )

        val actual = service.get(account.id)
        assertEquals(app.spammy.hof.captcha.dto.CaptchaPassMaintenanceLastResult.MANUAL_REQUIRED, actual.lastResult)
        assertEquals(challenge.id, actual.manualChallengeId)
        assertNull(actual.nextRefreshAt)
    }

    @Test
    fun `authentication suspension discards a prepared run before remote submission`() {
        val account = account("pass-auth-prepared")
        service.setEnabled(account.id, true)
        val claim = kotlin.test.assertNotNull(service.claimDue(account.id))

        service.suspendForAuthentication(account.id)

        assertFalse(service.beginSubmission(account.id, claim.token))
        assertTrue(service.get(account.id).authSuspended)
        assertNull(service.get(account.id).nextRefreshAt)
    }

    @Test
    fun `OCR has its own lifecycle phase and remains pre-submit for authentication cancellation`() {
        val account = account("pass-auth-recognizing")
        service.setEnabled(account.id, true)
        val claim = kotlin.test.assertNotNull(service.claimDue(account.id))

        assertTrue(service.beginRecognition(account.id, claim.token))
        assertEquals(
            app.spammy.hof.captcha.dto.CaptchaPassMaintenanceLifecycleState.AUTO_RECOGNIZING,
            service.get(account.id).lifecycleState,
        )

        service.suspendForAuthentication(account.id)

        assertFalse(service.authorizeSubmission(account.id, claim.token))
        assertNull(service.get(account.id).nextRefreshAt)
    }

    @Test
    fun `authentication suspension lets an already submitting run reconcile its remote result`() {
        val account = account("pass-auth-submitting")
        service.setEnabled(account.id, true)
        val claim = kotlin.test.assertNotNull(service.claimDue(account.id))
        assertTrue(service.beginSubmission(account.id, claim.token))

        service.suspendForAuthentication(account.id)

        assertTrue(service.beginReconciliation(account.id, claim.token))
        service.finishSuspended(account.id, claim.token)
        assertTrue(service.get(account.id).authSuspended)
    }

    @Test
    fun `a second answer is not authorized after authentication suspension`() {
        val account = account("pass-auth-between-submissions")
        service.setEnabled(account.id, true)
        val claim = kotlin.test.assertNotNull(service.claimDue(account.id))
        assertTrue(service.authorizeSubmission(account.id, claim.token))

        service.suspendForAuthentication(account.id)

        assertFalse(service.authorizeSubmission(account.id, claim.token))
        service.finishCancelled(account.id, claim.token)
        assertTrue(service.get(account.id).authSuspended)
        assertNull(service.get(account.id).nextRefreshAt)
    }

    private fun account(loginId: String): HofAccountEntity = accounts.save(
        HofAccountEntity(loginId = loginId, encryptedPassword = "encrypted", createdAt = REQUEST_STARTED_AT),
    )

    private companion object {
        val REQUEST_STARTED_AT: Instant = Instant.parse("2026-08-26T10:00:00Z")
        val RESPONSE_OBSERVED_AT: Instant = REQUEST_STARTED_AT.plusSeconds(1)
    }

    @TestConfiguration
    class Config {
        @Bean
        fun timeProvider(): TestClock = TestClock()
    }

    class TestClock(var current: Instant = RESPONSE_OBSERVED_AT) : TimeProvider {
        override fun now(): Instant = current
    }
}
