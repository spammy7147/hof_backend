package app.spammy.hof.scenario

import app.spammy.hof.account.entity.HofAccountEntity
import app.spammy.hof.account.repository.HofAccountRepository
import app.spammy.hof.auth.service.JwtTokenService
import app.spammy.hof.character.entity.CharacterEntity
import app.spammy.hof.character.entity.CharacterHofIdHistoryEntity
import app.spammy.hof.character.entity.CharacterHofIdLinkReason
import app.spammy.hof.character.entity.CharacterLifecycle
import app.spammy.hof.character.entity.CharacterPatternSlotEntity
import app.spammy.hof.character.repository.CharacterHofIdHistoryRepository
import app.spammy.hof.character.repository.CharacterPatternSlotCommandRepository
import app.spammy.hof.character.repository.CharacterRepository
import app.spammy.hof.party.dto.CreatePartyPresetRequest
import app.spammy.hof.party.dto.PartyPresetMemberRequest
import java.time.Instant
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.Future
import java.util.concurrent.TimeUnit.MILLISECONDS
import java.util.concurrent.TimeUnit.SECONDS
import java.util.concurrent.locks.LockSupport
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc
import org.springframework.http.HttpHeaders
import org.springframework.http.MediaType
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.test.context.ActiveProfiles
import org.springframework.test.web.servlet.MockMvc
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get as httpGet
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post as httpPost
import org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath
import org.springframework.test.web.servlet.result.MockMvcResultMatchers.status
import org.springframework.transaction.support.TransactionTemplate
import tools.jackson.databind.JsonNode
import tools.jackson.databind.ObjectMapper

@SpringBootTest
@ActiveProfiles("test")
@AutoConfigureMockMvc
class CharacterLinkPresetScenarioTest(
    @Autowired private val mvc: MockMvc,
    @Autowired private val mapper: ObjectMapper,
    @Autowired private val accounts: HofAccountRepository,
    @Autowired private val characters: CharacterRepository,
    @Autowired private val histories: CharacterHofIdHistoryRepository,
    @Autowired private val patterns: CharacterPatternSlotCommandRepository,
    @Autowired private val tokens: JwtTokenService,
    @Autowired private val transaction: TransactionTemplate,
    @Autowired private val jdbc: JdbcTemplate,
) {
    @Test
    fun `새 ID의 캐릭터를 프리셋에서 사용하면 연결 요청이 두 기록과 슬롯 전체를 보존한다`() {
        val roster = roster("link-conflict")
        val preset = savePreset(roster, "원정 파티", listOf("101" to 1, "202" to 2))
        val secondPreset = savePreset(roster, "수비 파티", listOf("202" to 2, "202" to 2))
        val unrelatedPreset = savePreset(roster, "기존 파티", listOf("101" to 1))
        val missingBefore = roster.character(roster.missingId)
        val replacementBefore = roster.character(roster.replacementId)

        link(roster)
            .andExpect(status().isConflict)
            .andExpect(jsonPath("$.code").value("CHARACTER_LINK_PRESET_CONFLICT"))
            .andExpect(jsonPath("$.details.affectedPresets[0].id").value(preset["id"].asLong()))
            .andExpect(jsonPath("$.details.affectedPresets[0].name").value("원정 파티"))
            .andExpect(jsonPath("$.details.affectedPresets[1].id").value(secondPreset["id"].asLong()))
            .andExpect(jsonPath("$.details.affectedPresets[1].name").value("수비 파티"))
            .andExpect(jsonPath("$.details.affectedPresets.length()").value(2))

        assertEquals(missingBefore, roster.character(roster.missingId))
        assertEquals(replacementBefore, roster.character(roster.replacementId))
        val savedPresets = roster.get("/api/party-presets").associateBy { it["id"].asLong() }
        for (original in listOf(preset, secondPreset, unrelatedPreset)) {
            val saved = savedPresets.getValue(original["id"].asLong())
            assertEquals(original["members"], saved["members"])
        }
    }

    @Test
    fun `새 기록에 연결된 프리셋이 없으면 기존 기록과 패턴 슬롯을 새 ID로 이어간다`() {
        val roster = roster("link-without-conflict")
        val preset = savePreset(roster, "기존 파티", listOf("101" to 1))

        link(roster).andExpect(status().isOk)

        val character = roster.character(roster.missingId)
        assertEquals(roster.missingId, character["id"].asLong())
        assertEquals("202", character["hofCharacterId"].asString())
        assertEquals("ACTIVE", character["lifecycle"].asString())
        val history = character["hofIdHistory"]
        assertEquals(2, history.size())
        assertEquals("101", history[0]["hofCharacterId"].asString())
        assertEquals("202", history[1]["hofCharacterId"].asString())
        assertEquals("MANUAL_LINK", history[1]["linkReason"].asString())
        assertFalse(history[0]["validTo"].isNull)
        assertTrue(history[1]["userConfirmed"].asBoolean())
        assertTrue(history[1]["validTo"].isNull)
        mvc.perform(
            httpGet("/api/characters/records/${roster.replacementId}")
                .header(HttpHeaders.AUTHORIZATION, roster.authorization),
        ).andExpect(status().isNotFound)

        val savedPreset = roster.get("/api/party-presets")[0]
        assertEquals(preset["id"], savedPreset["id"])
        assertEquals("202", savedPreset["members"][0]["characterId"].asString())
        assertEquals(1, savedPreset["members"][0]["patternSlot"].asInt())
    }

    @Test
    fun `같은 계정의 프리셋 저장 중 시작한 연결은 커밋된 슬롯을 지우지 않는다`() {
        val roster = roster("link-during-save")
        val savingSession = CompletableFuture<Int>()
        val allowCommit = CountDownLatch(1)
        val workers = Executors.newFixedThreadPool(2)

        try {
            val saved = workers.submit<JsonNode> {
                requireNotNull(transaction.execute {
                    val preset = savePreset(roster, "동시 저장 파티", listOf("202" to 2))
                    savingSession.complete(requireNotNull(jdbc.queryForObject("select session_id()", Int::class.java)))
                    check(allowCommit.await(10, SECONDS))
                    preset
                })
            }
            val holderId = savingSession.get(10, SECONDS)
            val linked = workers.submit {
                link(roster).andExpect(status().isConflict)
            }
            awaitBlockedLink(holderId, linked)
            allowCommit.countDown()

            val preset = saved.get(10, SECONDS)
            linked.get(10, SECONDS)
            val committed = roster.get("/api/party-presets")[0]
            assertEquals(preset["id"], committed["id"])
            assertEquals(preset["members"], committed["members"])
        } finally {
            allowCommit.countDown()
            workers.shutdownNow()
        }
    }

    private fun awaitBlockedLink(holderId: Int, linked: Future<*>) {
        // H2가 기록한 blocker를 확인해야 HTTP 요청이 계정 행 잠금까지 도달했음을 알 수 있다.
        val deadline = System.nanoTime() + SECONDS.toNanos(5)
        while (System.nanoTime() < deadline && !linked.isDone) {
            val blocked = jdbc.queryForObject(
                "select count(*) from information_schema.sessions where blocker_id = ?", Int::class.java, holderId,
            )
            if (blocked == 1) return
            LockSupport.parkNanos(MILLISECONDS.toNanos(10))
        }
        if (linked.isDone) linked.get()
        error("연결 요청이 프리셋 저장의 계정 잠금에서 대기하지 않았습니다.")
    }

    private fun roster(login: String): Roster {
        val observedAt = Instant.parse("2026-10-01T00:00:00Z")
        val account = accounts.save(HofAccountEntity(loginId = login, encryptedPassword = "fixture", createdAt = observedAt))
        fun character(hofId: String, name: String, pattern: Int, lifecycle: CharacterLifecycle): Long {
            val record = characters.save(
                CharacterEntity(
                    account = account, hofCharacterId = hofId, name = name, job = "전사",
                    updatedAt = observedAt, patternSlotCount = 1, lifecycle = lifecycle,
                ),
            )
            histories.save(
                CharacterHofIdHistoryEntity(
                    character = record, account = account, hofCharacterId = hofId, validFrom = observedAt,
                    linkReason = CharacterHofIdLinkReason.INITIAL_SYNC, userConfirmed = false,
                ),
            )
            patterns.save(CharacterPatternSlotEntity(character = record, slotCode = pattern.toString(), label = name, canLoad = true))
            return record.id
        }
        return Roster(
            authorization = "Bearer ${tokens.issue(account.id).value}",
            missingId = character("101", "기존 캐릭터", 1, CharacterLifecycle.MISSING),
            replacementId = character("202", "새 캐릭터", 2, CharacterLifecycle.ACTIVE),
        )
    }

    private fun savePreset(roster: Roster, name: String, slots: List<Pair<String, Int>>): JsonNode {
        val request = CreatePartyPresetRequest(
            name = name,
            members = (0..4).map { index ->
                val slot = slots.getOrNull(index)
                PartyPresetMemberRequest(slotIndex = index, characterId = slot?.first, patternSlot = slot?.second)
            },
        )
        val response = roster.post("/api/party-presets", request)
            .andExpect(status().isOk)
            .andReturn().response
        return mapper.readTree(response.contentAsByteArray)
    }

    private fun link(roster: Roster) = roster.post(
        "/api/characters/identity/link",
        mapOf("characterId" to roster.missingId, "newHofCharacterId" to "202"),
    )

    private inner class Roster(val authorization: String, val missingId: Long, val replacementId: Long) {
        fun character(id: Long) = get("/api/characters/records/$id")

        fun get(path: String): JsonNode {
            val response = mvc.perform(httpGet(path).header(HttpHeaders.AUTHORIZATION, authorization))
                .andExpect(status().isOk)
                .andReturn().response
            return mapper.readTree(response.contentAsByteArray)
        }

        fun post(path: String, body: Any) = mvc.perform(
            httpPost(path).header(HttpHeaders.AUTHORIZATION, authorization)
                .contentType(MediaType.APPLICATION_JSON)
                .content(mapper.writeValueAsBytes(body)),
        )
    }
}
