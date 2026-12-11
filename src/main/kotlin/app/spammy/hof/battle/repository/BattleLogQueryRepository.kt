package app.spammy.hof.battle.repository

import app.spammy.hof.battle.entity.BattleLogEntity
import app.spammy.hof.battle.entity.BattleLogLootEntity
import app.spammy.hof.battle.entity.BattleLogParticipantEntity
import app.spammy.hof.battle.entity.QBattleLogEntity.battleLogEntity
import app.spammy.hof.battle.entity.QBattleLogLootEntity.battleLogLootEntity
import app.spammy.hof.battle.entity.QBattleLogParticipantEntity.battleLogParticipantEntity
import com.querydsl.core.types.dsl.CaseBuilder
import com.querydsl.core.types.dsl.NumberExpression
import com.querydsl.jpa.impl.JPAQueryFactory
import org.springframework.stereotype.Repository
import jakarta.persistence.LockModeType
import java.time.Instant

/** 최근 전투 한 건의 대용량 HTML 본문을 제외한 스칼라 컬럼과 보관 여부 프로젝션이다. */
data class BattleLogSummaryProjection(
    val id: Long,
    val accountId: Long,
    val categoryIdSnapshot: String,
    val mapCodeSnapshot: String,
    val mapNameSnapshot: String,
    val outcome: String,
    val title: String,
    val turns: Int?,
    val funds: Int?,
    val experience: Int?,
    val quest: String?,
    val enemyHpCurrent: Int?,
    val enemyHpMax: Int?,
    val enemySurvivorsAlive: Int?,
    val enemySurvivorsMax: Int?,
    val enemyTotalDamage: Int?,
    val enemyTurnCurrent: Int?,
    val enemyTurnMax: Int?,
    val allyHpCurrent: Int?,
    val allyHpMax: Int?,
    val allySurvivorsAlive: Int?,
    val allySurvivorsMax: Int?,
    val allyTotalDamage: Int?,
    val allyTurnCurrent: Int?,
    val allyTurnMax: Int?,
    val rawLogUrl: String?,
    val createdAt: Instant,
    val hasArchivedHtml: Boolean,
    val detailArchiveStatus: String,
)

/** 최근 전투 한 건의 scalar 부모와 정렬된 참가자/전리품을 함께 전달하는 read model이다. */
data class BattleLogReadModel(
    val log: BattleLogSummaryProjection,
    val participants: List<BattleLogParticipantEntity>,
    val loots: List<BattleLogLootEntity>,
)

data class BattleLogBoundary(val createdAt: Instant, val logId: Long)

/** 일간·주간·월간 Funds 및 전투 수 단일 조건부 집계 결과다. */
data class BattleFundSummaryProjection(
    val dailyFunds: Long,
    val weeklyFunds: Long,
    val monthlyFunds: Long,
    val dailyBattles: Long,
    val weeklyBattles: Long,
    val monthlyBattles: Long,
)

/** 모험맵 또는 전투맵 한 곳의 총 전투 수와 패배/무승부 집계 결과다. */
data class AdventureMapOutcomeStatsProjection(
    val mapCode: String,
    val mapName: String,
    val totalBattles: Long,
    val defeats: Long,
    val draws: Long,
    val categoryId: String,
)

/**
 * 전투 기록의 최근 목록, 자식 행, 누적 통계를 QueryDSL로만 조회하는 repository다.
 *
 * 최근 목록은 먼저 제한된 부모 ID를 확정한 뒤 부모 scalar, 참가자, 전리품을 각각 한 번씩 조회한다.
 * collection fetch join과 pagination을 결합하지 않으므로 참가자나 전리품 수에 따라 페이지 크기가
 * 흔들리지 않고, 자식 조회의 `IN` 조건도 선택된 부모 ID 범위를 벗어나지 않는다.
 */
@Repository
class BattleLogQueryRepository(
    private val queryFactory: JPAQueryFactory,
) {
    fun findArchivedHtml(accountId: Long, logId: Long): String? = queryFactory
        .select(battleLogEntity.detailHtml.coalesce(battleLogEntity.archivedHtml))
        .from(battleLogEntity)
        .where(battleLogEntity.id.eq(logId), battleLogEntity.account.id.eq(accountId))
        .fetchOne()

    fun findOwnedLog(accountId: Long, logId: Long): BattleLogEntity? = queryFactory
        .selectFrom(battleLogEntity)
        .where(battleLogEntity.id.eq(logId), battleLogEntity.account.id.eq(accountId))
        .fetchOne()

    fun findDueDetailArchives(now: Instant): List<Long> = queryFactory
        .select(battleLogEntity.id)
        .from(battleLogEntity)
        .where(battleLogEntity.detailArchiveStatus.eq("PENDING"),
            battleLogEntity.detailArchiveNextAt.loe(now),
            battleLogEntity.detailArchiveLeaseUntil.isNull.or(battleLogEntity.detailArchiveLeaseUntil.loe(now)))
        .orderBy(battleLogEntity.detailArchiveNextAt.asc(), battleLogEntity.id.asc())
        .limit(20).fetch()

    fun findForDetailArchiveUpdate(id: Long): BattleLogEntity? = queryFactory
        .selectFrom(battleLogEntity)
        .where(battleLogEntity.id.eq(id))
        .setLockMode(LockModeType.PESSIMISTIC_WRITE)
        .fetchOne()

    /** 계정의 최근 전투를 `created_at DESC, id DESC`로 안정적으로 제한하고 자식 행을 일괄 조립한다. */
    fun findRecent(
        accountId: Long,
        limit: Int,
        offset: Int = 0,
        outcome: String? = null,
        before: BattleLogBoundary? = null,
    ): List<BattleLogReadModel> {
        val logIds = queryFactory
            .select(battleLogEntity.id)
            .from(battleLogEntity)
            .where(
                battleLogEntity.account.id.eq(accountId),
                outcome?.let(battleLogEntity.outcome::eq),
                before?.let { boundary ->
                    battleLogEntity.createdAt.lt(boundary.createdAt).or(
                        battleLogEntity.createdAt.eq(boundary.createdAt).and(battleLogEntity.id.lt(boundary.logId)),
                    )
                },
            )
            .orderBy(battleLogEntity.createdAt.desc(), battleLogEntity.id.desc())
            .offset(offset.toLong())
            .limit(limit.toLong())
            .fetch()
        if (logIds.isEmpty()) return emptyList()

        val hasArchivedHtmlExpr = CaseBuilder()
            .`when`(battleLogEntity.detailHtml.isNotNull.or(battleLogEntity.archivedHtml.isNotNull))
            .then(true)
            .otherwise(false)
        val logsById = queryFactory
            .select(
                battleLogEntity.id,
                battleLogEntity.account.id,
                battleLogEntity.categoryIdSnapshot,
                battleLogEntity.mapCodeSnapshot,
                battleLogEntity.mapNameSnapshot,
                battleLogEntity.outcome,
                battleLogEntity.title,
                battleLogEntity.turns,
                battleLogEntity.funds,
                battleLogEntity.experience,
                battleLogEntity.quest,
                battleLogEntity.enemyHpCurrent,
                battleLogEntity.enemyHpMax,
                battleLogEntity.enemySurvivorsAlive,
                battleLogEntity.enemySurvivorsMax,
                battleLogEntity.enemyTotalDamage,
                battleLogEntity.enemyTurnCurrent,
                battleLogEntity.enemyTurnMax,
                battleLogEntity.allyHpCurrent,
                battleLogEntity.allyHpMax,
                battleLogEntity.allySurvivorsAlive,
                battleLogEntity.allySurvivorsMax,
                battleLogEntity.allyTotalDamage,
                battleLogEntity.allyTurnCurrent,
                battleLogEntity.allyTurnMax,
                battleLogEntity.rawLogUrl,
                battleLogEntity.createdAt,
                hasArchivedHtmlExpr,
                battleLogEntity.detailArchiveStatus,
            )
            .from(battleLogEntity)
            .where(battleLogEntity.id.`in`(logIds))
            .orderBy(battleLogEntity.createdAt.desc(), battleLogEntity.id.desc())
            .fetch()
            .associate { row ->
                val id = requireNotNull(row.get(battleLogEntity.id))
                id to BattleLogSummaryProjection(
                    id = id,
                    accountId = requireNotNull(row.get(battleLogEntity.account.id)),
                    categoryIdSnapshot = row.get(battleLogEntity.categoryIdSnapshot).orEmpty(),
                    mapCodeSnapshot = row.get(battleLogEntity.mapCodeSnapshot).orEmpty(),
                    mapNameSnapshot = row.get(battleLogEntity.mapNameSnapshot).orEmpty(),
                    outcome = row.get(battleLogEntity.outcome).orEmpty(),
                    title = row.get(battleLogEntity.title).orEmpty(),
                    turns = row.get(battleLogEntity.turns),
                    funds = row.get(battleLogEntity.funds),
                    experience = row.get(battleLogEntity.experience),
                    quest = row.get(battleLogEntity.quest),
                    enemyHpCurrent = row.get(battleLogEntity.enemyHpCurrent),
                    enemyHpMax = row.get(battleLogEntity.enemyHpMax),
                    enemySurvivorsAlive = row.get(battleLogEntity.enemySurvivorsAlive),
                    enemySurvivorsMax = row.get(battleLogEntity.enemySurvivorsMax),
                    enemyTotalDamage = row.get(battleLogEntity.enemyTotalDamage),
                    enemyTurnCurrent = row.get(battleLogEntity.enemyTurnCurrent),
                    enemyTurnMax = row.get(battleLogEntity.enemyTurnMax),
                    allyHpCurrent = row.get(battleLogEntity.allyHpCurrent),
                    allyHpMax = row.get(battleLogEntity.allyHpMax),
                    allySurvivorsAlive = row.get(battleLogEntity.allySurvivorsAlive),
                    allySurvivorsMax = row.get(battleLogEntity.allySurvivorsMax),
                    allyTotalDamage = row.get(battleLogEntity.allyTotalDamage),
                    allyTurnCurrent = row.get(battleLogEntity.allyTurnCurrent),
                    allyTurnMax = row.get(battleLogEntity.allyTurnMax),
                    rawLogUrl = row.get(battleLogEntity.rawLogUrl),
                    createdAt = requireNotNull(row.get(battleLogEntity.createdAt)),
                    hasArchivedHtml = row.get(hasArchivedHtmlExpr) ?: false,
                    detailArchiveStatus = row.get(battleLogEntity.detailArchiveStatus) ?: "NONE",
                )
            }
        val participantsByLogId = findParticipants(logIds).groupBy { participant -> participant.battleLog.id }
        val lootsByLogId = findLoots(logIds).groupBy { loot -> loot.battleLog.id }

        return logIds.mapNotNull { logId ->
            logsById[logId]?.let { log ->
                BattleLogReadModel(
                    log = log,
                    participants = participantsByLogId[logId].orEmpty(),
                    loots = lootsByLogId[logId].orEmpty(),
                )
            }
        }
    }

    /** 한 전투 로그에 저장된 참가자 행 수를 QueryDSL count로 확인한다. */
    fun countParticipants(logId: Long): Long =
        queryFactory
            .select(battleLogParticipantEntity.id.count())
            .from(battleLogParticipantEntity)
            .where(battleLogParticipantEntity.battleLog.id.eq(logId))
            .fetchOne() ?: 0L

    /** 일간·주간·월간 Funds 합계와 전투 수를 단일 조건부 집계 쿼리로 계산한다. */
    fun summarizeFundsAndBattles(
        accountId: Long,
        daySince: Instant,
        weekSince: Instant,
        monthSince: Instant,
    ): BattleFundSummaryProjection {
        val earliestSince = minOf(daySince, weekSince, monthSince)
        val dailyFunds = fundsSince(daySince)
        val weeklyFunds = fundsSince(weekSince)
        val monthlyFunds = fundsSince(monthSince)
        val dailyBattles = battlesSince(daySince)
        val weeklyBattles = battlesSince(weekSince)
        val monthlyBattles = battlesSince(monthSince)
        val row = queryFactory
            .select(dailyFunds, weeklyFunds, monthlyFunds, dailyBattles, weeklyBattles, monthlyBattles)
            .from(battleLogEntity)
            .where(
                battleLogEntity.account.id.eq(accountId),
                battleLogEntity.createdAt.goe(earliestSince),
            )
            .fetchOne()
        return BattleFundSummaryProjection(
            dailyFunds = row?.get(dailyFunds) ?: 0L,
            weeklyFunds = row?.get(weeklyFunds) ?: 0L,
            monthlyFunds = row?.get(monthlyFunds) ?: 0L,
            dailyBattles = row?.get(dailyBattles) ?: 0L,
            weeklyBattles = row?.get(weeklyBattles) ?: 0L,
            monthlyBattles = row?.get(monthlyBattles) ?: 0L,
        )
    }

    private fun fundsSince(since: Instant): NumberExpression<Long> =
        CaseBuilder()
            .`when`(battleLogEntity.createdAt.goe(since).and(battleLogEntity.funds.isNotNull))
            .then(battleLogEntity.funds.longValue())
            .otherwise(0L)
            .sum()
            .coalesce(0L)

    private fun battlesSince(since: Instant): NumberExpression<Long> =
        CaseBuilder()
            .`when`(battleLogEntity.createdAt.goe(since))
            .then(1L)
            .otherwise(0L)
            .sum()
            .coalesce(0L)

    /** 승리를 포함한 모험맵·전투맵 전투를 집계한다. 표시 대상은 유형·맵 코드별 합산 후 결정한다. */
    fun findAdventureMapOutcomeStats(accountId: Long, since: Instant, until: Instant? = null): List<AdventureMapOutcomeStatsProjection> {
        val totalBattles = battleLogEntity.id.count()
        val defeats = outcomeCount("DEFEAT")
        val draws = outcomeCount("DRAW")
        return queryFactory
            .select(
                battleLogEntity.categoryIdSnapshot,
                battleLogEntity.mapCodeSnapshot,
                battleLogEntity.mapNameSnapshot,
                totalBattles,
                defeats,
                draws,
            )
            .from(battleLogEntity)
            .where(
                battleLogEntity.account.id.eq(accountId),
                battleLogEntity.categoryIdSnapshot.`in`("adventure_map", "battle_map"),
                battleLogEntity.createdAt.goe(since),
                until?.let { battleLogEntity.createdAt.lt(it) },
            )
            .groupBy(battleLogEntity.categoryIdSnapshot, battleLogEntity.mapCodeSnapshot, battleLogEntity.mapNameSnapshot)
            .orderBy(defeats.desc(), draws.desc(), battleLogEntity.mapNameSnapshot.asc())
            .fetch()
            .map { row ->
                AdventureMapOutcomeStatsProjection(
                    mapCode = row.get(battleLogEntity.mapCodeSnapshot).orEmpty(),
                    mapName = row.get(battleLogEntity.mapNameSnapshot).orEmpty(),
                    totalBattles = row.get(totalBattles) ?: 0L,
                    defeats = row.get(defeats) ?: 0L,
                    draws = row.get(draws) ?: 0L,
                    categoryId = row.get(battleLogEntity.categoryIdSnapshot).orEmpty(),
                )
            }
    }

    private fun findParticipants(logIds: Collection<Long>): List<BattleLogParticipantEntity> =
        queryFactory
            .selectFrom(battleLogParticipantEntity)
            .where(battleLogParticipantEntity.battleLog.id.`in`(logIds))
            .orderBy(
                battleLogParticipantEntity.battleLog.id.asc(),
                battleLogParticipantEntity.slotIndex.asc(),
                battleLogParticipantEntity.id.asc(),
            )
            .fetch()

    private fun findLoots(logIds: Collection<Long>): List<BattleLogLootEntity> =
        queryFactory
            .selectFrom(battleLogLootEntity)
            .where(battleLogLootEntity.battleLog.id.`in`(logIds))
            .orderBy(
                battleLogLootEntity.battleLog.id.asc(),
                battleLogLootEntity.displayOrder.asc(),
                battleLogLootEntity.id.asc(),
            )
            .fetch()

    private fun outcomeCount(outcome: String) =
        CaseBuilder()
            .`when`(battleLogEntity.outcome.eq(outcome))
            .then(1L)
            .otherwise(0L)
            .sum()
            .coalesce(0L)
}
