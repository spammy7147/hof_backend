package app.spammy.hof.scenario

import app.spammy.hof.account.entity.HofAccountEntity
import app.spammy.hof.account.entity.HofCookieEntity
import app.spammy.hof.auth.service.JwtTokenService
import app.spammy.hof.battle.entity.AccountBattleMapStateEntity
import app.spammy.hof.battle.entity.BattleMapEntity
import app.spammy.hof.battle.model.BattleMapKeyMode
import app.spammy.hof.character.entity.CharacterEntity
import app.spammy.hof.external.client.HofGateway
import app.spammy.hof.external.model.HofBattleResult
import app.spammy.hof.external.model.HofHttpResponse
import app.spammy.hof.external.model.HofRequest
import app.spammy.hof.external.parser.BattleResultParser
import app.spammy.hof.town.common.service.AccountHofMutationFence
import jakarta.persistence.EntityManager
import java.io.IOException
import java.time.Instant
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit.SECONDS
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.boot.test.context.TestConfiguration
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Primary
import org.springframework.http.HttpHeaders
import org.springframework.http.MediaType
import org.springframework.test.context.ActiveProfiles
import org.springframework.test.web.servlet.MockMvc
import org.springframework.test.web.servlet.ResultActions
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post
import org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath
import org.springframework.test.web.servlet.result.MockMvcResultMatchers.status
import org.springframework.transaction.support.TransactionTemplate

@SpringBootTest
@ActiveProfiles("test")
@AutoConfigureMockMvc
class ManualBattleSubmissionScenarioTest(
    @Autowired private val mvc: MockMvc,
    @Autowired private val entities: EntityManager,
    @Autowired private val transaction: TransactionTemplate,
    @Autowired private val tokens: JwtTokenService,
    @Autowired private val gateway: BattleGateway,
    @Autowired private val mutationFence: AccountHofMutationFence,
    @Autowired private val parser: ObservableBattleResultParser,
) {
    @Test
    fun `패턴 불러오기 요청이 실패하면 전투 미제출을 알리고 원본 전투 요청을 보내지 않는다`() {
        val mapCode = "manual-preload"
        val accountId = prepareBattles(mapCode, accountCount = 1).single()
        gateway.failingAccounts += accountId
        runBattle(accountId, mapCode)
            .andExpect(status().isServiceUnavailable)
            .andExpect(jsonPath("$.code").value("BATTLE_PATTERN_PRELOAD_FAILED"))
        assertEquals(listOf("load:2"), gateway.steps(accountId))
    }

    @Test
    fun `다른 계정의 전투 준비가 대기 중이어도 패턴을 준비하고 전투를 제출한다`() {
        val mapCode = "manual-parallel"
        val (first, second) = prepareBattles(mapCode, accountCount = 65)
        assertEquals(64L, second - first)
        val hold = PatternHold()
        gateway.holds[first] = hold

        val workers = Executors.newFixedThreadPool(3)
        try {
            val firstRun = workers.submit { runBattle(first, mapCode).andExpect(status().isOk) }
            check(hold.requested.await(5, SECONDS))
            val sameAccount = workers.submit { runBattle(first, mapCode).andExpect(status().isOk) }
            val otherAccount = workers.submit { runBattle(second, mapCode).andExpect(status().isOk) }

            otherAccount.get(5, SECONDS)
            assertEquals(listOf("load:2", "battle"), gateway.steps(second))
            assertEquals(listOf("load:2"), gateway.steps(first))

            hold.release.countDown()
            firstRun.get(5, SECONDS)
            sameAccount.get(5, SECONDS)
            assertEquals(listOf("load:2", "battle", "battle"), gateway.steps(first))
        } finally {
            hold.release.countDown()
            workers.shutdown()
            check(workers.awaitTermination(10, SECONDS))
        }

        transaction.executeWithoutResult {
            val cookie = entities.createQuery(
                "select cookie from HofCookieEntity cookie where cookie.account.id = :accountId", HofCookieEntity::class.java,
            ).setParameter("accountId", first).singleResult
            cookie.value = "new-session"
        }
        runBattle(first, mapCode).andExpect(status().isOk)
        assertEquals(listOf("load:2", "battle", "battle", "load:2", "battle"), gateway.steps(first))
    }

    @Test
    fun `전투 제출 동안에는 계정 변경 잠금을 유지하고 결과 파싱과 로그 저장 시점에는 잠금을 해제한다`() {
        val mapCode = "manual-fence-scope"
        val accountId = prepareBattles(mapCode, accountCount = 1).single()
        val checker = Executors.newSingleThreadExecutor()
        val fenceFreeDuringBattleSubmit = AtomicBoolean(true)
        val fenceFreeDuringParse = AtomicBoolean(false)
        try {
            gateway.onBattleSubmit[accountId] = {
                val acquiredByOtherThread = checker.submit<Boolean> {
                    mutationFence.tryExecuteChange(accountId) { false }
                }.get(5, SECONDS)
                fenceFreeDuringBattleSubmit.set(acquiredByOtherThread)
            }
            parser.onParseAll = {
                val acquiredByOtherThread = checker.submit<Boolean> {
                    mutationFence.tryExecuteChange(accountId) { false }
                }.get(5, SECONDS)
                fenceFreeDuringParse.set(acquiredByOtherThread)
            }
            runBattle(accountId, mapCode).andExpect(status().isOk)
            assertFalse(fenceFreeDuringBattleSubmit.get(), "HOF 전투 제출 중에는 mutationFence를 점유해야 한다")
            assertTrue(fenceFreeDuringParse.get(), "전투 결과 파싱과 로그 저장은 mutationFence 밖에서 실행되어야 한다")
        } finally {
            gateway.onBattleSubmit.remove(accountId)
            parser.onParseAll = null
            checker.shutdown()
            check(checker.awaitTermination(5, SECONDS))
        }
    }

    private fun runBattle(accountId: Long, mapCode: String): ResultActions =
        mvc.perform(
            post("/api/battles/run")
                .header(HttpHeaders.AUTHORIZATION, "Bearer ${tokens.issue(accountId).value}")
                .contentType(MediaType.APPLICATION_JSON)
                .content("""{
                    "categoryId":"battle_map", "mapCode":"$mapCode", "characterIds":["101"],
                    "patternLoads":[{"characterId":"101","slot":2}]
                }"""),
        )

    private fun prepareBattles(mapCode: String, accountCount: Int): List<Long> = requireNotNull(transaction.execute {
        val at = Instant.parse("2026-12-11T00:00:00Z")
        val map = BattleMapEntity(
            categoryId = "battle_map", mapCode = mapCode, name = mapCode, normalizedName = mapCode,
            createdAt = at, updatedAt = at,
        )
        entities.persist(map)
        val accounts = List(accountCount) { index ->
            HofAccountEntity(loginId = "$mapCode-$index", encryptedPassword = "fixture", createdAt = at)
                .also(entities::persist)
        }
        listOf(accounts.first(), accounts.last()).distinct().map { account ->
            entities.persist(AccountBattleMapStateEntity(
                account = account, battleMap = map, keyMode = BattleMapKeyMode.NOT_REQUIRED, rawHref = "fixture", lastSeenAt = at,
            ))
            entities.persist(CharacterEntity(account = account, hofCharacterId = "101", name = "연습 캐릭터", job = "전사", updatedAt = at))
            entities.persist(HofCookieEntity(account = account, name = "PHPSESSID", value = "fixture", updatedAt = at))
            account.id
        }
    })

    class PatternHold {
        val requested = CountDownLatch(1)
        val release = CountDownLatch(1)
    }

    class BattleGateway : HofGateway {
        val failingAccounts = ConcurrentHashMap.newKeySet<Long>()
        val holds = ConcurrentHashMap<Long, PatternHold>()
        val onBattleSubmit = ConcurrentHashMap<Long, () -> Unit>()
        private val requests = ConcurrentHashMap<Long, CopyOnWriteArrayList<String>>()

        fun steps(accountId: Long): List<String> = requests[accountId]?.toList().orEmpty()

        override fun execute(accountId: Long, request: HofRequest, cookies: Map<String, String>): HofHttpResponse {
            val steps = requests.computeIfAbsent(accountId) { CopyOnWriteArrayList() }
            val fields = request.formFields
            if (fields["loadpattern"] == "LOAD") {
                steps += "load:${fields.getValue("patternno")}"
                if (accountId in failingAccounts) throw IOException("패턴 불러오기 통신 실패")
                holds[accountId]?.let { hold ->
                    hold.requested.countDown()
                    check(hold.release.await(10, SECONDS))
                }
                return HofHttpResponse(200, request.url, """
                    <div id="menu2"></div>
                    <form action="?char=101">
                        <input name="patternno" value="2"><input name="loadpattern" value="LOAD">
                        <input name="judge0" value="always"><input name="quantity0" value="0"><input name="skill0" value="attack">
                        <input name="position" value="front" checked><input name="position" value="back">
                        <select name="guard"><option value="none" selected>없음</option></select>
                    </form>
                """.trimIndent(), emptyMap())
            }
            check("monster_battle" in fields)
            steps += "battle"
            onBattleSubmit[accountId]?.invoke()
            return HofHttpResponse(200, request.url, """<div id="menu2"></div>전투 결과""", emptyMap())
        }
    }

    class ObservableBattleResultParser : BattleResultParser() {
        @Volatile
        var onParseAll: (() -> Unit)? = null

        override fun parseAll(html: String, playerName: String?, baseUrl: String): List<HofBattleResult> {
            onParseAll?.invoke()
            return super.parseAll(html, playerName, baseUrl)
        }
    }

    @TestConfiguration(proxyBeanMethods = false)
    class Config {
        @Bean @Primary fun battleGateway() = BattleGateway()
        @Bean @Primary fun observableBattleResultParser() = ObservableBattleResultParser()
    }
}
