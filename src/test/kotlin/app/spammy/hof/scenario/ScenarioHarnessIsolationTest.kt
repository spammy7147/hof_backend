package app.spammy.hof.scenario

import app.spammy.hof.auth.service.JwtTokenService
import app.spammy.hof.common.config.SchedulingConfig
import app.spammy.hof.external.model.HofHttpMethod
import app.spammy.hof.external.model.HofRequest
import app.spammy.hof.external.model.HofRequestOrigin
import java.time.Duration
import java.time.Instant
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.context.runner.ApplicationContextRunner
import org.springframework.context.ApplicationContext
import org.springframework.http.HttpHeaders
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.scheduling.annotation.ScheduledAnnotationBeanPostProcessor
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get
import org.springframework.test.web.servlet.result.MockMvcResultMatchers.status

class ScenarioHarnessIsolationTest(
    @Autowired private val applicationContext: ApplicationContext,
    @Autowired private val jdbc: JdbcTemplate,
    @Autowired private val tokens: JwtTokenService,
) : ScenarioTestSupport() {
    @Test
    fun `테스트 프로파일에서는 백그라운드 스케줄러 인프라가 비활성화되고 기본 설정에서는 활성화된다`() {
        assertTrue(applicationContext.getBeansOfType(SchedulingConfig::class.java).isEmpty())
        assertTrue(applicationContext.getBeansOfType(ScheduledAnnotationBeanPostProcessor::class.java).isEmpty())

        ApplicationContextRunner()
            .withUserConfiguration(SchedulingConfig::class.java)
            .run { context ->
                assertEquals(1, context.getBeansOfType(SchedulingConfig::class.java).size)
                assertEquals(1, context.getBeansOfType(ScheduledAnnotationBeanPostProcessor::class.java).size)
            }
    }

    @Test
    fun `고정 시계가 과거 시각이어도 JWT 발급과 검증이 같은 시계를 따라 만료 전후를 판정한다`() {
        clock.fix(Instant.parse("2026-01-01T00:00:00Z"))
        jdbc.update(
            "insert into hof_accounts (login_id, encrypted_password, created_at) values (?, ?, ?)",
            "fixed-clock-user",
            "fixture",
            clock.now(),
        )
        val accountId = requireNotNull(
            jdbc.queryForObject("select id from hof_accounts where login_id = ?", Long::class.java, "fixed-clock-user"),
        )
        val accessToken = tokens.issue(accountId).value

        mvc.perform(get("/api/automation/unified").header(HttpHeaders.AUTHORIZATION, "Bearer $accessToken"))
            .andExpect(status().isOk)

        clock.advance(Duration.ofMinutes(32))
        mvc.perform(get("/api/automation/unified").header(HttpHeaders.AUTHORIZATION, "Bearer $accessToken"))
            .andExpect(status().isUnauthorized)
    }

    @Test
    fun `매 테스트 전에 런타임 테이블과 게이트웨이는 초기화되고 Flyway 시드 데이터는 유지된다`() {
        assertEquals(0L, jdbc.queryForObject("select count(*) from hof_accounts", Long::class.java))
        assertTrue(requireNotNull(jdbc.queryForObject("select count(*) from town_feature_locations", Long::class.java)) > 0L)
        assertTrue(requireNotNull(jdbc.queryForObject("select count(*) from town_global_job_lease", Long::class.java)) > 0L)
        assertTrue(requireNotNull(jdbc.queryForObject("select count(*) from battle_maps", Long::class.java)) > 0L)

        assertFailsWith<IllegalStateException> {
            hofGateway.execute(
                accountId = 1L,
                request = HofRequest(
                    method = HofHttpMethod.GET,
                    url = "https://hof.zerosic.com/index.php",
                    origin = HofRequestOrigin.INTERACTIVE,
                ),
            )
        }
    }
}
