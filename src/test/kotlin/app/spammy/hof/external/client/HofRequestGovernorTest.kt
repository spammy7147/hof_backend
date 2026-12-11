package app.spammy.hof.external.client

import app.spammy.hof.common.time.TimeProvider
import app.spammy.hof.external.config.HofRequestProperties
import app.spammy.hof.external.model.HofHttpResponse
import app.spammy.hof.external.model.HofRequestOrigin
import java.time.Duration
import java.time.Instant
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import org.junit.jupiter.api.Test

class HofRequestGovernorTest {
    @Test
    fun `503 연속 실패 시 쿨다운을 단계적으로 올리고 성공 응답에서 안전하게 초기화한다`() {
        val now = AtomicReference(Instant.parse("2026-12-11T00:00:00Z"))
        val clock = TimeProvider { now.get() }
        val properties = HofRequestProperties(
            interactiveMinimumInterval = Duration.ofMillis(10),
            automationMinimumInterval = Duration.ofMillis(10),
            shortCooldown = Duration.ofSeconds(10),
            longCooldown = Duration.ofSeconds(60),
            longCooldownThreshold = 2,
        )
        val governor = HofRequestGovernor(properties, clock) { duration ->
            now.updateAndGet { it.plus(duration) }
        }

        val first = assertFailsWith<HofAutomationDeferredException> {
            governor.execute(1L, HofRequestOrigin.AUTOMATION) {
                HofHttpResponse(503, "https://hof.zerosic.com", "", emptyMap())
            }
        }
        assertEquals(1, first.consecutiveFailures)
        assertEquals(now.get().plusSeconds(10), first.retryAt)

        now.updateAndGet { it.plusSeconds(10) }
        val second = assertFailsWith<HofAutomationDeferredException> {
            governor.execute(1L, HofRequestOrigin.AUTOMATION) {
                HofHttpResponse(503, "https://hof.zerosic.com", "", emptyMap())
            }
        }
        assertEquals(2, second.consecutiveFailures)
        assertEquals(now.get().plusSeconds(60), second.retryAt)

        now.updateAndGet { it.plusSeconds(60) }
        val ok = governor.execute(1L, HofRequestOrigin.AUTOMATION) {
            HofHttpResponse(200, "https://hof.zerosic.com", "ok", emptyMap())
        }
        assertEquals(200, ok.statusCode)

        now.updateAndGet { it.plusSeconds(1) }
        val afterReset = assertFailsWith<HofAutomationDeferredException> {
            governor.execute(1L, HofRequestOrigin.AUTOMATION) {
                HofHttpResponse(503, "https://hof.zerosic.com", "", emptyMap())
            }
        }
        assertEquals(1, afterReset.consecutiveFailures)
        assertEquals(now.get().plusSeconds(10), afterReset.retryAt)
    }

    @Test
    fun `동시 요청과 예외 종료가 섞여도 요청 슬롯과 공유 상태가 일관되게 해제된다`() {
        val now = AtomicReference(Instant.parse("2026-12-11T00:00:00Z"))
        val clock = TimeProvider { now.get() }
        val properties = HofRequestProperties(
            interactiveMinimumInterval = Duration.ZERO,
            automationMinimumInterval = Duration.ZERO,
        )
        val governor = HofRequestGovernor(properties, clock) { }
        val completed = AtomicInteger()
        val workers = Executors.newFixedThreadPool(4)
        try {
            val futures = (1..20).map { idx ->
                workers.submit {
                    if (idx % 4 == 0) {
                        runCatching {
                            governor.execute(42L, HofRequestOrigin.INTERACTIVE) {
                                error("simulated failure")
                            }
                        }
                    } else {
                        val response = governor.execute(42L, HofRequestOrigin.INTERACTIVE) {
                            HofHttpResponse(200, "https://hof.zerosic.com", "ok", emptyMap())
                        }
                        assertEquals(200, response.statusCode)
                    }
                    completed.incrementAndGet()
                }
            }
            futures.forEach { it.get(5, TimeUnit.SECONDS) }
            assertEquals(20, completed.get())
        } finally {
            workers.shutdown()
            check(workers.awaitTermination(5, TimeUnit.SECONDS))
        }
    }
}
