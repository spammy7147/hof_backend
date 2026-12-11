package app.spammy.hof.common.contract

import app.spammy.hof.automation.outbox.AutomationWakeupEvent
import app.spammy.hof.battle.dto.BattleLogHtmlResponse
import app.spammy.hof.battle.dto.BattleLogResponse
import app.spammy.hof.battle.dto.BattleMapResponse
import app.spammy.hof.battle.dto.BattleSideResponse
import app.spammy.hof.battle.dto.RunBattleRequest
import app.spammy.hof.battle.model.BattleMapKeyMode
import app.spammy.hof.common.error.ErrorResponse
import app.spammy.hof.status.dto.HofStatusResponse
import java.time.Instant
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue
import tools.jackson.module.kotlin.jacksonObjectMapper

class ApiAndEventSerializationContractTest {
    private val mapper = jacksonObjectMapper()

    @Test
    fun `RunBattleRequest는 선택 필드 누락과 알 수 없는 추가 필드를 허용하고 레거시 multi 계약을 보존한다`() {
        val legacyJson = """
            {
              "categoryId": "battle_map",
              "mapCode": "gb0",
              "characterIds": ["c1"],
              "multi": true,
              "unknownFutureField": "ignored"
            }
        """.trimIndent()

        val decoded = mapper.readValue(legacyJson, RunBattleRequest::class.java)

        assertEquals(emptyList(), decoded.patternLoads)
        assertEquals(1, decoded.battleCount)
        assertTrue(decoded.multi)
        assertEquals(3, decoded.resolvedBattleCount())
        assertEquals(decoded, mapper.readValue(mapper.writeValueAsString(decoded), RunBattleRequest::class.java))
    }

    @Test
    fun `HofStatusResponse는 선택 관측 필드 누락과 알 수 없는 추가 필드를 허용한다`() {
        val json = """
            {
              "accountId": 7,
              "playerName": "공민이",
              "funds": 1000,
              "timeCurrent": 300,
              "timeMax": 6000,
              "work": "Nothing",
              "auction": "Nothing",
              "totalCharacterCount": 5,
              "synchronizedCharacterCount": 5,
              "characterSyncRequired": false,
              "observedAt": "2026-07-13T00:00:00Z",
              "futureStatusField": 123
            }
        """.trimIndent()

        val decoded = mapper.readValue(json, HofStatusResponse::class.java)

        assertFalse(decoded.characterRosterObservationPending)
        assertNull(decoded.characterRosterObservationRequestedAt)
        assertEquals(Instant.parse("2026-07-13T00:00:00Z"), decoded.observedAt)
        assertEquals(decoded, mapper.readValue(mapper.writeValueAsString(decoded), HofStatusResponse::class.java))
    }

    @Test
    fun `BattleMapResponse는 선택 supportsThreeBattles 누락과 알 수 없는 추가 필드를 허용한다`() {
        val json = """
            {
              "categoryId": "battle_map",
              "mapCode": "gb0",
              "name": "고블린 숲",
              "groupName": null,
              "groupOrder": 1,
              "mapOrder": 2,
              "recommendedLevel": "1-10",
              "availableCount": null,
              "attemptCount": null,
              "winCount": null,
              "cooldownRemainingText": null,
              "cooldownRemainingSeconds": null,
              "keyMode": "NOT_REQUIRED",
              "keyCount": null,
              "requiredTime": 100,
              "enabled": true,
              "resolved": true,
              "iconUrl": null,
              "rawHref": "?menu=hunt&common=gb0",
              "futureCatalogFlag": true
            }
        """.trimIndent()

        val decoded = mapper.readValue(json, BattleMapResponse::class.java)

        assertEquals(BattleMapKeyMode.NOT_REQUIRED, decoded.keyMode)
        assertFalse(decoded.supportsThreeBattles)
        assertEquals(decoded, mapper.readValue(mapper.writeValueAsString(decoded), BattleMapResponse::class.java))
    }

    @Test
    fun `BattleLogResponse와 BattleLogHtmlResponse는 아카이브 선택 필드 누락과 알 수 없는 필드를 허용한다`() {
        val logJson = """
            {
              "id": 10,
              "accountId": 7,
              "categoryId": "battle_map",
              "mapCode": "gb0",
              "mapName": "고블린 숲",
              "characterIds": ["c1"],
              "characterNames": ["영웅"],
              "outcome": "VICTORY",
              "title": "승리",
              "turns": 3,
              "funds": 100,
              "experience": 50,
              "loots": [],
              "quest": null,
              "enemy": {"hpCurrent": 0, "hpMax": 100, "survivorsAlive": 0, "survivorsMax": 1, "totalDamage": 10, "turnCurrent": 3, "turnMax": 50},
              "ally": {"hpCurrent": 80, "hpMax": 100, "survivorsAlive": 1, "survivorsMax": 1, "totalDamage": 100, "turnCurrent": 3, "turnMax": 50},
              "rawLogUrl": null,
              "createdAt": "2026-07-13T00:00:00Z",
              "extraLogField": "ignored"
            }
        """.trimIndent()

        val log = mapper.readValue(logJson, BattleLogResponse::class.java)
        val html = mapper.readValue("""{"html":"<div>ok</div>","extraHtmlField":1}""", BattleLogHtmlResponse::class.java)

        assertFalse(log.hasArchivedHtml)
        assertEquals("NONE", log.detailArchiveStatus)
        assertEquals(BattleSideResponse(0, 100, 0, 1, 10, 3, 50), log.enemy)
        assertEquals(log, mapper.readValue(mapper.writeValueAsString(log), BattleLogResponse::class.java))
        assertEquals("SUMMARY", html.archiveStatus)
        assertEquals("RESPONSE", html.kind)
        assertEquals(html, mapper.readValue(mapper.writeValueAsString(html), BattleLogHtmlResponse::class.java))
    }

    @Test
    fun `AutomationWakeupEvent와 ErrorResponse는 라운드트립과 알 수 없는 필드 무시를 보장한다`() {
        val eventJson = """
            {
              "eventId": "evt-1",
              "accountId": 7,
              "reason": "DUE",
              "createdAt": "2026-07-13T00:00:00Z",
              "futureTraceId": "trace-1"
            }
        """.trimIndent()
        val event = mapper.readValue(eventJson, AutomationWakeupEvent::class.java)
        assertEquals(event, mapper.readValue(mapper.writeValueAsString(event), AutomationWakeupEvent::class.java))

        val error = ErrorResponse(
            code = "AUTH_REQUIRED",
            message = "인증이 필요합니다.",
            timestamp = Instant.parse("2026-07-13T00:00:00Z"),
        )
        val serializedError = mapper.writeValueAsString(error)
        assertFalse(serializedError.contains("details"))
        val decodedError = mapper.readValue(
            """{"code":"AUTH_REQUIRED","message":"인증이 필요합니다.","timestamp":"2026-07-13T00:00:00Z","extra":"ignored"}""",
            ErrorResponse::class.java,
        )
        assertEquals(error, decodedError)
    }
}
