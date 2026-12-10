package app.spammy.hof.scenario

import app.spammy.hof.auth.service.JwtTokenService
import java.time.OffsetDateTime
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc
import org.springframework.http.HttpHeaders
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.test.context.ActiveProfiles
import org.springframework.test.web.servlet.MockMvc
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get
import org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath
import org.springframework.test.web.servlet.result.MockMvcResultMatchers.status
import tools.jackson.databind.JsonNode
import tools.jackson.databind.ObjectMapper

@SpringBootTest
@ActiveProfiles("test")
@AutoConfigureMockMvc
class BattleLogPaginationScenarioTest(
    @Autowired private val mvc: MockMvc,
    @Autowired private val mapper: ObjectMapper,
    @Autowired private val jdbc: JdbcTemplate,
    @Autowired private val tokens: JwtTokenService,
) {
    @Test
    fun `전투 로그를 읽는 사이 새 기록이 생겨도 같은 결과의 이전 로그를 끝까지 읽는다`() {
        val account = account("battle-log-reader")
        val other = account("other-battle-log-reader")
        val time = OffsetDateTime.parse("2026-12-11T00:00:00.123456Z")
        log(account, "같은 시각의 이전 승리", time)
        log(other, "다른 계정의 이전 기록", time)
        log(account, "같은 시각의 이후 승리", time)
        log(account, "가장 오래된 승리", time.minusSeconds(1))
        log(account, "다른 결과", time.minusSeconds(1), outcome = "DEFEAT")
        log(other, "다른 계정의 최근 기록", time)
        val token = tokens.issue(account).value

        val first = page(token)
        assertEquals(listOf("같은 시각의 이후 승리"), titles(first["logs"]))
        val firstCursor = assertNotNull(first["nextCursor"].stringValue())

        log(account, "새로 저장된 승리", time.plusSeconds(1))
        log(account, "같은 시각에 새로 저장된 승리", time)

        val second = page(token, firstCursor)
        assertEquals(listOf("같은 시각의 이전 승리"), titles(second["logs"]))
        val last = page(token, assertNotNull(second["nextCursor"].stringValue()))
        assertEquals(listOf("가장 오래된 승리"), titles(last["logs"]))
        assertEquals(true, last["nextCursor"].isNull)
        assertEquals(listOf("새로 저장된 승리"), titles(page(token)["logs"]))
    }

    @Test
    fun `기존 오프셋 응답은 배열을 유지하고 두 조회는 한 페이지에 최대 백 건을 반환한다`() {
        val account = account("battle-log-page-limits")
        val time = OffsetDateTime.parse("2026-12-11T01:00:00Z")
        (1..102).forEach { log(account, "전투 $it", time) }
        val token = tokens.issue(account).value

        val legacy = mvc.perform(
            get("/api/battle/logs")
                .header(HttpHeaders.AUTHORIZATION, "Bearer $token")
                .param("limit", "200").param("offset", "1").param("outcome", "VICTORY"),
        ).andExpect(status().isOk).andExpect(jsonPath("$").isArray).andReturn().response
        assertEquals((101 downTo 2).map { "전투 $it" }, titles(mapper.readTree(legacy.contentAsByteArray)))

        val first = page(token, limit = "200")
        assertEquals((102 downTo 3).map { "전투 $it" }, titles(first["logs"]))
        val last = page(token, assertNotNull(first["nextCursor"].stringValue()), limit = "200")
        assertEquals(listOf("전투 2", "전투 1"), titles(last["logs"]))
        assertEquals(true, last["nextCursor"].isNull)
    }

    @Test
    fun `잘못된 페이지 위치는 잘못된 요청으로 응답한다`() {
        val token = tokens.issue(account("invalid-battle-log-cursor")).value
        mvc.perform(
            get("/api/battle/logs/page")
                .header(HttpHeaders.AUTHORIZATION, "Bearer $token").param("cursor", "존재하지 않는 위치"),
        ).andExpect(status().isBadRequest).andExpect(jsonPath("$.code").value("INVALID_REQUEST"))
    }

    private fun page(token: String, cursor: String? = null, limit: String = "1"): JsonNode {
        val request = get("/api/battle/logs/page")
            .header(HttpHeaders.AUTHORIZATION, "Bearer $token")
            .param("limit", limit)
            .param("outcome", "VICTORY")
        cursor?.let { request.param("cursor", it) }
        val response = mvc.perform(request).andExpect(status().isOk).andReturn().response
        return mapper.readTree(response.contentAsByteArray)
    }

    private fun titles(rows: JsonNode): List<String> = rows.values().map { it["title"].asString() }

    private fun account(loginId: String): Long {
        jdbc.update(
            "insert into hof_accounts (login_id, encrypted_password, created_at) values (?, ?, current_timestamp)",
            loginId, "fixture",
        )
        return requireNotNull(jdbc.queryForObject("select id from hof_accounts where login_id = ?", Long::class.java, loginId))
    }

    private fun log(accountId: Long, title: String, createdAt: OffsetDateTime, outcome: String = "VICTORY") {
        jdbc.update(
            """insert into battle_logs (account_id, category_id, map_code, map_name_snapshot, outcome, title, created_at)
               values (?, 'battle', '0001', '시나리오 맵', ?, ?, ?)""",
            accountId, outcome, title, createdAt,
        )
    }
}
