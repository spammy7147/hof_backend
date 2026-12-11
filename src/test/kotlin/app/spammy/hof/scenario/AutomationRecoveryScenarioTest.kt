package app.spammy.hof.scenario

import app.spammy.hof.account.entity.HofAccountEntity
import app.spammy.hof.account.entity.HofCookieEntity
import app.spammy.hof.account.repository.AccountQueryRepository
import app.spammy.hof.auth.dto.AuthClientType
import app.spammy.hof.auth.service.RefreshTokenService
import app.spammy.hof.automation.dto.*
import app.spammy.hof.automation.entity.AdventureDailyRefreshEntity
import app.spammy.hof.automation.entity.AutomationEntryEntity
import app.spammy.hof.automation.entity.AutomationType
import app.spammy.hof.automation.entity.AutomationWaitReason
import app.spammy.hof.automation.entity.BattleAutomationDailyProgressEntity
import app.spammy.hof.automation.entity.PresetSelectionMode
import app.spammy.hof.automation.entity.TypedAutomationLifecycle
import app.spammy.hof.automation.entity.TypedAutomationRuntimeStateEntity
import app.spammy.hof.automation.history.AutomationDecisionJournal
import app.spammy.hof.automation.history.AutomationHistoryEventKind
import app.spammy.hof.automation.history.AutomationHistoryQuery
import app.spammy.hof.automation.kafka.AutomationWakeupConsumer
import app.spammy.hof.automation.kafka.KafkaAutomationWakeupAdapter
import app.spammy.hof.automation.lease.AccountAutomationLeaseService
import app.spammy.hof.automation.outbox.AutomationConsumedEventService
import app.spammy.hof.automation.outbox.AutomationOutboxEntity
import app.spammy.hof.automation.outbox.AutomationOutboxPublisher
import app.spammy.hof.automation.outbox.AutomationOutboxQueryRepository
import app.spammy.hof.automation.outbox.AutomationOutboxService
import app.spammy.hof.automation.outbox.AutomationOutboxTransport
import app.spammy.hof.automation.port.AutomationWakeupPort
import app.spammy.hof.automation.recovery.AutomationRecoveryDueAccountQuery
import app.spammy.hof.automation.recovery.AutomationRecoveryScheduler
import app.spammy.hof.automation.repository.TypedAutomationQueryRepository
import app.spammy.hof.automation.service.AutomationBattleSubmission
import app.spammy.hof.automation.service.AutomationPresetService
import app.spammy.hof.automation.service.AutomationStopReason
import app.spammy.hof.automation.service.BattleAutomationActionSource
import app.spammy.hof.automation.service.BattleMapAutomationAction
import app.spammy.hof.automation.service.BattleOutcomeReconciler
import app.spammy.hof.automation.service.BattleOutcomeReconciliation
import app.spammy.hof.automation.service.HofSessionRecoveryExecutor
import app.spammy.hof.automation.service.UnifiedAutomationRunner
import app.spammy.hof.automation.service.UnifiedAutomationService
import app.spammy.hof.battle.dto.BattleResultResponse
import app.spammy.hof.battle.dto.RunBattleRequest
import app.spammy.hof.battle.entity.AccountBattleMapStateEntity
import app.spammy.hof.battle.entity.BattleMapEntity
import app.spammy.hof.battle.model.BattleMapKeyMode
import app.spammy.hof.battle.service.BattleRunService
import app.spammy.hof.character.entity.CharacterEntity
import app.spammy.hof.common.time.TimeProvider
import app.spammy.hof.external.client.HofGateway
import app.spammy.hof.external.model.HofHttpMethod
import app.spammy.hof.external.model.HofHttpResponse
import app.spammy.hof.external.model.HofRequest
import app.spammy.hof.status.entity.HofStatusSnapshotEntity
import jakarta.persistence.EntityManager
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.boot.test.context.TestConfiguration
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Primary
import org.springframework.test.context.ActiveProfiles
import org.springframework.transaction.PlatformTransactionManager
import org.springframework.transaction.support.TransactionTemplate
import tools.jackson.databind.ObjectMapper

@SpringBootTest(properties = ["hof.automation-convergence.mode=ACTIVE"])
@ActiveProfiles("test")
class AutomationRecoveryScenarioTest {
    @Autowired private lateinit var entities: EntityManager
    @Autowired private lateinit var transactions: PlatformTransactionManager
    @Autowired private lateinit var refreshTokens: RefreshTokenService
    @Autowired private lateinit var dueAccounts: AutomationRecoveryDueAccountQuery
    @Autowired private lateinit var wakeups: AutomationWakeupPort
    @Autowired private lateinit var publisher: AutomationOutboxPublisher
    @Autowired private lateinit var outbox: AutomationOutboxQueryRepository
    @Autowired private lateinit var journal: AutomationDecisionJournal
    @Autowired private lateinit var clock: ScenarioClock
    @Autowired private lateinit var fishing: FishingGateway
    @Autowired private lateinit var unifiedAutomationService: UnifiedAutomationService
    @Autowired private lateinit var presetService: AutomationPresetService
    @Autowired private lateinit var accountQueries: AccountQueryRepository
    @Autowired private lateinit var typedQueries: TypedAutomationQueryRepository
    @Autowired private lateinit var battleRunService: BattleRunService
    @Autowired private lateinit var sessionRecovery: HofSessionRecoveryExecutor

    @Test
    fun `시작 복구가 중단된 계정을 깨워 낚시를 한 번 마치고 후속 판단을 실행한다`() {
        val accountId = prepareInterruptedAccount()
        try {
            AutomationRecoveryScheduler(dueAccounts, wakeups, clock).recoverOnStartup()
            publisher.publishBatch()

            val firstCycle = journal.page(accountId, AutomationHistoryQuery()).cycles.single()
            val successes = firstCycle.events.filter { it.kind == AutomationHistoryEventKind.ACTION_SUCCEEDED }
            assertEquals(listOf("FISHING_START_APPLIED", "FISHING_CATCH_APPLIED"), successes.map { it.reasonCode })
            assertEquals(listOf("FStart", "FCatch"), fishing.actions(accountId))

            val pending = outbox.findUnpublished(clock.now().plusSeconds(30), topics = setOf(AutomationOutboxService.WAKEUP_TOPIC))
            val nextWakeAt = pending.filter { it.account.id == accountId }.minOfOrNull { it.availableAt }
            clock.current = maxOf(clock.now(), assertNotNull(nextWakeAt, "낚시 완료 후 다음 판단이 예약되어야 한다"))
            publisher.publishBatch()
            assertTrue(journal.page(accountId, AutomationHistoryQuery()).cycles.any { it.id > firstCycle.id })
            assertEquals(listOf("FStart", "FCatch"), fishing.actions(accountId))
        } finally {
            unifiedAutomationService.stopTyped(accountId)
        }
    }

    @Test
    fun `통합 자동화 조회는 전투맵 일일 진행량을 해당 묶음에 설정된 맵으로만 한정하고 전체 하위 설정을 조립한다`() {
        val accountId = prepareBatchAggregateAccount("scenario-batch-aggregate")
        val aggregate = unifiedAutomationService.getTyped(accountId)

        val battleGroups = aggregate.entries.filter { it.type == AutomationType.BATTLE_MAP }
        assertEquals(2, battleGroups.size)
        assertEquals(listOf("bm1" to 3), battleGroups[0].battleMapProgress.map { it.mapCode to it.successfulRuns })
        assertEquals(listOf("bm2" to 5), battleGroups[1].battleMapProgress.map { it.mapCode to it.successfulRuns })

        val advGroups = aggregate.entries.filter { it.type == AutomationType.ADVENTURE_MAP }
        assertEquals(listOf("모험맵1"), advGroups[0].adventureMaps.map { it.displayName })
        assertEquals(listOf("모험맵2"), advGroups[1].adventureMaps.map { it.displayName })
        assertEquals(listOf("유니온맵1"), aggregate.entries.single { it.type == AutomationType.UNION }.unionMaps.map { it.displayName })
        assertEquals(listOf("낚시전투맵1"), aggregate.entries.single { it.type == AutomationType.FISHING }.fishingMaps.map { it.displayName })
        assertEquals(listOf("raid-1"), aggregate.entries.single { it.type == AutomationType.RAID }.raidTargets.map { it.raidId })
    }

    @Test
    fun `프리셋 교체 적용은 단일 깨우기를 사용하고 적용 프리셋 삭제와 sourceEntryId 없는 활성 전환을 일관되게 처리한다`() {
        val accountId = prepareBatchAggregateAccount("scenario-preset-apply")
        val initial = unifiedAutomationService.getTyped(accountId)
        val battleGroup1 = initial.entries.filter { it.type == AutomationType.BATTLE_MAP }[0]
        val battleGroup2 = initial.entries.filter { it.type == AutomationType.BATTLE_MAP }[1]

        // 두 전투맵 묶음의 맵을 서로 교체하고 순서를 바꾼 프리셋을 저장·적용한다.
        val swappedSettings = AutomationPresetSettings(
            entries = listOf(
                AutomationPresetEntry(
                    sourceEntryId = battleGroup2.id,
                    type = AutomationType.BATTLE_MAP,
                    enabled = true,
                    displayName = "교체묶음1",
                    battleMaps = listOf(BattleMapSettingResponse("battle_map", "bm1", 4, PresetSelectionMode.PRIMARY, null, 0)),
                ),
                AutomationPresetEntry(
                    sourceEntryId = battleGroup1.id,
                    type = AutomationType.BATTLE_MAP,
                    enabled = true,
                    displayName = "교체묶음2",
                    battleMaps = listOf(BattleMapSettingResponse("battle_map", "bm2", 6, PresetSelectionMode.PRIMARY, null, 0)),
                ),
                AutomationPresetEntry(
                    sourceEntryId = 0,
                    type = AutomationType.COLOSSEUM,
                    enabled = false,
                ),
            ),
        )
        val savedPreset = presetService.save(accountId, SaveAutomationPresetRequest("교체 프리셋", swappedSettings))
        val applied = presetService.applyWithDetail(accountId, savedPreset.id, savedPreset.revision)
        assertEquals(
            listOf(AutomationType.BATTLE_MAP, AutomationType.BATTLE_MAP, AutomationType.COLOSSEUM),
            applied.automation.entries.map { it.type },
        )
        assertEquals(listOf("bm1"), applied.automation.entries[0].battleMaps.map { it.mapCode })
        assertEquals(listOf("bm2"), applied.automation.entries[1].battleMaps.map { it.mapCode })
        assertEquals(savedPreset.id, accountQueries.findById(accountId)?.appliedAutomationPresetId)

        // 적용 중이던 프리셋을 삭제하면 계정의 appliedAutomationPresetId도 null로 정리된다.
        presetService.delete(accountId, savedPreset.id)
        assertNull(accountQueries.findById(accountId)?.appliedAutomationPresetId)
        assertNull(presetService.getApplied(accountId))

        // 실행 중(RUNNING) 상태에서 sourceEntryId=0이고 enabled만 바뀐 프리셋은 live toggle-only 적용이 성공하고 깨우기를 1회만 등록한다.
        TransactionTemplate(transactions).executeWithoutResult {
            val account = entities.find(HofAccountEntity::class.java, accountId)
            val now = clock.now()
            entities.persist(TypedAutomationRuntimeStateEntity(
                accountId = accountId, account = account, lifecycleStatus = TypedAutomationLifecycle.RUNNING,
                nextAttemptAt = now.plusSeconds(30), waitReason = AutomationWaitReason.LOOP_INTERVAL,
                createdAt = now, updatedAt = now,
            ))
        }
        val toggleOnlySettings = AutomationPresetSettings(
            entries = applied.automation.entries.map { entry ->
                AutomationPresetEntry(
                    sourceEntryId = 0,
                    type = entry.type,
                    enabled = when (entry.type) {
                        AutomationType.COLOSSEUM -> true
                        else -> !entry.enabled
                    },
                    displayName = entry.displayName,
                    minimumRemainingTime = entry.minimumRemainingTime,
                    battleMaps = entry.battleMaps,
                )
            },
        )
        val togglePreset = presetService.save(accountId, SaveAutomationPresetRequest("활성 전환 프리셋", toggleOnlySettings))
        val beforeWakes = outbox.findUnpublished(clock.now().plusSeconds(60), topics = setOf(AutomationOutboxService.WAKEUP_TOPIC))
            .count { it.account.id == accountId }
        val toggled = presetService.applyWithDetail(accountId, togglePreset.id, togglePreset.revision)
        assertEquals(listOf(false, false, true), toggled.automation.entries.map { it.enabled })
        val afterWakes = outbox.findUnpublished(clock.now().plusSeconds(60), topics = setOf(AutomationOutboxService.WAKEUP_TOPIC))
            .count { it.account.id == accountId }
        assertEquals(beforeWakes + 1, afterWakes, "여러 항목이 전환되어도 SETTINGS_UPDATED 깨우기는 1회만 등록되어야 한다")
        unifiedAutomationService.stopTyped(accountId)
    }

    @Test
    fun `설정 변경 깨우기는 활성 오류와 연결·캡차 백오프를 보존하고 실행 중 유휴 대기는 즉시 새 판단을 소비한다`() {
        val accountId = prepareSettingsWakeAccount("scenario-settings-wake")
        val now = clock.now()
        val backoffAt = now.plusSeconds(120)

        // 1) HOF_CONNECTION 백오프 중 비활성/무관한 설정을 수정해도 백오프·오류·경고를 지우지 않고 깨우기를 추가하지 않는다.
        TransactionTemplate(transactions).executeWithoutResult {
            val runtime = requireNotNull(typedQueries.lockRuntimeState(accountId))
            runtime.lifecycleStatus = TypedAutomationLifecycle.RUNNING
            runtime.nextAttemptAt = backoffAt
            runtime.waitReason = AutomationWaitReason.HOF_CONNECTION
            runtime.lastError = "HOF 503 일시 장애"
            runtime.warningText = "기존 경고"
            runtime.stopReason = AutomationStopReason.NETWORK.name
        }
        val wakesBeforeBackoffEdit = unpublishedWakeCount(accountId)
        unifiedAutomationService.updateColosseum(accountId, UpdateColosseumAutomationRequest(enabled = false))
        val afterConnectionEdit = requireNotNull(typedQueries.findRuntimeState(accountId))
        assertEquals(backoffAt, afterConnectionEdit.nextAttemptAt)
        assertEquals(AutomationWaitReason.HOF_CONNECTION, afterConnectionEdit.waitReason)
        assertEquals("HOF 503 일시 장애", afterConnectionEdit.lastError)
        assertEquals("기존 경고", afterConnectionEdit.warningText)
        assertEquals(wakesBeforeBackoffEdit, unpublishedWakeCount(accountId))

        // 2) CAPTCHA 백오프 중에도 백오프와 오류를 보존한다.
        TransactionTemplate(transactions).executeWithoutResult {
            val runtime = requireNotNull(typedQueries.lockRuntimeState(accountId))
            runtime.nextAttemptAt = backoffAt
            runtime.waitReason = AutomationWaitReason.SCHEDULED
            runtime.stopReason = AutomationStopReason.CAPTCHA.name
            runtime.lastError = "캡차 대기"
        }
        unifiedAutomationService.updateColosseum(accountId, UpdateColosseumAutomationRequest(enabled = false))
        val afterCaptchaEdit = requireNotNull(typedQueries.findRuntimeState(accountId))
        assertEquals(backoffAt, afterCaptchaEdit.nextAttemptAt)
        assertEquals(AutomationWaitReason.SCHEDULED, afterCaptchaEdit.waitReason)
        assertEquals("캡차 대기", afterCaptchaEdit.lastError)
        assertEquals(wakesBeforeBackoffEdit, unpublishedWakeCount(accountId))

        // 3) RUNNING 유휴 대기(LOOP_INTERVAL) 중 설정 변경은 기존 경고를 지우지 않되 유휴 대기를 해제하고 즉시 새 판단을 소비한다.
        try {
            TransactionTemplate(transactions).executeWithoutResult {
                val runtime = requireNotNull(typedQueries.lockRuntimeState(accountId))
                runtime.nextAttemptAt = now.plusSeconds(30)
                runtime.waitReason = AutomationWaitReason.LOOP_INTERVAL
                runtime.stopReason = null
                runtime.lastError = null
                runtime.warningText = "보존할 경고"
            }
            unifiedAutomationService.updateColosseum(accountId, UpdateColosseumAutomationRequest(enabled = false))
            val afterIdleEdit = requireNotNull(typedQueries.findRuntimeState(accountId))
            assertNull(afterIdleEdit.nextAttemptAt)
            assertNull(afterIdleEdit.waitReason)
            assertEquals("보존할 경고", afterIdleEdit.warningText)
            assertEquals(wakesBeforeBackoffEdit + 1, unpublishedWakeCount(accountId))

            // 실제 wakeup outbox 소비 경로를 통해 후속 판단(낚시 실행)이 도달하는지 검증한다.
            publisher.publishBatch()
            assertEquals(listOf("FStart", "FCatch"), fishing.actions(accountId))
        } finally {
            unifiedAutomationService.stopTyped(accountId)
        }
    }

    @Test
    fun `자동화 전투 결과 재확인 날짜는 서버 기본 시간대가 아니라 TimeProvider 기반 한국 날짜를 사용한다`() {
        val originalClock = clock.current
        try {
            // 2026-12-11T15:30:00Z == 2026-12-12 00:30:00 Asia/Seoul (UTC와 KST 날짜가 다른 구간)
            clock.current = Instant.parse("2026-12-11T15:30:00Z")
            val accountId = prepareUnknownBattleAccount("scenario-kst-date")
            var observedDate: LocalDate? = null
            val capturingReconciler = object : BattleOutcomeReconciler {
                override fun reloadRecentAuthoritativeEvidence(action: BattleMapAutomationAction): BattleOutcomeReconciliation {
                    observedDate = action.progressDate
                    return BattleOutcomeReconciliation.Unproven("fixture")
                }
            }
            val submission = AutomationBattleSubmission(battleRunService, sessionRecovery, capturingReconciler, clock)
            runCatching {
                submission.submit(
                    accountId = accountId,
                    executionIdentity = "kst-date-exec-1",
                    request = RunBattleRequest(categoryId = "battle_map", mapCode = "kst_unknown", characterIds = listOf("101")),
                    source = BattleAutomationActionSource.BATTLE_MAP_AUTOMATION,
                )
            }
            assertEquals(LocalDate.of(2026, 12, 12), observedDate)
        } finally {
            clock.current = originalClock
        }
    }

    private fun unpublishedWakeCount(accountId: Long): Int =
        outbox.findUnpublished(clock.now().plusSeconds(300), topics = setOf(AutomationOutboxService.WAKEUP_TOPIC))
            .count { it.account.id == accountId }

    private fun prepareBatchAggregateAccount(loginId: String): Long = requireNotNull(TransactionTemplate(transactions).execute {
        val now = clock.now()
        val kstToday = now.atZone(ZoneId.of("Asia/Seoul")).toLocalDate()
        val account = HofAccountEntity(loginId = loginId, encryptedPassword = "fixture", createdAt = now)
        entities.persist(account)
        entities.flush()
        fun ensureMap(categoryId: String, mapCode: String, name: String) {
            val existing = entities.createQuery(
                "select m from BattleMapEntity m where m.categoryId = :c and m.mapCode = :m",
                BattleMapEntity::class.java,
            ).setParameter("c", categoryId).setParameter("m", mapCode).resultList.firstOrNull()
            if (existing == null) {
                entities.persist(BattleMapEntity(categoryId = categoryId, mapCode = mapCode, name = name, normalizedName = name, createdAt = now, updatedAt = now))
            }
        }
        ensureMap("battle_map", "bm1", "전투맵1")
        ensureMap("battle_map", "bm2", "전투맵2")
        ensureMap("battle_map", "bm3", "미설정전투맵")
        ensureMap("battle_map", "fm1", "낚시전투맵1")
        ensureMap("adventure_map", "am1", "모험맵1")
        ensureMap("adventure_map", "am2", "모험맵2")
        ensureMap("union", "um1", "유니온맵1")
        ensureMap("raid", "raid-1", "레이드1")
        entities.flush()

        entities.persist(BattleAutomationDailyProgressEntity(account = account, progressDate = kstToday, categoryId = "battle_map", mapCode = "bm1", source = TypedAutomationQueryRepository.BATTLE_MAP_AUTOMATION_SOURCE, successfulRuns = 3, updatedAt = now))
        entities.persist(BattleAutomationDailyProgressEntity(account = account, progressDate = kstToday, categoryId = "battle_map", mapCode = "bm2", source = TypedAutomationQueryRepository.BATTLE_MAP_AUTOMATION_SOURCE, successfulRuns = 5, updatedAt = now))
        entities.persist(BattleAutomationDailyProgressEntity(account = account, progressDate = kstToday, categoryId = "battle_map", mapCode = "bm3", source = TypedAutomationQueryRepository.BATTLE_MAP_AUTOMATION_SOURCE, successfulRuns = 7, updatedAt = now))
        account.id
    }).also { accountId ->
        val g1 = unifiedAutomationService.createEntry(accountId, CreateAutomationEntryRequest(AutomationType.BATTLE_MAP)).entries.last()
        unifiedAutomationService.updateBattleMapGroup(accountId, g1.id, UpdateBattleMapGroupRequest(
            g1.settingsRevision, "묶음1", true,
            listOf(BattleMapSettingRequest("battle_map", "bm1", 5, PresetSelectionMode.PRIMARY, null, 0)),
        ))
        val g2 = unifiedAutomationService.createEntry(accountId, CreateAutomationEntryRequest(AutomationType.BATTLE_MAP)).entries.last()
        unifiedAutomationService.updateBattleMapGroup(accountId, g2.id, UpdateBattleMapGroupRequest(
            g2.settingsRevision, "묶음2", true,
            listOf(BattleMapSettingRequest("battle_map", "bm2", 10, PresetSelectionMode.PRIMARY, null, 0)),
        ))
        val a1 = unifiedAutomationService.createEntry(accountId, CreateAutomationEntryRequest(AutomationType.ADVENTURE_MAP)).entries.last()
        unifiedAutomationService.updateAdventureMapGroup(accountId, a1.id, UpdateAdventureMapGroupRequest(
            a1.settingsRevision, "모험1", true,
            listOf(AdventureMapSettingRequest("adventure_map", "am1", PresetSelectionMode.PRIMARY, null, 0)),
        ))
        val a2 = unifiedAutomationService.createEntry(accountId, CreateAutomationEntryRequest(AutomationType.ADVENTURE_MAP)).entries.last()
        unifiedAutomationService.updateAdventureMapGroup(accountId, a2.id, UpdateAdventureMapGroupRequest(
            a2.settingsRevision, "모험2", true,
            listOf(AdventureMapSettingRequest("adventure_map", "am2", PresetSelectionMode.PRIMARY, null, 0)),
        ))
        unifiedAutomationService.createEntry(accountId, CreateAutomationEntryRequest(AutomationType.UNION))
        unifiedAutomationService.updateUnion(accountId, UpdateUnionAutomationRequest(
            true, listOf(UnionMapSettingRequest("union", "um1", PresetSelectionMode.PRIMARY, null, 0)),
        ))
        unifiedAutomationService.createEntry(accountId, CreateAutomationEntryRequest(AutomationType.FISHING))
        unifiedAutomationService.updateFishing(accountId, UpdateFishingAutomationRequest(
            true, listOf(FishingMapSettingRequest("battle_map", "fm1", PresetSelectionMode.PRIMARY, null, 0)),
        ))
        unifiedAutomationService.createEntry(accountId, CreateAutomationEntryRequest(AutomationType.RAID))
        unifiedAutomationService.updateRaid(accountId, UpdateRaidAutomationRequest(
            true, listOf(RaidTargetSettingRequest("raid-1", "레이드1", PresetSelectionMode.PRIMARY, null, 0)),
        ))
    }

    private fun prepareSettingsWakeAccount(loginId: String): Long = requireNotNull(TransactionTemplate(transactions).execute {
        val now = clock.now()
        val account = HofAccountEntity(loginId = loginId, encryptedPassword = "fixture", createdAt = now)
        entities.persist(account)
        entities.flush()
        refreshTokens.issue(account, AuthClientType.NATIVE.name)
        entities.persist(HofCookieEntity(account = account, name = "PHPSESSID", value = "fixture", updatedAt = now))
        entities.persist(HofStatusSnapshotEntity(account = account, playerName = "테스트", funds = 1, timeCurrent = 100,
            timeMax = 100, work = "", auction = "", observedAt = now))
        entities.persist(AdventureDailyRefreshEntity(account = account,
            refreshDate = LocalDate.ofInstant(now, ZoneId.of("Asia/Seoul")), refreshedAt = now))
        entities.persist(AutomationEntryEntity(account = account, type = AutomationType.FISHING,
            singletonTypeMarker = AutomationType.FISHING, priority = 0, enabled = true, createdAt = now, updatedAt = now))
        entities.persist(AutomationEntryEntity(account = account, type = AutomationType.COLOSSEUM,
            singletonTypeMarker = AutomationType.COLOSSEUM, priority = 1, enabled = false, createdAt = now, updatedAt = now))
        entities.persist(TypedAutomationRuntimeStateEntity(accountId = account.id, account = account,
            lifecycleStatus = TypedAutomationLifecycle.RUNNING, createdAt = now, updatedAt = now))
        account.id
    })

    private fun prepareUnknownBattleAccount(loginId: String): Long = requireNotNull(TransactionTemplate(transactions).execute {
        val now = clock.now()
        val account = HofAccountEntity(loginId = loginId, encryptedPassword = "fixture", createdAt = now)
        entities.persist(account)
        val map = BattleMapEntity(
            categoryId = "battle_map", mapCode = "kst_unknown", name = "KST맵", normalizedName = "kst맵",
            createdAt = now, updatedAt = now,
        )
        entities.persist(map)
        entities.persist(AccountBattleMapStateEntity(
            account = account, battleMap = map, keyMode = BattleMapKeyMode.NOT_REQUIRED, rawHref = "fixture", lastSeenAt = now,
        ))
        entities.persist(CharacterEntity(account = account, hofCharacterId = "101", name = "테스터", job = "전사", updatedAt = now))
        entities.persist(HofCookieEntity(account = account, name = "PHPSESSID", value = "fixture", updatedAt = now))
        account.id
    })

    private fun prepareInterruptedAccount(): Long = requireNotNull(TransactionTemplate(transactions).execute {
        val now = clock.now()
        val account = HofAccountEntity(loginId = "scenario-fishing", encryptedPassword = "fixture", createdAt = now)
        entities.persist(account)
        entities.flush()
        refreshTokens.issue(account, AuthClientType.NATIVE.name)
        entities.persist(HofCookieEntity(account = account, name = "PHPSESSID", value = "fixture", updatedAt = now))
        entities.persist(HofStatusSnapshotEntity(account = account, playerName = "테스트", funds = 1, timeCurrent = 100,
            timeMax = 100, work = "", auction = "", observedAt = now))
        entities.persist(AdventureDailyRefreshEntity(account = account,
            refreshDate = LocalDate.ofInstant(now, ZoneId.of("Asia/Seoul")), refreshedAt = now))
        entities.persist(AutomationEntryEntity(account = account, type = AutomationType.FISHING,
            singletonTypeMarker = AutomationType.FISHING, priority = 0, enabled = true, createdAt = now, updatedAt = now))
        entities.persist(TypedAutomationRuntimeStateEntity(accountId = account.id, account = account,
            lifecycleStatus = TypedAutomationLifecycle.RUNNING, leaseToken = "previous-worker",
            leaseUntil = now.minusSeconds(1), nextAttemptAt = now.minusSeconds(1), createdAt = now, updatedAt = now))
        account.id
    })

    class ScenarioClock(var current: Instant = Instant.parse("2026-09-04T00:00:00Z")) : TimeProvider {
        override fun now(): Instant = current
    }

    class FishingGateway : HofGateway {
        private val actionsByAccount = java.util.concurrent.ConcurrentHashMap<Long, MutableList<String>>()

        fun actions(accountId: Long): List<String> = actionsByAccount[accountId]?.toList().orEmpty()

        override fun execute(accountId: Long, request: HofRequest, cookies: Map<String, String>): HofHttpResponse {
            val accountActions = actionsByAccount.computeIfAbsent(accountId) { java.util.Collections.synchronizedList(mutableListOf()) }
            val body = when {
                request.method == HofHttpMethod.POST && request.url.endsWith("?menu=fishing") -> {
                    val action = request.formFields.keys.single { it == "FStart" || it == "FCatch" }
                    accountActions += action
                    fixture(if (action == "FStart") "waiting" else "caught")
                }
                request.method == HofHttpMethod.GET && request.url.endsWith("?menu=fishing") ->
                    if ("FCatch" in accountActions) fixture("reset").replace("18회", "0회") else fixture("reset")
                request.method == HofHttpMethod.GET && request.url.endsWith("?hunt") ->
                    """<div id="contents"><div id="mapgroup1"><a href="index.php?common=0001">일반 맵</a></div></div>
                       <div id="foot"><h5>Copy Right fixture</h5><h6>H.O.F Korean Ver fixture</h6><img src="image/zerohof.gif"></div>"""
                request.method == HofHttpMethod.POST && "monster_battle" in request.formFields ->
                    """<div>결과 미확정 응답</div>"""
                else -> error("예상하지 않은 낚시 시나리오 요청: ${request.method} ${request.url}")
            }
            val header = """<table id="menu2"><tr><td>《테스트》테스트</td><td>Funds : $ 1<br>Work : Nothing</td>
                <td>Time : 100/100<br>Auction : Nothing</td></tr></table>"""
            return HofHttpResponse(200, request.url, header + body, emptyMap())
        }

        private fun fixture(name: String) = requireNotNull(javaClass.getResource("/fixtures/town/fishing/$name.html")).readText()
    }

    @TestConfiguration(proxyBeanMethods = false)
    class Config {
        @Bean @Primary fun scenarioClock() = ScenarioClock()
        @Bean @Primary fun fishingGateway() = FishingGateway()
        @Bean @Primary
        fun durableWakeups(outbox: AutomationOutboxService): AutomationWakeupPort = KafkaAutomationWakeupAdapter(outbox)

        @Bean
        @Primary
        fun localBroker(
            mapper: ObjectMapper,
            consumed: AutomationConsumedEventService,
            lease: AccountAutomationLeaseService,
            runner: UnifiedAutomationRunner,
            clock: TimeProvider,
        ): AutomationOutboxTransport {
            val consumer = AutomationWakeupConsumer(mapper, consumed, lease, runner, clock)
            return object : AutomationOutboxTransport {
                override val supportedTopics = setOf(AutomationOutboxService.WAKEUP_TOPIC)
                override fun publish(row: AutomationOutboxEntity) {
                    var acknowledged = false
                    consumer.consume(row.payload) { acknowledged = true }
                    check(acknowledged) { "작업 소비자가 메시지를 확인하지 못했다" }
                }
            }
        }
    }
}
