package app.spammy.hof.automation.service

import app.spammy.hof.automation.entity.PresetSelectionMode
import java.time.LocalDate
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotEquals
import kotlin.test.assertNull
import tools.jackson.module.kotlin.jacksonObjectMapper
import app.spammy.hof.battle.dto.RunBattleRequest
import app.spammy.hof.account.entity.HofAccountEntity
import app.spammy.hof.automation.entity.*
import java.time.Instant
import tools.jackson.databind.SerializationFeature
import tools.jackson.module.kotlin.jacksonMapperBuilder

class StoredTypedAutomationActionCodecTest {
    private val codec = StoredTypedAutomationActionCodec(jacksonObjectMapper())

    @Test
    fun `preserves five member colosseum team and rejects invalid teams`() {
        val team = (1..5).map { "fighter-$it" }
        val action = StoredTypedAutomationAction(12, "colosseum", StoredTypedActionPayload.Colosseum(team))
        assertEquals(action, codec.decode(codec.encode(action).json))
        for (invalid in listOf(team.take(4), team + "fighter-6", List(5) { "fighter-1" }, team.dropLast(1) + "unknown")) {
            assertFailsWith<IllegalArgumentException> { codec.encode(action.copy(payload = StoredTypedActionPayload.Colosseum(invalid))) }
        }
    }

    @Test
    fun `round trips the current battle action format with stable fingerprint`() {
        val action = StoredTypedAutomationAction(
            entryId = 12,
            executionIdentity = "execution-1",
            payload = StoredTypedActionPayload.BattleMap(
                LocalDate.parse("2026-07-16"), "battle_map", "gb0", PresetSelectionMode.PRIMARY, 44, 3,
                RunBattleRequest("battle_map", "gb0", listOf("c1"), listOf(app.spammy.hof.battle.dto.BattlePatternLoadRequest("c1", 2)), 3),
            ),
        )
        val encoded = codec.encode(action)
        assertEquals(action, codec.decode(encoded.json))
        assertEquals(encoded.fingerprint, codec.encode(action).fingerprint)
        assertEquals(64, encoded.fingerprint.length)
        val changed = action.copy(payload = (action.payload as StoredTypedActionPayload.BattleMap).copy(
            battleRequest = RunBattleRequest("battle_map", "gb0", listOf("c2"), listOf(app.spammy.hof.battle.dto.BattlePatternLoadRequest("c2", 4)), 3),
        ))
        assertNotEquals(encoded.fingerprint, codec.encode(changed).fingerprint)
    }

    @Test
    fun `round trips a triple quest battle action`() {
        val action = StoredTypedAutomationAction(
            entryId = 12,
            executionIdentity = "quest-battle-3",
            payload = StoredTypedActionPayload.QuestBattle(
                "quest", "1", "mission", app.spammy.hof.quest.model.QuestMissionType.MONSTER_KILL,
                "battle_map", "gb0", PresetSelectionMode.PRIMARY, 44, 3,
                RunBattleRequest(
                    "battle_map", "gb0", listOf("c1"),
                    listOf(app.spammy.hof.battle.dto.BattlePatternLoadRequest("c1", 2)), 3,
                ),
                observedCurrent = 0,
                observedRequired = 5,
            ),
        )

        assertEquals(action, codec.decode(codec.encode(action).json))
    }

    @Test
    fun `rejects a quest battle action with an unsupported battle count`() {
        val action = StoredTypedAutomationAction(
            entryId = 12,
            executionIdentity = "quest-battle-2",
            payload = StoredTypedActionPayload.QuestBattle(
                "quest", "1", "mission", app.spammy.hof.quest.model.QuestMissionType.MONSTER_KILL,
                "battle_map", "gb0", PresetSelectionMode.PRIMARY, 44, 2,
                RunBattleRequest(
                    "battle_map", "gb0", listOf("c1"),
                    listOf(app.spammy.hof.battle.dto.BattlePatternLoadRequest("c1", 2)), 2,
                ),
            ),
        )

        assertFailsWith<IllegalArgumentException> { codec.encode(action) }
    }

    @Test
    fun `current payloads without display decode with null display`() {
        val jsonWithoutDisplay = """{"entryId":12,"executionIdentity":"execution","payload":{"kind":"QUEST_CLAIM","questKey":"quest","actionNo":"claim"}}"""

        val decoded = codec.decode(jsonWithoutDisplay)

        assertNull((decoded.payload as StoredTypedActionPayload.QuestClaim).display)
    }

    @Test
    fun `legacy quest and fishing payloads decode without the new suppression epoch fields`() {
        val questJson = """{"entryId":12,"executionIdentity":"legacy-quest","payload":{"kind":"QUEST_CLAIM","questKey":"quest","actionNo":"claim"}}"""
        val fishingJson = """{"entryId":15,"executionIdentity":"legacy-fishing","payload":{"kind":"FISHING_TOWN","action":"START","observedPrimaryAction":"START","observedRemainingCasts":5}}"""

        val quest = codec.decode(questJson).payload as StoredTypedActionPayload.QuestClaim
        val fishing = codec.decode(fishingJson).payload as StoredTypedActionPayload.FishingTown

        assertNull(quest.questCycle)
        assertNull(fishing.progressDate)
    }

    @Test
    fun `legacy raid cycle abort defaults to a closed reason`() {
        val json = """{"entryId":12,"executionIdentity":"raid-abort","payload":{"kind":"RAID_CYCLE_ABORT","raidId":"RaidGoblin"}}"""

        val decoded = codec.decode(json)

        val payload = decoded.payload as StoredTypedActionPayload.RaidCycleAbort
        assertEquals(RaidCycleAbortReason.CLOSED, payload.reason)
    }

    @Test
    fun `legacy raid battle payload without pre-submit evidence defaults to not runnable`() {
        val json = """{"entryId":12,"executionIdentity":"legacy-raid-battle","payload":{"kind":"BATTLE_MAP","progressDate":"2026-07-16","categoryId":"raid","mapCode":"raid001","presetMode":"PRIMARY","presetId":44,"battleCount":1,"battleRequest":{"categoryId":"raid","mapCode":"raid001","characterIds":["c1"],"patternLoads":[{"characterId":"c1","slot":2}],"battleCount":1},"source":"RAID_AUTOMATION","sourceTargetKey":"RaidGoblin"}}"""

        val payload = codec.decode(json).payload as StoredTypedActionPayload.BattleMap

        assertEquals(false, payload.raidSubmittedFromRunnable)
        assertNull(payload.recoveryChainId)
        assertEquals(0, payload.raidRetransmissionCount)
    }

    @Test
    fun `raid retransmission payload preserves its recovery link`() {
        val request = RunBattleRequest(
            "raid", "raid001", listOf("c1"),
            listOf(app.spammy.hof.battle.dto.BattlePatternLoadRequest("c1", 2)), 1,
        )
        val action = StoredTypedAutomationAction(
            12,
            "raid-retry-3",
            StoredTypedActionPayload.BattleMap(
                LocalDate.parse("2026-07-16"), "raid", "raid001", PresetSelectionMode.PRIMARY, 44, 1,
                request,
                source = BattleAutomationActionSource.RAID_AUTOMATION,
                sourceTargetKey = "RaidGoblin",
                recoveryChainId = "chain-1",
                raidRetransmissionCount = 3,
                raidSubmittedFromRunnable = true,
            ),
        )

        assertEquals(action, codec.decode(codec.encode(action).json))
    }

    @Test
    fun `all current payload kinds remain decodable when display is absent`() {
        val request = RunBattleRequest(
            "battle_map", "gb0", listOf("c1"),
            listOf(app.spammy.hof.battle.dto.BattlePatternLoadRequest("c1", 2)), 1,
        )
        val payloads = listOf<StoredTypedActionPayload>(
            StoredTypedActionPayload.QuestClaim("quest", "claim"),
            StoredTypedActionPayload.QuestAccept("quest", "accept"),
            StoredTypedActionPayload.QuestBattle(
                "quest", "1", "mission", app.spammy.hof.quest.model.QuestMissionType.MONSTER_KILL,
                "battle_map", "gb0", PresetSelectionMode.PRIMARY, 44, 1, request,
            ),
            StoredTypedActionPayload.BattleMap(
                LocalDate.parse("2026-07-16"), "battle_map", "gb0", PresetSelectionMode.PRIMARY, 44, 1, request,
            ),
            StoredTypedActionPayload.AdventureMap(
                "battle_map", "gb0", PresetSelectionMode.PRIMARY, 44, 1, 55, request,
            ),
        )

        payloads.forEachIndexed { index, payload ->
            val encoded = codec.encode(StoredTypedAutomationAction(12, "execution-$index", payload))
            val jsonWithoutDisplay = encoded.json.replace(Regex(",?\\\"display\\\":null"), "")
            assertNull(codec.decode(jsonWithoutDisplay).payload.display)
        }
    }

    @Test
    fun `round trips quest and battle display snapshots`() {
        val questDisplay = StoredActionDisplay(
            questName = "초보자 임무",
            missionLabel = "몬스터 처치 · 슬라임",
            missionCurrent = 2,
            missionRequired = 5,
            mapName = "푸른 초원",
        )
        val claim = StoredTypedAutomationAction(
            12, "claim-display", StoredTypedActionPayload.QuestClaim("quest", "claim", questDisplay),
        )
        val request = RunBattleRequest(
            "battle_map", "gb0", listOf("c1"),
            listOf(app.spammy.hof.battle.dto.BattlePatternLoadRequest("c1", 2)), 1,
        )
        val battle = StoredTypedAutomationAction(
            13, "battle-display", StoredTypedActionPayload.BattleMap(
                LocalDate.parse("2026-07-16"), "battle_map", "gb0", PresetSelectionMode.PRIMARY, 44, 1, request,
                StoredActionDisplay(mapName = "푸른 초원"),
            ),
        )

        assertEquals(questDisplay, (codec.decode(codec.encode(claim).json).payload as StoredTypedActionPayload.QuestClaim).display)
        assertEquals("푸른 초원", (codec.decode(codec.encode(battle).json).payload as StoredTypedActionPayload.BattleMap).display?.mapName)
    }

    @Test
    fun `rejects payloads outside the current stored action format`() {
        assertFailsWith<Exception> { codec.decode("{}") }
    }

    @Test
    fun `verifies original payload bytes even when verifier serialization settings differ`() {
        val action = StoredTypedAutomationAction(12, "execution", StoredTypedActionPayload.QuestClaim("quest", "claim"))
        val encoded = codec.encode(action)
        val account = HofAccountEntity(7, "login", "encrypted", Instant.EPOCH)
        val entry = AutomationEntryEntity(12, account, AutomationType.QUEST, 0, true, Instant.EPOCH, Instant.EPOCH)
        val row = TypedAutomationActionRunEntity(
            1, account, entry, action.executionIdentity, "QUEST_CLAIM",
            encoded.json, encoded.fingerprint,
            TypedAutomationActionStatus.PREPARED, leaseToken = "token", createdAt = Instant.EPOCH, updatedAt = Instant.EPOCH,
        )
        val alternateMapper = jacksonMapperBuilder().enable(SerializationFeature.INDENT_OUTPUT).build()
        assertNotEquals(encoded.json, alternateMapper.writeValueAsString(action))

        assertEquals(action, StoredTypedAutomationActionCodec(alternateMapper).verifyPersisted(row, 7))
    }

    @Test
    fun `ignores unknown future json fields at envelope payload and display levels`() {
        val jsonWithUnknownFields = """
            {
              "entryId": 12,
              "executionIdentity": "future-quest-claim",
              "futureTopLevelField": "ignored",
              "payload": {
                "kind": "QUEST_CLAIM",
                "questKey": "quest-1",
                "actionNo": "claim-1",
                "futurePayloadField": 999,
                "display": {
                  "questName": "초보자 임무",
                  "futureDisplayField": true
                }
              }
            }
        """.trimIndent()

        val decoded = codec.decode(jsonWithUnknownFields)
        val payload = decoded.payload as StoredTypedActionPayload.QuestClaim

        assertEquals(12L, decoded.entryId)
        assertEquals("future-quest-claim", decoded.executionIdentity)
        assertEquals("quest-1", payload.questKey)
        assertEquals("claim-1", payload.actionNo)
        assertEquals("초보자 임무", payload.display?.questName)
        assertNull(payload.display?.mapName)
    }

    @Test
    fun `decodes battle and adventure payloads with omitted optional fields and unknown fields`() {
        val battleJson = """
            {
              "entryId": 20,
              "executionIdentity": "legacy-battle",
              "payload": {
                "kind": "BATTLE_MAP",
                "progressDate": "2026-07-16",
                "categoryId": "battle_map",
                "mapCode": "gb0",
                "presetMode": "PRIMARY",
                "presetId": 44,
                "battleCount": 1,
                "battleRequest": {
                  "categoryId": "battle_map",
                  "mapCode": "gb0",
                  "characterIds": ["c1"],
                  "patternLoads": [{"characterId": "c1", "slot": 1}],
                  "futureBattleReqField": "ok"
                },
                "futureBattlePayloadField": ["a", "b"]
              }
            }
        """.trimIndent()
        val adventureJson = """
            {
              "entryId": 21,
              "executionIdentity": "legacy-adventure",
              "payload": {
                "kind": "ADVENTURE_MAP",
                "categoryId": "adventure_map",
                "mapCode": "adv-1",
                "presetMode": "PRIMARY",
                "presetId": 45,
                "battleCount": 1,
                "settingIdentity": 55,
                "battleRequest": {
                  "categoryId": "adventure_map",
                  "mapCode": "adv-1",
                  "characterIds": ["c1"],
                  "patternLoads": [{"characterId": "c1", "slot": 2}]
                },
                "futureAdventureField": 123
              }
            }
        """.trimIndent()

        val battle = codec.decode(battleJson).payload as StoredTypedActionPayload.BattleMap
        val adventure = codec.decode(adventureJson).payload as StoredTypedActionPayload.AdventureMap

        assertNull(battle.display)
        assertEquals(BattleAutomationActionSource.BATTLE_MAP_AUTOMATION, battle.source)
        assertEquals(0, battle.raidRetransmissionCount)
        assertEquals(false, battle.raidSubmittedFromRunnable)
        assertEquals(1, battle.battleRequest.battleCount)
        assertEquals(false, battle.battleRequest.multi)

        assertNull(adventure.display)
        assertNull(adventure.observedCooldownUntil)
        assertNull(adventure.observedAttemptRemaining)
        assertNull(adventure.observedWinRemaining)
        assertNull(adventure.observedAvailableCount)
    }
}
