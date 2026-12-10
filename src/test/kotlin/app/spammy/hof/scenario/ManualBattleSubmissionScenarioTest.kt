package app.spammy.hof.scenario

import app.spammy.hof.account.entity.HofAccountEntity
import app.spammy.hof.account.entity.HofCookieEntity
import app.spammy.hof.auth.service.JwtTokenService
import app.spammy.hof.battle.entity.AccountBattleMapStateEntity
import app.spammy.hof.battle.entity.BattleMapEntity
import app.spammy.hof.battle.model.BattleMapKeyMode
import app.spammy.hof.character.entity.CharacterEntity
import app.spammy.hof.external.client.HofGateway
import app.spammy.hof.external.model.HofHttpResponse
import app.spammy.hof.external.model.HofRequest
import jakarta.persistence.EntityManager
import java.io.IOException
import java.time.Instant
import kotlin.test.assertEquals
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
    @Autowired private val gateway: FailingPatternGateway,
) {
    @Test
    fun `패턴 불러오기 요청이 실패하면 전투 미제출을 알리고 원본 전투 요청을 보내지 않는다`() {
        val accountId = prepareBattle()
        val authorization = "Bearer ${tokens.issue(accountId).value}"

        mvc.perform(
            post("/api/battles/run")
                .header(HttpHeaders.AUTHORIZATION, authorization)
                .contentType(MediaType.APPLICATION_JSON)
                .content("""{
                    "categoryId":"battle_map", "mapCode":"manual-preload", "characterIds":["101"],
                    "patternLoads":[{"characterId":"101","slot":2}]
                }"""),
        )
            .andExpect(status().isServiceUnavailable)
            .andExpect(jsonPath("$.code").value("BATTLE_PATTERN_PRELOAD_FAILED"))
        assertEquals(1, gateway.requests.size)
        assertEquals("LOAD", gateway.requests.single().formFields["loadpattern"])
    }

    private fun prepareBattle(): Long = requireNotNull(transaction.execute {
        val at = Instant.parse("2026-12-11T00:00:00Z")
        val account = HofAccountEntity(loginId = "manual-battle-preload", encryptedPassword = "fixture", createdAt = at)
        val map = BattleMapEntity(
            categoryId = "battle_map", mapCode = "manual-preload", name = "연습 전장", normalizedName = "연습 전장",
            createdAt = at, updatedAt = at,
        )
        entities.persist(account)
        entities.persist(map)
        entities.persist(AccountBattleMapStateEntity(
            account = account, battleMap = map, keyMode = BattleMapKeyMode.NOT_REQUIRED, rawHref = "fixture", lastSeenAt = at,
        ))
        entities.persist(CharacterEntity(account = account, hofCharacterId = "101", name = "연습 캐릭터", job = "전사", updatedAt = at))
        entities.persist(HofCookieEntity(account = account, name = "PHPSESSID", value = "fixture", updatedAt = at))
        account.id
    })

    class FailingPatternGateway : HofGateway {
        val requests = mutableListOf<HofRequest>()

        override fun execute(accountId: Long, request: HofRequest, cookies: Map<String, String>): HofHttpResponse {
            requests.add(request)
            throw IOException("패턴 불러오기 통신 실패")
        }
    }

    @TestConfiguration(proxyBeanMethods = false)
    class Config {
        @Bean @Primary fun failingPatternGateway() = FailingPatternGateway()
    }
}
