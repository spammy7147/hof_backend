package app.spammy.hof.scenario

import app.spammy.hof.auth.service.JwtTokenService
import app.spammy.hof.battle.repository.BattleLogQueryRepository
import app.spammy.hof.common.time.TimeProvider
import java.time.Instant
import java.time.OffsetDateTime
import java.time.ZoneOffset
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
    @Autowired private val timeProvider: TimeProvider,
    @Autowired private val battleLogQueryRepository: BattleLogQueryRepository,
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

    @Test
    fun `전투 로그 목록은 결과 필터 복합 인덱스가 존재하고 보관 HTML 여부만 정확히 반환한다`() {
        val indexColumns = jdbc.queryForList(
            """select lower(column_name) from information_schema.index_columns
               where lower(table_name) = 'battle_logs'
                 and lower(index_name) = 'idx_battle_logs_account_outcome_created'
               order by ordinal_position asc""",
            String::class.java,
        )
        assertEquals(listOf("account_id", "outcome", "created_at", "id"), indexColumns)

        val account = account("battle-log-archive-flag")
        val time = OffsetDateTime.parse("2026-12-11T02:00:00Z")
        log(account, "보관 없음", time.minusSeconds(3), outcome = "DEFEAT")
        log(account, "응답만 보관", time.minusSeconds(2), outcome = "DEFEAT", archivedHtml = "<html>summary</html>", detailArchiveStatus = "SUMMARY")
        log(account, "상세만 보관", time.minusSeconds(1), outcome = "DEFEAT", detailHtml = "<html>detail</html>", detailArchiveStatus = "STORED")
        log(account, "둘 다 보관", time, outcome = "DEFEAT", archivedHtml = "<html>summary</html>", detailHtml = "<html>detail</html>", detailArchiveStatus = "STORED")
        val token = tokens.issue(account).value

        val response = mvc.perform(
            get("/api/battle/logs/page")
                .header(HttpHeaders.AUTHORIZATION, "Bearer $token")
                .param("limit", "10").param("outcome", "DEFEAT"),
        ).andExpect(status().isOk).andReturn().response
        val rows = mapper.readTree(response.contentAsByteArray)["logs"]
        assertEquals(
            listOf(
                "둘 다 보관" to true,
                "상세만 보관" to true,
                "응답만 보관" to true,
                "보관 없음" to false,
            ),
            rows.values().map { it["title"].asString() to it["hasArchivedHtml"].asBoolean() },
        )
    }

    @Test
    fun `전투 통계는 단일 조건부 집계로 기간별 Funds와 전투 수를 계산하고 요약 생략 시 맵 결과만 반환한다`() {
        val account = account("battle-stats-summary")
        val other = account("battle-stats-other")
        val now = timeProvider.now().atOffset(ZoneOffset.UTC)
        log(account, "오늘 승리", now, outcome = "VICTORY", categoryId = "battle_map", mapCode = "0001", funds = 100)
        log(account, "오늘 패배(Funds 없음)", now.minusSeconds(1), outcome = "DEFEAT", categoryId = "adventure_map", mapCode = "adv1", funds = null)
        log(other, "타 계정 기록", now, outcome = "DEFEAT", categoryId = "adventure_map", mapCode = "adv1", funds = 999)
        val token = tokens.issue(account).value

        val full = mapper.readTree(
            mvc.perform(
                get("/api/battle/stats")
                    .header(HttpHeaders.AUTHORIZATION, "Bearer $token")
                    .param("adventurePeriod", "DAY"),
            ).andExpect(status().isOk).andReturn().response.contentAsByteArray,
        )
        assertEquals(100L, full["dailyFunds"].asLong())
        assertEquals(100L, full["weeklyFunds"].asLong())
        assertEquals(100L, full["monthlyFunds"].asLong())
        assertEquals(2L, full["dailyBattles"].asLong())
        assertEquals(2L, full["weeklyBattles"].asLong())
        assertEquals(2L, full["monthlyBattles"].asLong())
        assertEquals(1, full["adventureMapOutcomes"].size())
        assertEquals("adv1", full["adventureMapOutcomes"][0]["mapCode"].asString())
        assertEquals(1L, full["adventureMapOutcomes"][0]["defeats"].asLong())

        val mapOnly = mapper.readTree(
            mvc.perform(
                get("/api/battle/stats")
                    .header(HttpHeaders.AUTHORIZATION, "Bearer $token")
                    .param("adventurePeriod", "DAY")
                    .param("includeFundsSummary", "false"),
            ).andExpect(status().isOk).andReturn().response.contentAsByteArray,
        )
        assertEquals(0L, mapOnly["dailyFunds"].asLong())
        assertEquals(0L, mapOnly["weeklyFunds"].asLong())
        assertEquals(0L, mapOnly["monthlyFunds"].asLong())
        assertEquals(0L, mapOnly["dailyBattles"].asLong())
        assertEquals(0L, mapOnly["weeklyBattles"].asLong())
        assertEquals(0L, mapOnly["monthlyBattles"].asLong())
        assertEquals(1, mapOnly["adventureMapOutcomes"].size())
        assertEquals("adv1", mapOnly["adventureMapOutcomes"][0]["mapCode"].asString())

        // 월 경계를 걸친 주(weekSince < monthSince)에서도 주간 집계가 이전 달 월요일 기록을 누락하지 않는다.
        val crossMonthAccount = account("battle-stats-cross-month")
        val weekStart = Instant.parse("2026-04-27T15:00:00Z") // 2026-04-28 00:00 KST (Monday)
        val monthStart = Instant.parse("2026-04-30T15:00:00Z") // 2026-05-01 00:00 KST
        val dayStart = Instant.parse("2026-05-01T15:00:00Z") // 2026-05-02 00:00 KST
        log(crossMonthAccount, "전월 월요일", weekStart.plusSeconds(60).atOffset(ZoneOffset.UTC), funds = 50)
        log(crossMonthAccount, "당월 1일", monthStart.plusSeconds(60).atOffset(ZoneOffset.UTC), funds = 70)
        log(crossMonthAccount, "오늘", dayStart.plusSeconds(60).atOffset(ZoneOffset.UTC), funds = 90)
        val summary = battleLogQueryRepository.summarizeFundsAndBattles(crossMonthAccount, dayStart, weekStart, monthStart)
        assertEquals(90L, summary.dailyFunds)
        assertEquals(210L, summary.weeklyFunds)
        assertEquals(160L, summary.monthlyFunds)
        assertEquals(1L, summary.dailyBattles)
        assertEquals(3L, summary.weeklyBattles)
        assertEquals(2L, summary.monthlyBattles)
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

    private fun log(
        accountId: Long,
        title: String,
        createdAt: OffsetDateTime,
        outcome: String = "VICTORY",
        archivedHtml: String? = null,
        detailHtml: String? = null,
        detailArchiveStatus: String = "NONE",
        categoryId: String = "battle",
        mapCode: String = "0001",
        funds: Int? = null,
    ) {
        jdbc.update(
            """insert into battle_logs (
                   account_id, category_id, map_code, map_name_snapshot, outcome, title, created_at,
                   archived_html, detail_html, detail_archive_status, funds
               ) values (?, ?, ?, '시나리오 맵', ?, ?, ?, ?, ?, ?, ?)""",
            accountId, categoryId, mapCode, outcome, title, createdAt, archivedHtml, detailHtml, detailArchiveStatus, funds,
        )
    }
}
