package app.spammy.hof.battle.controller

import app.spammy.hof.battle.dto.BattleLogResponse
import app.spammy.hof.battle.dto.BattleLogHtmlResponse
import app.spammy.hof.battle.dto.BattleLogPageResponse
import app.spammy.hof.battle.dto.BattleStatsResponse
import app.spammy.hof.battle.dto.AdventureMapStatsPeriod
import app.spammy.hof.battle.service.BattleLogService
import app.spammy.hof.common.security.CurrentAccountId
import java.time.LocalDate
import org.springframework.format.annotation.DateTimeFormat
import org.springframework.web.bind.annotation.GetMapping
import org.springframework.web.bind.annotation.PathVariable
import org.springframework.web.bind.annotation.RequestMapping
import org.springframework.web.bind.annotation.RequestParam
import org.springframework.web.bind.annotation.RestController

@RestController
@RequestMapping("/api/battle")
/**
 * 저장된 전투 결과 로그와 통계 조회 API다.
 */
class BattleLogController(
    private val battleLogService: BattleLogService,
) {
    @GetMapping("/logs/{logId}/html")
    fun archivedHtml(
        @CurrentAccountId accountId: Long,
        @PathVariable logId: Long,
    ): BattleLogHtmlResponse = battleLogService.findArchive(accountId, logId)

    /**
     * 최근 전투 로그를 최신순으로 조회한다.
     */
    @GetMapping("/logs")
    fun findRecentLogs(
        @CurrentAccountId accountId: Long,
        @RequestParam(defaultValue = "20") limit: Int,
        @RequestParam(defaultValue = "0") offset: Int,
        @RequestParam(required = false) outcome: String?,
    ): List<BattleLogResponse> =
        battleLogService.findRecent(accountId = accountId, limit = limit, offset = offset, outcome = outcome)

    @GetMapping("/logs/page")
    fun findLogPage(
        @CurrentAccountId accountId: Long,
        @RequestParam(defaultValue = "20") limit: Int,
        @RequestParam(required = false) cursor: String?,
        @RequestParam(required = false) outcome: String?,
    ): BattleLogPageResponse = battleLogService.findPage(
        accountId = accountId, limit = limit, cursor = cursor, outcome = outcome,
    )

    /**
     * 기간별 Funds와 모험맵 패배·무승부 집계를 반환한다.
     */
    @GetMapping("/stats")
    fun summarize(
        @CurrentAccountId accountId: Long,
        @RequestParam(defaultValue = "DAY") adventurePeriod: AdventureMapStatsPeriod,
        @RequestParam(required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) date: LocalDate? = null,
        @RequestParam(defaultValue = "true") includeFundsSummary: Boolean = true,
    ): BattleStatsResponse =
        battleLogService.summarize(accountId, adventurePeriod, date, includeFundsSummary)
}
