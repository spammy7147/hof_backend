package app.spammy.hof.scenario

import app.spammy.hof.account.entity.HofAccountEntity
import app.spammy.hof.account.entity.HofCookieEntity
import app.spammy.hof.account.repository.AccountQueryRepository
import app.spammy.hof.auth.dto.AuthClientType
import app.spammy.hof.auth.service.RefreshTokenService
import app.spammy.hof.automation.convergence.ActionConvergenceResult
import app.spammy.hof.automation.convergence.ConvergenceStore
import app.spammy.hof.automation.convergence.ProductionActionEvidenceInterpreter
import app.spammy.hof.automation.convergence.SelectedAutomationAction
import app.spammy.hof.automation.convergence.StoredActionConvergenceSelectionFactory
import app.spammy.hof.automation.dto.AdventureMapSettingRequest
import app.spammy.hof.automation.dto.AutomationPresetEntry
import app.spammy.hof.automation.dto.AutomationPresetSettings
import app.spammy.hof.automation.dto.BattleMapSettingRequest
import app.spammy.hof.automation.dto.BattleMapSettingResponse
import app.spammy.hof.automation.dto.CreateAutomationEntryRequest
import app.spammy.hof.automation.dto.FishingMapSettingRequest
import app.spammy.hof.automation.dto.HomeQuestSelectionRequest
import app.spammy.hof.automation.dto.RaidTargetSettingRequest
import app.spammy.hof.automation.dto.SaveAutomationPresetRequest
import app.spammy.hof.automation.dto.UnionMapSettingRequest
import app.spammy.hof.automation.dto.UpdateAdventureMapGroupRequest
import app.spammy.hof.automation.dto.UpdateBattleMapGroupRequest
import app.spammy.hof.automation.dto.UpdateColosseumAutomationRequest
import app.spammy.hof.automation.dto.UpdateFishingAutomationRequest
import app.spammy.hof.automation.dto.UpdateHomeQuestAutomationRequest
import app.spammy.hof.automation.dto.UpdateRaidAutomationRequest
import app.spammy.hof.automation.dto.UpdateUnionAutomationRequest
import app.spammy.hof.automation.entity.AdventureDailyRefreshEntity
import app.spammy.hof.automation.entity.AutomationEntryEntity
import app.spammy.hof.automation.entity.AutomationType
import app.spammy.hof.automation.entity.AutomationWaitReason
import app.spammy.hof.automation.entity.BattleAutomationDailyProgressEntity
import app.spammy.hof.automation.entity.HomeQuestAutomationSelectionEntity
import app.spammy.hof.automation.entity.PresetSelectionMode
import app.spammy.hof.automation.entity.TypedAutomationActionRunEntity
import app.spammy.hof.automation.entity.TypedAutomationActionStatus
import app.spammy.hof.automation.entity.TypedAutomationLifecycle
import app.spammy.hof.automation.entity.TypedAutomationRuntimeStateEntity
import app.spammy.hof.automation.entity.UnionAutomationMapEntity
import app.spammy.hof.automation.history.AutomationDecisionJournal
import app.spammy.hof.automation.history.AutomationHistoryEventKind
import app.spammy.hof.automation.history.AutomationHistoryQuery
import app.spammy.hof.automation.outbox.AutomationOutboxPublisher
import app.spammy.hof.automation.outbox.AutomationOutboxQueryRepository
import app.spammy.hof.automation.outbox.AutomationOutboxService
import app.spammy.hof.automation.port.AutomationWakeupPort
import app.spammy.hof.automation.recovery.AutomationRecoveryDueAccountQuery
import app.spammy.hof.automation.recovery.AutomationRecoveryScheduler
import app.spammy.hof.automation.repository.TypedAutomationQueryRepository
import app.spammy.hof.automation.service.AmbiguousAutomationSubmissionException
import app.spammy.hof.automation.service.AutomationBattleSubmission
import app.spammy.hof.automation.service.AutomationPresetService
import app.spammy.hof.automation.service.AutomationStopReason
import app.spammy.hof.automation.service.BattleAutomationActionSource
import app.spammy.hof.automation.service.BattleMapAutomationAction
import app.spammy.hof.automation.service.BattleOutcomeReconciler
import app.spammy.hof.automation.service.BattleOutcomeReconciliation
import app.spammy.hof.automation.service.HofSessionRecoveryExecutor
import app.spammy.hof.automation.service.HomeQuestAutomationAction
import app.spammy.hof.automation.service.HomeQuestAutomationActionType
import app.spammy.hof.automation.service.ResolvedAutomationParty
import app.spammy.hof.automation.service.StoredTypedActionPayload
import app.spammy.hof.automation.service.StoredTypedAutomationAction
import app.spammy.hof.automation.service.StoredTypedAutomationActionCodec
import app.spammy.hof.automation.service.TypedAutomationRuntimeService
import app.spammy.hof.automation.service.TypedRuntimeAcquisition
import app.spammy.hof.automation.service.TypedRuntimeSubmission
import app.spammy.hof.automation.service.UnifiedAutomationService
import app.spammy.hof.battle.dto.BattlePatternLoadRequest
import app.spammy.hof.battle.dto.RunBattleRequest
import app.spammy.hof.battle.entity.AccountBattleMapStateEntity
import app.spammy.hof.battle.entity.BattleMapEntity
import app.spammy.hof.battle.model.BattleMapKeyMode
import app.spammy.hof.battle.service.BattleRunService
import app.spammy.hof.character.entity.CharacterEntity
import app.spammy.hof.character.entity.CharacterPatternSlotEntity
import app.spammy.hof.external.client.HofGateway
import app.spammy.hof.external.model.HofHttpMethod
import app.spammy.hof.external.model.HofHttpResponse
import app.spammy.hof.external.model.HofRequest
import app.spammy.hof.party.entity.PartyPresetEntity
import app.spammy.hof.party.entity.PartyPresetMemberEntity
import app.spammy.hof.status.entity.HofStatusSnapshotEntity
import app.spammy.hof.town.common.parser.HofFormParser
import app.spammy.hof.town.home.model.HomeMode
import app.spammy.hof.town.home.model.HomeQuest
import app.spammy.hof.town.home.parser.HomePageParser
import jakarta.persistence.EntityManager
import java.io.IOException
import java.time.Duration
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.transaction.PlatformTransactionManager
import org.springframework.transaction.support.TransactionTemplate

class AutomationRecoveryScenarioTest(
    @Autowired private val entities: EntityManager,
    @Autowired private val transactions: PlatformTransactionManager,
    @Autowired private val jdbc: JdbcTemplate,
    @Autowired private val refreshTokens: RefreshTokenService,
    @Autowired private val dueAccounts: AutomationRecoveryDueAccountQuery,
    @Autowired private val wakeups: AutomationWakeupPort,
    @Autowired private val publisher: AutomationOutboxPublisher,
    @Autowired private val outbox: AutomationOutboxQueryRepository,
    @Autowired private val journal: AutomationDecisionJournal,
    @Autowired private val convergenceStore: ConvergenceStore,
    @Autowired private val selectionFactory: StoredActionConvergenceSelectionFactory,
    @Autowired private val unifiedAutomation: UnifiedAutomationService,
    @Autowired private val typedRuntime: TypedAutomationRuntimeService,
    @Autowired private val typedQueries: TypedAutomationQueryRepository,
    @Autowired private val actionCodec: StoredTypedAutomationActionCodec,
    @Autowired private val presetService: AutomationPresetService,
    @Autowired private val accountQueries: AccountQueryRepository,
    @Autowired private val battleRunService: BattleRunService,
    @Autowired private val sessionRecovery: HofSessionRecoveryExecutor,
) : ScenarioTestSupport() {

    @Test
    fun `시작 복구가 중단된 계정을 깨워 낚시를 한 번 마치고 후속 판단을 실행한다`() {
        clock.fix(Instant.parse("2026-09-04T00:00:00Z"))
        val fishing = FishingGateway()
        hofGateway.routeTo(fishing)

        val accountId = prepareInterruptedAccount()
        AutomationRecoveryScheduler(dueAccounts, wakeups, clock).recoverOnStartup()
        publisher.publishBatch()

        val firstCycle = journal.page(accountId, AutomationHistoryQuery()).cycles.single()
        val successes = firstCycle.events.filter { it.kind == AutomationHistoryEventKind.ACTION_SUCCEEDED }
        assertEquals(listOf("FISHING_START_APPLIED", "FISHING_CATCH_APPLIED"), successes.map { it.reasonCode })
        assertEquals(listOf("FStart", "FCatch"), fishing.actions)

        val pending = outbox.findUnpublished(clock.now().plusSeconds(30), topics = setOf(AutomationOutboxService.WAKEUP_TOPIC))
        val nextWakeAt = pending.filter { it.account.id == accountId }.minOfOrNull { it.availableAt }
        clock.fix(maxOf(clock.now(), assertNotNull(nextWakeAt, "낚시 완료 후 다음 판단이 예약되어야 한다")))
        publisher.publishBatch()
        assertTrue(journal.page(accountId, AutomationHistoryQuery()).cycles.any { it.id > firstCycle.id })
        assertEquals(listOf("FStart", "FCatch"), fishing.actions)
    }

    @Test
    fun `상위 항목이 수렴 보류 상태여도 하위 실행 가능 항목에 도달해 계정 전체가 멈추지 않는다`() {
        val now = Instant.parse("2026-09-04T01:00:00Z")
        clock.fix(now)
        val homeQuestA = parseHomeQuests(listOf("A")).single()
        val fixture = prepareUnionAndHomeAccount(
            loginId = "priority-fallthrough",
            homeQuests = listOf(homeQuestA),
        )

        // 상위 우선순위(0) UNION 항목의 실제 기준 지문으로 HELD 수렴 보류 상태를 생성한다.
        val unionPreview = selectionFactory.preview(
            fixture.unionEntryId,
            BattleMapAutomationAction(
                accountId = fixture.accountId,
                progressDate = LocalDate.ofInstant(now, ZoneId.of("Asia/Seoul")),
                categoryId = "union",
                mapCode = "0003",
                presetMode = PresetSelectionMode.PRIMARY,
                presetId = fixture.presetId,
                battleCount = 1,
                executionIdentity = "preview-union-priority-fallthrough",
                source = BattleAutomationActionSource.UNION_AUTOMATION,
                resolvedParty = ResolvedAutomationParty(
                    characterIds = listOf("char-1"),
                    patternLoads = listOf(BattlePatternLoadRequest("char-1", 1)),
                ),
                mapName = "도적소탕",
            ),
        )
        val unionRecord = convergenceStore.createOrGet(
            fixture.accountId,
            SelectedAutomationAction(
                entryId = fixture.unionEntryId,
                executionIdentity = "held-union-priority-fallthrough",
                actionKind = unionPreview.actionKind,
                scope = unionPreview.scope,
                policyVersion = ProductionActionEvidenceInterpreter.VERSION_1,
                baselineFingerprint = requireNotNull(unionPreview.baselineFingerprint),
            ),
            now,
        )
        unionRecord.result = ActionConvergenceResult.HELD
        unionRecord.reasonCode = "PENDING_BUDGET_EXHAUSTED"
        unionRecord.finishedAt = now
        convergenceStore.save(unionRecord)

        val gateway = UnionAndHomeGateway(questIds = listOf("A"))
        hofGateway.routeTo(gateway)

        wakeups.wake(fixture.accountId, "PRIORITY_FALLTHROUGH")
        publisher.publishBatch()

        assertEquals(0, gateway.battlePosts.size, "보류된 상위 UNION 항목은 재제출하지 않아야 한다.")
        assertEquals(listOf("A"), gateway.acceptedHomeQuests, "하위 실행 가능 HOME_QUEST 항목에 도달해 수락해야 한다.")
        assertNull(currentLeaseToken(fixture.accountId))

        // 후속 판단을 실제 소비해도 보류된 UNION은 제출되지 않고 계정이 정상 재판단한다.
        val beforeCycles = journal.page(fixture.accountId, AutomationHistoryQuery()).cycles.size
        consumeNextWake(fixture.accountId)
        assertTrue(journal.page(fixture.accountId, AutomationHistoryQuery()).cycles.size > beforeCycles)
        assertEquals(0, gateway.battlePosts.size)
        assertEquals(listOf("A"), gateway.acceptedHomeQuests)
    }

    @Test
    fun `같은 항목에서 한 후보가 보류되어도 독립적인 다른 실행 가능 후보는 막히지 않는다`() {
        clock.fix(Instant.parse("2026-09-04T02:00:00Z"))
        val quests = parseHomeQuests(listOf("A", "B"))
        val questA = quests[0]
        val questB = quests[1]
        val fixture = prepareHomeOnlyAccount(loginId = "same-entry-isolation", homeQuests = quests)

        val previewA = selectionFactory.preview(
            fixture.homeEntryId,
            HomeQuestAutomationAction(
                accountId = fixture.accountId,
                questId = questA.id,
                questName = questA.name,
                actionId = requireNotNull(questA.actionId),
                action = HomeQuestAutomationActionType.ACCEPT,
            ),
        )
        val heldA = convergenceStore.createOrGet(
            fixture.accountId,
            SelectedAutomationAction(
                entryId = fixture.homeEntryId,
                executionIdentity = "held-home-a-same-entry-isolation",
                actionKind = previewA.actionKind,
                scope = previewA.scope,
                policyVersion = ProductionActionEvidenceInterpreter.VERSION_1,
                baselineFingerprint = requireNotNull(previewA.baselineFingerprint),
            ),
            clock.now(),
        )
        heldA.result = ActionConvergenceResult.HELD
        heldA.reasonCode = "PENDING_BUDGET_EXHAUSTED"
        heldA.finishedAt = clock.now()
        convergenceStore.save(heldA)

        val gateway = UnionAndHomeGateway(questIds = listOf("A", "B"))
        hofGateway.routeTo(gateway)

        wakeups.wake(fixture.accountId, "SAME_ENTRY_CANDIDATE_ISOLATION")
        publisher.publishBatch()

        assertEquals(listOf("B"), gateway.acceptedHomeQuests, "후보 A 보류가 같은 항목의 독립 후보 B 실행을 막아서는 안 된다.")
        assertEquals(
            1,
            jdbc.queryForObject(
                """
                select count(*) from automation_action_convergences c
                join automation_action_attempts a on a.id = c.attempt_id
                where a.account_id = ? and a.scope_key = ? and c.result = 'APPLIED'
                """.trimIndent(),
                Int::class.java,
                fixture.accountId,
                questB.id,
            ),
        )

        consumeNextWake(fixture.accountId)
        assertEquals(listOf("B"), gateway.acceptedHomeQuests, "후속 판단에서도 보류된 A나 완료된 B를 중복 제출하지 않아야 한다.")
    }

    @Test
    fun `낚시 START-CATCH 중 발생한 낚시 전투맵은 별도 낚시 전투 사이클로 해소되고 중복 낚시 제출이 없다`() {
        clock.fix(Instant.parse("2026-09-04T03:00:00Z"))
        val gateway = FishingWithObstructionBattleGateway()
        hofGateway.routeTo(gateway)

        val accountId = prepareInterruptedAccount(loginId = "fishing-obstruction-cycle", withParty = true)
        AutomationRecoveryScheduler(dueAccounts, wakeups, clock).recoverOnStartup()
        publisher.publishBatch()

        // 1차 판단 주기: 낚시 사이클(START -> CATCH)만 완료, 아직 전투 제출 없음
        val firstCycle = journal.page(accountId, AutomationHistoryQuery()).cycles.single()
        val firstSuccesses = firstCycle.events.filter { it.kind == AutomationHistoryEventKind.ACTION_SUCCEEDED }
        assertEquals(listOf("FISHING_START_APPLIED", "FISHING_CATCH_APPLIED"), firstSuccesses.map { it.reasonCode })
        assertEquals(listOf("FStart", "FCatch"), gateway.fishingActions)
        assertEquals(0, gateway.battlePosts.size)

        // 2차 판단 주기: 후속 wake가 별도 낚시 전투 사이클(패턴 로드 + common=fishing_12 전투)을 실행해 해소
        consumeNextWake(accountId)
        assertEquals(listOf("FStart", "FCatch"), gateway.fishingActions, "낚시 전투 해소 중 중복 낚시 제출이 없어야 한다.")
        assertEquals(1, gateway.patternPosts.size)
        assertEquals(1, gateway.battlePosts.size)
        assertTrue(gateway.battlePosts.single().url.contains("common=fishing_12"))
        val cyclesAfterBattle = journal.page(accountId, AutomationHistoryQuery()).cycles
        val battleCycle = cyclesAfterBattle.first { it.id > firstCycle.id }
        assertTrue(
            battleCycle.events.any { it.kind == AutomationHistoryEventKind.ACTION_SUCCEEDED && it.actionKind == "BATTLE_MAP" },
            "낚시 전투는 별도 판단 주기의 전투 사이클로 기록되어야 한다.",
        )
        assertEquals(0, runningWorkCount(accountId))
        assertNull(currentLeaseToken(accountId))

        // 3차 판단 주기: 전투 해소 후 남은 횟수 0 상태에서 판단 순서 처음부터 재시작하며 추가 제출 없음
        consumeNextWake(accountId)
        assertEquals(listOf("FStart", "FCatch"), gateway.fishingActions)
        assertEquals(1, gateway.battlePosts.size)
    }

    @Test
    fun `패턴 로드 통신 실패로 인한 전투 미전송은 실제 전투 POST 없이 미제출 실패로 닫고 작업권을 해제한다`() {
        clock.fix(Instant.parse("2026-09-04T04:00:00Z"))
        val fixture = prepareUnionAndHomeAccount(loginId = "battle-unsubmitted", homeQuests = emptyList())
        val gateway = UnionAndHomeGateway(questIds = emptyList(), failPatternLoad = true)
        hofGateway.routeTo(gateway)

        wakeups.wake(fixture.accountId, "BATTLE_UNSUBMITTED")
        publisher.publishBatch()

        assertEquals(1, gateway.patternPosts.size)
        assertEquals(0, gateway.battlePosts.size, "전투 미전송에서는 실제 전투 POST가 0회여야 한다.")
        val run = actionRuns(fixture.accountId).single()
        assertEquals("FAILED", run["status"])
        assertNull(run["submitted_at"])
        assertEquals("NOT_APPLIED", convergenceResult(fixture.accountId))
        assertNull(currentLeaseToken(fixture.accountId))
    }

    @Test
    fun `전투 직접 응답 유실은 유한 재관측 뒤 HELD로 수렴하며 저장 행동을 중복 POST하지 않는다`() {
        clock.fix(Instant.parse("2026-09-04T04:10:00Z"))
        val fixture = prepareUnionAndHomeAccount(loginId = "battle-lost-response", homeQuests = emptyList())
        val gateway = UnionAndHomeGateway(
            questIds = emptyList(),
            loseBattleResponse = true,
            unionMapPresent = true,
        )
        hofGateway.routeTo(gateway)

        wakeups.wake(fixture.accountId, "BATTLE_RESPONSE_LOST")
        publisher.publishBatch()
        assertEquals(1, gateway.battlePosts.size)
        assertEquals("AMBIGUOUS", actionRuns(fixture.accountId).single()["status"])
        assertEquals("PENDING", convergenceResult(fixture.accountId))

        repeat(6) {
            if (convergenceResult(fixture.accountId) == "PENDING") {
                consumeNextWake(fixture.accountId, minAdvance = Duration.ofSeconds(35))
            }
        }
        assertEquals("HELD", convergenceResult(fixture.accountId), "직접 응답 유실 + 상태 변화 부재는 유한 관측 뒤 HELD로 수렴해야 한다.")
        assertEquals("AMBIGUOUS", actionRuns(fixture.accountId).single()["status"])
        assertEquals(1, gateway.battlePosts.size, "직접 응답 유실 재관측 동안 저장 전투를 중복 POST해서는 안 된다.")
    }

    @Test
    fun `직접 응답 유실 뒤 외부 조건 변경이 관측되면 성공 귀속 없이 SUPERSEDED로 수렴하고 중복 POST하지 않는다`() {
        clock.fix(Instant.parse("2026-09-04T04:20:00Z"))
        val fixture = prepareUnionAndHomeAccount(loginId = "battle-condition-changed", homeQuests = emptyList())
        val gateway = UnionAndHomeGateway(
            questIds = emptyList(),
            loseBattleResponse = true,
            unionMapPresent = true,
        )
        hofGateway.routeTo(gateway)

        wakeups.wake(fixture.accountId, "BATTLE_CONDITION_CHANGED")
        publisher.publishBatch()
        assertEquals(1, gateway.battlePosts.size)
        assertEquals("AMBIGUOUS", actionRuns(fixture.accountId).single()["status"])
        assertEquals("PENDING", convergenceResult(fixture.accountId))

        // 재관측 전에 외부 상태 변경(유니온 맵 소멸) 발생
        gateway.unionMapPresent = false
        repeat(3) {
            if (convergenceResult(fixture.accountId) == "PENDING") {
                consumeNextWake(fixture.accountId, minAdvance = Duration.ofSeconds(15))
            }
        }

        assertEquals("SUPERSEDED", convergenceResult(fixture.accountId), "조건 변경은 HELD나 APPLIED가 아닌 SUPERSEDED로 수렴해야 한다.")
        assertEquals(1, gateway.battlePosts.size, "조건 변경 수렴 과정에서 저장 전투를 중복 POST해서는 안 된다.")
        assertTrue(
            journal.page(fixture.accountId, AutomationHistoryQuery()).cycles
                .flatMap { it.events }
                .none { it.kind == AutomationHistoryEventKind.ACTION_SUCCEEDED },
            "조건 변경을 행동 적용 성공으로 거짓 귀속해서는 안 된다.",
        )
    }

    @Test
    fun `PAUSED와 캡차 정지 계정은 복구가 실행하지 않고 전투 관문 대기는 비전투 자동화를 격리한다`() {
        clock.fix(Instant.parse("2026-09-04T05:00:00Z"))
        val pausedAccountId = prepareInterruptedAccount(
            loginId = "paused-account",
            lifecycle = TypedAutomationLifecycle.PAUSED,
        )
        val captchaStoppedAccountId = prepareInterruptedAccount(
            loginId = "captcha-stopped-account",
            lifecycle = TypedAutomationLifecycle.STOPPED,
            stopReason = "CAPTCHA",
        )

        val unexpectedCalls = CopyOnWriteArrayList<HofRequest>()
        hofGateway.routeTo { _, request, _ ->
            unexpectedCalls += request
            error("PAUSED 또는 캡차 정지 계정에서는 HOF 요청이 발생하면 안 된다: $request")
        }

        val scheduler = AutomationRecoveryScheduler(dueAccounts, wakeups, clock)
        scheduler.recoverOnStartup()
        scheduler.recoverDueJobs()
        publisher.publishBatch()

        assertFalse(dueAccounts.findDueAccountIds(clock.now()).contains(pausedAccountId))
        assertFalse(dueAccounts.findDueAccountIds(clock.now()).contains(captchaStoppedAccountId))
        assertTrue(unexpectedCalls.isEmpty(), "PAUSED·캡차 정지 계정은 복구 스케줄러가 실행하면 안 된다.")

        // 실행 중인 계정에서 전투가 캡차(전투 관문 대기)를 만나면 전투만 격리되고 비전투(HOME_QUEST)는 계속 실행된다.
        val homeQuestA = parseHomeQuests(listOf("A")).single()
        val runningFixture = prepareUnionAndHomeAccount(
            loginId = "battle-gate-isolation",
            homeQuests = listOf(homeQuestA),
        )
        val gateGateway = UnionAndHomeGateway(
            questIds = listOf("A"),
            captchaOnBattle = true,
        )
        hofGateway.routeTo(gateGateway)

        wakeups.wake(runningFixture.accountId, "BATTLE_HITS_CAPTCHA_GATE")
        publisher.publishBatch()

        assertEquals(1, gateGateway.battlePosts.size)
        assertNotNull(convergenceStore.activeBattleGate(runningFixture.accountId), "전투 캡차 응답은 전투 관문 대기를 열어야 한다.")
        assertEquals(0, gateGateway.acceptedHomeQuests.size)

        // 전투 관문 대기 중 후속 wake를 소비하면 전투 작업권이 양보되고 독립 비전투 HOME_QUEST가 실행된다.
        repeat(3) {
            if (gateGateway.acceptedHomeQuests.isEmpty()) {
                consumeNextWake(runningFixture.accountId)
            }
        }
        assertEquals(1, gateGateway.battlePosts.size, "전투 관문 대기 중 전투를 재제출해서는 안 된다.")
        assertEquals(listOf("A"), gateGateway.acceptedHomeQuests, "전투 관문 대기는 비전투 자동화 항목 실행을 막지 않아야 한다.")
    }

    @Test
    fun `일시정지-재개와 인증 일시중단은 기존 RUNNING과 PAUSED 실행 의도를 보존한다`() {
        clock.fix(Instant.parse("2026-09-04T06:00:00Z"))
        val questA = parseHomeQuests(listOf("A")).single()

        // 1) 일시정지 -> 복구/깨우기 비실행, 재개 -> 최신 상태에서 실행
        val pauseResumeFixture = prepareHomeOnlyAccount(loginId = "lifecycle-pause-resume", homeQuests = listOf(questA))
        val pauseResumeGateway = UnionAndHomeGateway(questIds = listOf("A"))
        hofGateway.routeTo(pauseResumeGateway)

        unifiedAutomation.pauseTyped(pauseResumeFixture.accountId)
        assertEquals(TypedAutomationLifecycle.PAUSED, typedQueries.findRuntimeState(pauseResumeFixture.accountId)?.lifecycleStatus)
        AutomationRecoveryScheduler(dueAccounts, wakeups, clock).recoverDueJobs()
        publisher.publishBatch()
        assertEquals(0, pauseResumeGateway.acceptedHomeQuests.size, "PAUSED 상태에서는 HOF 요청이 실행되지 않아야 한다.")

        unifiedAutomation.resumeTyped(pauseResumeFixture.accountId)
        publisher.publishBatch()
        assertEquals(listOf("A"), pauseResumeGateway.acceptedHomeQuests, "재개 시 최신 상태에서 실행 가능한 작업을 수행해야 한다.")
        unifiedAutomation.pauseTyped(pauseResumeFixture.accountId)

        // 2) 인증 일시중단: RUNNING 계정은 로그아웃 시 authSuspended+resumeAfterAuth 보존, 재로그인 시 자동 재개
        val authRunningFixture = prepareHomeOnlyAccount(loginId = "auth-suspend-running", homeQuests = listOf(questA))
        val authRunningGateway = UnionAndHomeGateway(questIds = listOf("A"))
        hofGateway.routeTo(authRunningGateway)

        refreshTokens.logout(authRunningFixture.refreshToken)
        val suspendedRunning = requireNotNull(typedQueries.findRuntimeState(authRunningFixture.accountId))
        assertTrue(suspendedRunning.authSuspended)
        assertTrue(suspendedRunning.resumeAfterAuth)
        assertEquals(TypedAutomationLifecycle.PAUSED, suspendedRunning.lifecycleStatus)

        wakeups.wake(authRunningFixture.accountId, "WHILE_AUTH_SUSPENDED")
        publisher.publishBatch()
        assertEquals(0, authRunningGateway.acceptedHomeQuests.size, "인증 일시중단 중에는 자동화가 실행되지 않아야 한다.")

        reissueSession(authRunningFixture.accountId)
        val resumedState = requireNotNull(typedQueries.findRuntimeState(authRunningFixture.accountId))
        assertFalse(resumedState.authSuspended)
        assertFalse(resumedState.resumeAfterAuth)
        assertEquals(TypedAutomationLifecycle.RUNNING, resumedState.lifecycleStatus)
        publisher.publishBatch()
        assertEquals(listOf("A"), authRunningGateway.acceptedHomeQuests, "재로그인 뒤 이전 RUNNING 의도가 복원되어 실행되어야 한다.")
        unifiedAutomation.pauseTyped(authRunningFixture.accountId)

        // 3) 사용자 PAUSED 계정은 인증 일시중단 후 재로그인해도 PAUSED 의도를 보존해 임의 실행하지 않는다.
        val authPausedFixture = prepareHomeOnlyAccount(loginId = "auth-suspend-paused", homeQuests = listOf(questA))
        unifiedAutomation.pauseTyped(authPausedFixture.accountId)
        refreshTokens.logout(authPausedFixture.refreshToken)
        val suspendedPaused = requireNotNull(typedQueries.findRuntimeState(authPausedFixture.accountId))
        assertTrue(suspendedPaused.authSuspended)
        assertFalse(suspendedPaused.resumeAfterAuth)

        val pausedGateway = UnionAndHomeGateway(questIds = listOf("A"))
        hofGateway.routeTo(pausedGateway)
        reissueSession(authPausedFixture.accountId)
        publisher.publishBatch()
        val afterReloginPaused = requireNotNull(typedQueries.findRuntimeState(authPausedFixture.accountId))
        assertFalse(afterReloginPaused.authSuspended)
        assertEquals(TypedAutomationLifecycle.PAUSED, afterReloginPaused.lifecycleStatus)
        assertEquals(0, pausedGateway.acceptedHomeQuests.size, "사용자가 일시정지한 계정은 재로그인 후에도 임의로 실행되지 않아야 한다.")
    }

    @Test
    fun `설정 변경은 구 settingsRevision으로 준비된 행동을 제출 전에 폐기하고 최신 설정만 판단한다`() {
        clock.fix(Instant.parse("2026-09-04T07:00:00Z"))
        val quests = parseHomeQuests(listOf("A", "B"))
        val questA = quests[0]
        val questB = quests[1]

        val configFixture = prepareHomeOnlyAccount(loginId = "settings-change-intent", homeQuests = listOf(questA))
        seedPreparedHomeAction(configFixture.accountId, configFixture.homeEntryId, questA)
        val execution = assertIs<TypedRuntimeAcquisition.Acquired>(typedRuntime.acquire(configFixture.accountId)).execution

        // 제출 직전 사용자가 설정을 questA -> questB로 변경한다.
        unifiedAutomation.updateHomeQuests(
            configFixture.accountId,
            UpdateHomeQuestAutomationRequest(
                enabled = true,
                quests = listOf(
                    HomeQuestSelectionRequest(
                        questId = questB.id,
                        questName = questB.name,
                        enabled = true,
                        sourceOrder = 0,
                    ),
                ),
            ),
        )

        // 구 설정 기반 PREPARED 행동은 beginSubmission에서 무효화되며 HOF에 제출되지 않는다.
        assertEquals(TypedRuntimeSubmission.Invalidated, typedRuntime.beginSubmission(execution))
        val staleRun = actionRuns(configFixture.accountId).single()
        assertEquals("FAILED", staleRun["status"])
        assertNull(staleRun["submitted_at"])

        // 만료된 구 lease(5분) 이후 복구/깨우기는 최신 설정(questB)만 실행한다.
        val configGateway = UnionAndHomeGateway(questIds = listOf("A", "B"))
        hofGateway.routeTo(configGateway)
        clock.advance(Duration.ofMinutes(6))
        AutomationRecoveryScheduler(dueAccounts, wakeups, clock).recoverDueJobs()
        publisher.publishBatch()
        assertEquals(listOf("B"), configGateway.acceptedHomeQuests, "설정 변경 후에는 구 설정(A)이 아닌 최신 설정(B)만 실행해야 한다.")
    }

    @Test
    fun `통합 자동화 조회는 전투맵 일일 진행량을 해당 묶음에 설정된 맵으로만 한정하고 전체 하위 설정을 조립한다`() {
        clock.fix(Instant.parse("2026-12-11T00:00:00Z"))
        val accountId = prepareBatchAggregateAccount("scenario-batch-aggregate")
        val aggregate = unifiedAutomation.getTyped(accountId)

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
        clock.fix(Instant.parse("2026-12-11T00:00:00Z"))
        val accountId = prepareBatchAggregateAccount("scenario-preset-apply")
        val initial = unifiedAutomation.getTyped(accountId)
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
        unifiedAutomation.stopTyped(accountId)
    }

    @Test
    fun `설정 변경 깨우기는 활성 오류와 연결·캡차 백오프를 보존하고 실행 중 유휴 대기는 즉시 새 판단을 소비한다`() {
        clock.fix(Instant.parse("2026-12-11T00:00:00Z"))
        val fishing = FishingGateway()
        hofGateway.routeTo(fishing)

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
        unifiedAutomation.updateColosseum(accountId, UpdateColosseumAutomationRequest(enabled = false))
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
        unifiedAutomation.updateColosseum(accountId, UpdateColosseumAutomationRequest(enabled = false))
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
            unifiedAutomation.updateColosseum(accountId, UpdateColosseumAutomationRequest(enabled = false))
            val afterIdleEdit = requireNotNull(typedQueries.findRuntimeState(accountId))
            assertNull(afterIdleEdit.nextAttemptAt)
            assertNull(afterIdleEdit.waitReason)
            assertEquals("보존할 경고", afterIdleEdit.warningText)
            assertEquals(wakesBeforeBackoffEdit + 1, unpublishedWakeCount(accountId))

            // 실제 wakeup outbox 소비 경로를 통해 후속 판단(낚시 실행)이 도달하는지 검증한다.
            publisher.publishBatch()
            assertEquals(listOf("FStart", "FCatch"), fishing.actions)
        } finally {
            unifiedAutomation.stopTyped(accountId)
        }
    }

    @Test
    fun `자동화 전투 결과 재확인 날짜는 서버 기본 시간대가 아니라 TimeProvider 기반 한국 날짜를 사용한다`() {
        clock.fix(Instant.parse("2026-12-11T15:30:00Z"))
        val accountId = prepareUnknownBattleAccount("scenario-kst-date")
        hofGateway.routeTo { fixtureAccountId, request, _ ->
            assertEquals(accountId, fixtureAccountId)
            assertEquals(HofHttpMethod.POST, request.method)
            assertTrue("monster_battle" in request.formFields)
            HofHttpResponse(200, request.url, STATUS_HEADER + "<div>결과 미확정 응답</div>", emptyMap())
        }

        var observedDate: LocalDate? = null
        val capturingReconciler = object : BattleOutcomeReconciler {
            override fun reloadRecentAuthoritativeEvidence(action: BattleMapAutomationAction): BattleOutcomeReconciliation {
                observedDate = action.progressDate
                return BattleOutcomeReconciliation.Unproven("fixture")
            }
        }
        val submission = AutomationBattleSubmission(battleRunService, sessionRecovery, capturingReconciler, clock)

        assertFailsWith<AmbiguousAutomationSubmissionException> {
            submission.submit(
                accountId = accountId,
                executionIdentity = "kst-date-exec-1",
                request = RunBattleRequest(categoryId = "battle_map", mapCode = "kst_unknown", characterIds = listOf("101")),
                source = BattleAutomationActionSource.BATTLE_MAP_AUTOMATION,
            )
        }
        assertEquals(LocalDate.of(2026, 12, 12), observedDate)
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
        val g1 = unifiedAutomation.createEntry(accountId, CreateAutomationEntryRequest(AutomationType.BATTLE_MAP)).entries.last()
        unifiedAutomation.updateBattleMapGroup(accountId, g1.id, UpdateBattleMapGroupRequest(
            g1.settingsRevision, "묶음1", true,
            listOf(BattleMapSettingRequest("battle_map", "bm1", 5, PresetSelectionMode.PRIMARY, null, 0)),
        ))
        val g2 = unifiedAutomation.createEntry(accountId, CreateAutomationEntryRequest(AutomationType.BATTLE_MAP)).entries.last()
        unifiedAutomation.updateBattleMapGroup(accountId, g2.id, UpdateBattleMapGroupRequest(
            g2.settingsRevision, "묶음2", true,
            listOf(BattleMapSettingRequest("battle_map", "bm2", 10, PresetSelectionMode.PRIMARY, null, 0)),
        ))
        val a1 = unifiedAutomation.createEntry(accountId, CreateAutomationEntryRequest(AutomationType.ADVENTURE_MAP)).entries.last()
        unifiedAutomation.updateAdventureMapGroup(accountId, a1.id, UpdateAdventureMapGroupRequest(
            a1.settingsRevision, "모험1", true,
            listOf(AdventureMapSettingRequest("adventure_map", "am1", PresetSelectionMode.PRIMARY, null, 0)),
        ))
        val a2 = unifiedAutomation.createEntry(accountId, CreateAutomationEntryRequest(AutomationType.ADVENTURE_MAP)).entries.last()
        unifiedAutomation.updateAdventureMapGroup(accountId, a2.id, UpdateAdventureMapGroupRequest(
            a2.settingsRevision, "모험2", true,
            listOf(AdventureMapSettingRequest("adventure_map", "am2", PresetSelectionMode.PRIMARY, null, 0)),
        ))
        unifiedAutomation.createEntry(accountId, CreateAutomationEntryRequest(AutomationType.UNION))
        unifiedAutomation.updateUnion(accountId, UpdateUnionAutomationRequest(
            true, listOf(UnionMapSettingRequest("union", "um1", PresetSelectionMode.PRIMARY, null, 0)),
        ))
        unifiedAutomation.createEntry(accountId, CreateAutomationEntryRequest(AutomationType.FISHING))
        unifiedAutomation.updateFishing(accountId, UpdateFishingAutomationRequest(
            true, listOf(FishingMapSettingRequest("battle_map", "fm1", PresetSelectionMode.PRIMARY, null, 0)),
        ))
        unifiedAutomation.createEntry(accountId, CreateAutomationEntryRequest(AutomationType.RAID))
        unifiedAutomation.updateRaid(accountId, UpdateRaidAutomationRequest(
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

    private fun prepareInterruptedAccount(
        loginId: String = "scenario-fishing",
        lifecycle: TypedAutomationLifecycle = TypedAutomationLifecycle.RUNNING,
        stopReason: String? = null,
        withParty: Boolean = false,
    ): Long = requireNotNull(
        TransactionTemplate(transactions).execute {
            val now = clock.now()
            val account = HofAccountEntity(loginId = loginId, encryptedPassword = "fixture", createdAt = now)
            entities.persist(account)
            entities.flush()
            refreshTokens.issue(account, AuthClientType.NATIVE.name)
            entities.persist(HofCookieEntity(account = account, name = "PHPSESSID", value = "fixture", updatedAt = now))
            entities.persist(
                HofStatusSnapshotEntity(
                    account = account,
                    playerName = "테스트",
                    funds = 1,
                    timeCurrent = 100,
                    timeMax = 100,
                    work = "",
                    auction = "",
                    observedAt = now,
                ),
            )
            entities.persist(
                AdventureDailyRefreshEntity(
                    account = account,
                    refreshDate = LocalDate.ofInstant(now, ZoneId.of("Asia/Seoul")),
                    refreshedAt = now,
                ),
            )
            entities.persist(
                AutomationEntryEntity(
                    account = account,
                    type = AutomationType.FISHING,
                    singletonTypeMarker = AutomationType.FISHING,
                    priority = 0,
                    enabled = true,
                    createdAt = now,
                    updatedAt = now,
                ),
            )
            if (withParty) {
                persistPrimaryParty(account, now)
            }
            entities.persist(
                TypedAutomationRuntimeStateEntity(
                    accountId = account.id,
                    account = account,
                    lifecycleStatus = lifecycle,
                    stopReason = stopReason,
                    leaseToken = "previous-worker".takeIf { lifecycle == TypedAutomationLifecycle.RUNNING },
                    leaseUntil = now.minusSeconds(1).takeIf { lifecycle == TypedAutomationLifecycle.RUNNING },
                    nextAttemptAt = now.minusSeconds(1).takeIf { lifecycle == TypedAutomationLifecycle.RUNNING },
                    createdAt = now,
                    updatedAt = now,
                ),
            )
            account.id
        },
    )

    private fun prepareUnionAndHomeAccount(
        loginId: String,
        homeQuests: List<HomeQuest>,
    ): UnionHomeFixture = requireNotNull(
        TransactionTemplate(transactions).execute {
            val now = clock.now()
            val account = HofAccountEntity(loginId = loginId, encryptedPassword = "fixture", createdAt = now)
            entities.persist(account)
            entities.flush()
            val token = refreshTokens.issue(account, AuthClientType.NATIVE.name)
            entities.persist(HofCookieEntity(account = account, name = "PHPSESSID", value = "fixture", updatedAt = now))
            entities.persist(
                HofStatusSnapshotEntity(
                    account = account,
                    playerName = "테스트",
                    funds = 1,
                    timeCurrent = 100,
                    timeMax = 100,
                    work = "",
                    auction = "",
                    observedAt = now,
                ),
            )
            entities.persist(
                AdventureDailyRefreshEntity(
                    account = account,
                    refreshDate = LocalDate.ofInstant(now, ZoneId.of("Asia/Seoul")),
                    refreshedAt = now,
                ),
            )
            val presetId = persistPrimaryParty(account, now)

            val unionEntry = AutomationEntryEntity(
                account = account,
                type = AutomationType.UNION,
                singletonTypeMarker = AutomationType.UNION,
                priority = 0,
                enabled = true,
                createdAt = now,
                updatedAt = now,
            )
            entities.persist(unionEntry)
            entities.flush()
            entities.persist(
                UnionAutomationMapEntity(
                    entry = unionEntry,
                    categoryId = "union",
                    mapCode = "0003",
                    presetMode = PresetSelectionMode.PRIMARY,
                    executionOrder = 0,
                ),
            )

            var homeEntryId: Long? = null
            if (homeQuests.isNotEmpty()) {
                val homeEntry = AutomationEntryEntity(
                    account = account,
                    type = AutomationType.HOME_QUEST,
                    singletonTypeMarker = AutomationType.HOME_QUEST,
                    priority = 1,
                    enabled = true,
                    createdAt = now,
                    updatedAt = now,
                )
                entities.persist(homeEntry)
                entities.flush()
                homeEntryId = homeEntry.id
                homeQuests.forEachIndexed { index, quest ->
                    entities.persist(
                        HomeQuestAutomationSelectionEntity(
                            entry = homeEntry,
                            questId = quest.id,
                            questName = quest.name,
                            enabled = true,
                            sourceOrder = index,
                        ),
                    )
                }
            }
            entities.persist(
                TypedAutomationRuntimeStateEntity(
                    accountId = account.id,
                    account = account,
                    lifecycleStatus = TypedAutomationLifecycle.RUNNING,
                    createdAt = now,
                    updatedAt = now,
                ),
            )
            entities.flush()
            UnionHomeFixture(account.id, unionEntry.id, homeEntryId, presetId, token.value)
        },
    )

    private fun prepareHomeOnlyAccount(
        loginId: String,
        homeQuests: List<HomeQuest>,
    ): HomeOnlyFixture = requireNotNull(
        TransactionTemplate(transactions).execute {
            val now = clock.now()
            val account = HofAccountEntity(loginId = loginId, encryptedPassword = "fixture", createdAt = now)
            entities.persist(account)
            entities.flush()
            val token = refreshTokens.issue(account, AuthClientType.NATIVE.name)
            entities.persist(HofCookieEntity(account = account, name = "PHPSESSID", value = "fixture", updatedAt = now))
            entities.persist(
                HofStatusSnapshotEntity(
                    account = account,
                    playerName = "테스트",
                    funds = 1,
                    timeCurrent = 100,
                    timeMax = 100,
                    work = "",
                    auction = "",
                    observedAt = now,
                ),
            )
            entities.persist(
                AdventureDailyRefreshEntity(
                    account = account,
                    refreshDate = LocalDate.ofInstant(now, ZoneId.of("Asia/Seoul")),
                    refreshedAt = now,
                ),
            )
            val homeEntry = AutomationEntryEntity(
                account = account,
                type = AutomationType.HOME_QUEST,
                singletonTypeMarker = AutomationType.HOME_QUEST,
                priority = 0,
                enabled = true,
                createdAt = now,
                updatedAt = now,
            )
            entities.persist(homeEntry)
            entities.flush()
            homeQuests.forEachIndexed { index, quest ->
                entities.persist(
                    HomeQuestAutomationSelectionEntity(
                        entry = homeEntry,
                        questId = quest.id,
                        questName = quest.name,
                        enabled = true,
                        sourceOrder = index,
                    ),
                )
            }
            entities.persist(
                TypedAutomationRuntimeStateEntity(
                    accountId = account.id,
                    account = account,
                    lifecycleStatus = TypedAutomationLifecycle.RUNNING,
                    createdAt = now,
                    updatedAt = now,
                ),
            )
            entities.flush()
            HomeOnlyFixture(account.id, homeEntry.id, token.value)
        },
    )

    private fun seedPreparedHomeAction(accountId: Long, entryId: Long, quest: HomeQuest) {
        TransactionTemplate(transactions).executeWithoutResult {
            val now = clock.now()
            val account = entities.find(HofAccountEntity::class.java, accountId)
            val entry = entities.find(AutomationEntryEntity::class.java, entryId)
            val stored = StoredTypedAutomationAction(
                entryId = entryId,
                executionIdentity = "prepared-home-$accountId-${quest.id}",
                payload = StoredTypedActionPayload.HomeQuest(
                    questId = quest.id,
                    actionId = requireNotNull(quest.actionId),
                    action = HomeQuestAutomationActionType.ACCEPT,
                ),
                settingsRevision = entry.settingsRevision,
            )
            val encoded = actionCodec.encode(stored)
            entities.persist(
                TypedAutomationActionRunEntity(
                    account = account,
                    entry = entry,
                    executionIdentity = stored.executionIdentity,
                    actionKind = "HOME_QUEST",
                    payloadJson = encoded.json,
                    actionFingerprint = encoded.fingerprint,
                    status = TypedAutomationActionStatus.PREPARED,
                    leaseToken = "prepared-worker",
                    createdAt = now,
                    updatedAt = now,
                ),
            )
            entities.flush()
        }
    }

    private fun persistPrimaryParty(account: HofAccountEntity, now: Instant): Long {
        val character = CharacterEntity(
            account = account,
            hofCharacterId = "char-1",
            name = "테스트 캐릭터",
            job = "Knight",
            updatedAt = now,
        )
        entities.persist(character)
        val pattern = CharacterPatternSlotEntity(
            character = character,
            slotCode = "1",
            label = "기본",
            canLoad = true,
        )
        entities.persist(pattern)
        val preset = PartyPresetEntity(
            account = account,
            name = "대표 파티",
            createdAt = now,
            updatedAt = now,
            isPrimary = true,
        )
        entities.persist(preset)
        entities.flush()
        entities.persist(PartyPresetMemberEntity(preset, 0, character, pattern))
        return preset.id
    }

    private fun reissueSession(accountId: Long) {
        val account = requireNotNull(
            TransactionTemplate(transactions).execute { entities.find(HofAccountEntity::class.java, accountId) },
        )
        refreshTokens.issue(account, AuthClientType.NATIVE.name)
    }

    private fun consumeNextWake(accountId: Long, minAdvance: Duration = Duration.ZERO) {
        val next = jdbc.queryForObject(
            "select min(available_at) from automation_outbox where account_id = ? and topic = ? and published_at is null",
            java.time.OffsetDateTime::class.java,
            accountId,
            AutomationOutboxService.WAKEUP_TOPIC,
        )?.toInstant()
        assertNotNull(next, "계정 $accountId 에 소비할 후속 wakeup이 예약되어 있어야 한다.")
        clock.fix(maxOf(clock.now().plus(minAdvance), next))
        val before = outboxTransport.payloads.size
        publisher.publishBatch()
        assertTrue(outboxTransport.payloads.size > before, "후속 wakeup이 실제로 소비되어야 한다.")
    }

    private fun actionRuns(accountId: Long): List<Map<String, Any?>> = jdbc.queryForList(
        "select status, submitted_at, execution_identity, last_error from typed_automation_action_runs where account_id = ? order by id",
        accountId,
    )

    private fun convergenceResult(accountId: Long): String? = jdbc.queryForList(
        """
        select c.result from automation_action_convergences c
        join automation_action_attempts a on a.id = c.attempt_id
        where a.account_id = ?
        order by a.id desc
        """.trimIndent(),
        String::class.java,
        accountId,
    ).firstOrNull()

    private fun currentLeaseToken(accountId: Long): String? = jdbc.queryForObject(
        "select lease_token from typed_automation_runtime_states where account_id = ?",
        String::class.java,
        accountId,
    )

    private fun runningWorkCount(accountId: Long): Int = requireNotNull(
        jdbc.queryForObject(
            "select count(*) from automation_work_sessions where account_id = ? and status = 'RUNNING'",
            Int::class.java,
            accountId,
        ),
    )

    private fun parseHomeQuests(ids: List<String>): List<HomeQuest> {
        val url = "https://hof.zerosic.com/index.php?menu=quest2"
        val html = renderHomePage(ids, emptySet())
        return HomePageParser().parse(HomeMode.HOME, html, url, HofFormParser().parse(html, url)).quests
    }

    private data class UnionHomeFixture(
        val accountId: Long,
        val unionEntryId: Long,
        val homeEntryId: Long?,
        val presetId: Long,
        val refreshToken: String,
    )

    private data class HomeOnlyFixture(
        val accountId: Long,
        val homeEntryId: Long,
        val refreshToken: String,
    )

    private class FishingGateway : HofGateway {
        val actions = mutableListOf<String>()

        override fun execute(accountId: Long, request: HofRequest, cookies: Map<String, String>): HofHttpResponse {
            val body = when {
                request.method == HofHttpMethod.POST && request.url.endsWith("?menu=fishing") -> {
                    val action = request.formFields.keys.single { it == "FStart" || it == "FCatch" }
                    actions += action
                    fixture(if (action == "FStart") "waiting" else "caught")
                }
                request.method == HofHttpMethod.GET && request.url.endsWith("?menu=fishing") ->
                    if ("FCatch" in actions) fixture("reset").replace("18회", "0회") else fixture("reset")
                request.method == HofHttpMethod.GET && request.url.endsWith("?hunt") ->
                    completeHuntPage()
                else -> error("예상하지 않은 낚시 시나리오 요청: ${request.method} ${request.url}")
            }
            return HofHttpResponse(200, request.url, STATUS_HEADER + body, emptyMap())
        }

        private fun fixture(name: String) =
            requireNotNull(javaClass.getResource("/fixtures/town/fishing/$name.html")).readText()
    }

    private class FishingWithObstructionBattleGateway : HofGateway {
        val fishingActions = mutableListOf<String>()
        val patternPosts = mutableListOf<HofRequest>()
        val battlePosts = mutableListOf<HofRequest>()
        private var battleActive = false
        private var exhausted = false

        override fun execute(accountId: Long, request: HofRequest, cookies: Map<String, String>): HofHttpResponse {
            val body = when {
                request.method == HofHttpMethod.POST && request.url.contains("?char=") -> {
                    patternPosts += request
                    patternLoadSuccessBody(request.formFields.getValue("patternno"))
                }
                request.method == HofHttpMethod.POST && request.url.endsWith("?menu=fishing") -> {
                    val action = request.formFields.keys.single { it == "FStart" || it == "FCatch" }
                    fishingActions += action
                    if (action == "FStart") {
                        fixture("waiting")
                    } else {
                        battleActive = true
                        exhausted = true
                        fixture("caught").substringBefore("<form") + FISHING_MONSTER_HTML + "</main>"
                    }
                }
                request.method == HofHttpMethod.POST && request.url.contains("common=fishing_12") -> {
                    battlePosts += request
                    battleActive = false
                    BATTLE_VICTORY_BODY
                }
                request.method == HofHttpMethod.GET && request.url.endsWith("?menu=fishing") -> when {
                    battleActive -> FISHING_MONSTER_HTML
                    exhausted -> fixture("reset").replace("18회", "0회")
                    else -> fixture("reset")
                }
                request.method == HofHttpMethod.GET && request.url.endsWith("?hunt") ->
                    completeHuntPage(if (battleActive) "<a href='index.php?common=fishing_12'>Fishing- 악어</a>" else "")
                else -> error("예상하지 않은 낚시 전투 시나리오 요청: ${request.method} ${request.url}")
            }
            return HofHttpResponse(200, request.url, STATUS_HEADER + body, emptyMap())
        }

        private fun fixture(name: String) =
            requireNotNull(javaClass.getResource("/fixtures/town/fishing/$name.html")).readText()
    }

    private class UnionAndHomeGateway(
        private val questIds: List<String>,
        private val failPatternLoad: Boolean = false,
        private val loseBattleResponse: Boolean = false,
        private val captchaOnBattle: Boolean = false,
        var unionMapPresent: Boolean = true,
    ) : HofGateway {
        val patternPosts = CopyOnWriteArrayList<HofRequest>()
        val battlePosts = CopyOnWriteArrayList<HofRequest>()
        val acceptedHomeQuests = CopyOnWriteArrayList<String>()

        override fun execute(accountId: Long, request: HofRequest, cookies: Map<String, String>): HofHttpResponse {
            val body = when {
                request.method == HofHttpMethod.POST && request.url.contains("?char=") -> {
                    patternPosts += request
                    if (failPatternLoad) throw IOException("패턴 불러오기 통신 실패")
                    patternLoadSuccessBody(request.formFields.getValue("patternno"))
                }
                request.method == HofHttpMethod.POST && request.url.contains("union=0003") -> {
                    battlePosts += request
                    if (captchaOnBattle) {
                        "<div>자경단에서 통행증을 발급받아주세요.</div>"
                    } else if (loseBattleResponse) {
                        throw IOException("전투 직접 응답 유실")
                    } else {
                        BATTLE_VICTORY_BODY
                    }
                }
                request.method == HofHttpMethod.GET && request.url.endsWith("?hunt") -> {
                    val unionLink = if (unionMapPresent) "<a href='index.php?union=0003'>도적소탕</a>" else ""
                    completeHuntPage("<div>Union Monster</div>$unionLink")
                }
                request.method == HofHttpMethod.GET && request.url.contains("menu=quest2") -> {
                    val action = request.formFields["action"]
                    val no = request.formFields["no"]
                    if (action == "get" && no != null) {
                        acceptedHomeQuests += no
                    }
                    renderHomePage(questIds, acceptedHomeQuests.toSet())
                }
                else -> error("예상하지 않은 시나리오 요청: ${request.method} ${request.url}")
            }
            return HofHttpResponse(200, request.url, STATUS_HEADER + body, emptyMap())
        }
    }

    companion object {
        private const val STATUS_HEADER = """<table id="menu2"><tr><td>《테스트》테스트</td><td>Funds : $ 1<br>Work : Nothing</td><td>Time : 100/100<br>Auction : Nothing</td></tr></table>"""

        private const val FISHING_MONSTER_HTML =
            """<font color="red">낚시터에 나타난 몬스터 때문에 낚시가 불가능합니다! 전투를 끝내면 됩니다.</font>
            <a href="?menu=hunt&amp;common=fishing_12">전투</a>
            <form method="post"><input type="submit" name="do" value="낚시를 시작한다"></form>"""

        private const val BATTLE_VICTORY_BODY =
            """<h2>Show Detail( 1 turns. )</h2><h1>《테스트》테스트은(는) 승리했다!</h1>
            <div>남은 HP : 0/100 생존자 : 0/1 총 데미지 : 0</div>
            <div>남은 HP : 100/100 생존자 : 1/1 총 데미지 : 100 턴 : 1/100 획득 경험치 : 1 획득 Funds : $ 1</div>"""

        private fun completeHuntPage(extra: String = ""): String =
            """<div id="contents"><div id="mapgroup1"><a href="index.php?common=0001">일반 맵</a></div>$extra</div>
            <div id="foot"><h5>Copy Right fixture</h5><h6>H.O.F Korean Ver fixture</h6><img src="image/zerohof.gif"></div>"""

        private fun patternLoadSuccessBody(slot: String): String =
            """<form action="?char=char-1">
                <input name="patternno" value="$slot"><input name="loadpattern" value="LOAD">
                <input name="judge0" value="always"><input name="quantity0" value="0"><input name="skill0" value="attack">
                <input name="position" value="front" checked><input name="position" value="back">
                <select name="guard"><option value="none" selected>없음</option></select>
            </form>"""

        private fun renderHomePage(ids: List<String>, accepted: Set<String>): String =
            ids.joinToString("") { id ->
                val heading = if (id !in accepted) "수락 가능한 작업 목록" else "진행중인 작업 목록"
                val action = if (id in accepted) "-" else "<a href='?menu=quest2&amp;action=get&amp;no=$id'>수락</a>"
                """<h4>$heading</h4><table><tr><td>[$id] 자택 작업 $id</td><td>미션 0/1</td><td>-</td><td>-</td><td>$action</td></tr></table>"""
            }
    }
}
