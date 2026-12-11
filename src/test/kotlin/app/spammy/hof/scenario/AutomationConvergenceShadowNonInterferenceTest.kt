package app.spammy.hof.scenario

import app.spammy.hof.automation.convergence.ActionConvergenceResult
import app.spammy.hof.automation.convergence.AutomationActionEvidence
import app.spammy.hof.automation.convergence.AutomationActionKind
import app.spammy.hof.automation.convergence.AutomationConvergenceMode
import app.spammy.hof.automation.convergence.AutomationConvergenceProperties
import app.spammy.hof.automation.convergence.AutomationConvergenceRollout
import app.spammy.hof.automation.convergence.AutomationConvergenceShadowRecorder
import app.spammy.hof.automation.convergence.ConvergenceDirective
import app.spammy.hof.automation.convergence.DefaultActionEvidencePolicies
import app.spammy.hof.automation.convergence.DefaultAutomationActionConvergenceModule
import app.spammy.hof.automation.convergence.DefaultAutomationConvergenceShadowEvaluator
import app.spammy.hof.automation.convergence.DurableShadowEvaluation
import app.spammy.hof.automation.convergence.HomeQuestObservedState
import app.spammy.hof.automation.convergence.InMemoryConvergenceStore
import app.spammy.hof.automation.convergence.LegacyConvergenceDecision
import app.spammy.hof.automation.convergence.ProductionActionEvidenceInterpreter
import app.spammy.hof.automation.convergence.ProductionEvidenceShapes
import app.spammy.hof.automation.convergence.StoredActionConvergenceSelectionFactory
import app.spammy.hof.automation.entity.AutomationType
import app.spammy.hof.automation.service.AmbiguousActionResolution
import app.spammy.hof.automation.service.AutomationActionDescriptor
import app.spammy.hof.automation.service.AutomationActionLifecycleModule
import app.spammy.hof.automation.service.AutomationResultCoordinator
import app.spammy.hof.automation.service.HomeQuestAutomationActionType
import app.spammy.hof.automation.service.ManagedAutomationAction
import app.spammy.hof.automation.service.SharedBattleCooldownService
import app.spammy.hof.automation.service.StoredTypedActionPayload
import app.spammy.hof.automation.service.StoredTypedAutomationAction
import app.spammy.hof.automation.service.TypedAutomationExecution
import app.spammy.hof.common.time.TimeProvider
import app.spammy.hof.town.home.model.HomeQuestState
import java.time.Instant
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import org.junit.jupiter.api.Test
import org.mockito.Mockito

/**
 * 별도 Spring 컨텍스트를 추가 부팅하지 않고 운영 기본값인 SHADOW 모드와 LEGACY/ACTIVE 모드의
 * 수렴 경계 계약을 직접 검증한다.
 */
class AutomationConvergenceShadowNonInterferenceTest {
    private val fixedNow = Instant.parse("2026-09-05T03:00:00Z")

    @Test
    fun `운영 기본 수렴 모드는 SHADOW이며 추가 HOF POST와 중복 투영 없이 shadow 비교만 기록한다`() {
        val defaultProperties = AutomationConvergenceProperties()
        assertEquals(AutomationConvergenceMode.SHADOW, defaultProperties.mode)
        assertTrue(defaultProperties.automationPostsEnabled)

        val harness = CoordinatorHarness(AutomationConvergenceMode.SHADOW, fixedNow)
        val draft = homeAcceptDraft("shadow-exec-1")
        val managed = CountingManagedAction(draft)

        val selection = assertNotNull(harness.coordinator.newSelection(draft))
        assertNull(harness.coordinator.prepare(ACCOUNT_ID, selection, retryUnsubmitted = false))
        assertNull(harness.coordinator.resumeDue(ACCOUNT_ID))

        val execution = managed.execute()
        val evidence = assertNotNull(harness.coordinator.directEvidence(selection, execution, fixedNow))
        val applied = assertIs<AutomationResultCoordinator.DirectResult.Accepted>(
            harness.coordinator.applyDirect(managed, execution, evidence, attemptId = null),
        )
        harness.coordinator.finishDirect(ACCOUNT_ID, selection.stored, evidence, attemptId = null, domain = applied.execution)

        assertEquals(1, managed.remoteSubmitCount, "SHADOW 모드에서 추가 HOF POST가 발생하면 안 된다.")
        assertEquals(1, managed.legacyProjectionCount, "SHADOW 모드에서는 기존 투영이 정확히 1회만 실행되어야 한다.")
        assertEquals(0, managed.policyProjectionCount, "SHADOW 모드에서 정책 투영이 중복 실행되면 안 된다.")
        assertEquals(0, managed.resolvedProjectionCount)
        assertNull(
            harness.productionStore.get(ACCOUNT_ID, draft.executionIdentity),
            "SHADOW 모드는 production convergence store에 행을 기록하지 않아야 한다.",
        )

        val recorded = harness.shadowRecords.single()
        assertEquals(AutomationActionKind.HOME_ACCEPT, recorded.actionKind)
        assertEquals(ActionConvergenceResult.APPLIED, recorded.newResult)
        assertEquals(LegacyConvergenceDecision.APPLIED, recorded.legacyDecision)
        assertFalse(recorded.resultDiffers)

        // 동일 실행 식별자의 중복 관측은 무시되어 중복 shadow 기록을 만들지 않는다.
        assertNull(
            harness.shadowEvaluator.observe(
                ACCOUNT_ID,
                draft.executionIdentity,
                evidence,
                LegacyConvergenceDecision.APPLIED,
            ),
        )
        assertEquals(1, harness.shadowRecords.size)
        assertEquals(1, managed.remoteSubmitCount)
    }

    @Test
    fun `SHADOW 모드의 지연 응답과 보류 판정도 production store를 건드리지 않고 추가 제출을 일으키지 않는다`() {
        var currentTime = fixedNow
        val harness = CoordinatorHarness(AutomationConvergenceMode.SHADOW, fixedNow) { currentTime }
        val draft = homeAcceptDraft("shadow-held-late")
        val selection = assertNotNull(harness.coordinator.newSelection(draft))
        val evidenceSelection = assertNotNull(selection.evidence)

        harness.shadowEvaluator.selected(ACCOUNT_ID, evidenceSelection)
        harness.shadowEvaluator.observe(
            ACCOUNT_ID,
            draft.executionIdentity,
            AutomationActionEvidence.IncompleteObservation(currentTime, "직접 응답 확인 대기"),
            LegacyConvergenceDecision.RECONCILING,
        )
        currentTime = fixedNow.plusSeconds(125)
        harness.shadowEvaluator.observe(
            ACCOUNT_ID,
            draft.executionIdentity,
            AutomationActionEvidence.SameState(currentTime, evidenceSelection.baselineFingerprint),
            LegacyConvergenceDecision.HELD,
        )
        assertEquals(ActionConvergenceResult.HELD, harness.shadowRecords.last().newResult)

        // 뒤늦은 직접 적용 응답 도착 시 SHADOW 기록만 APPLIED로 보정하고 production store는 무변경 유지
        val late = harness.shadowEvaluator.observe(
            ACCOUNT_ID,
            draft.executionIdentity,
            AutomationActionEvidence.DirectApplied(fixedNow, "home-applied"),
            LegacyConvergenceDecision.APPLIED,
        )
        assertEquals(ActionConvergenceResult.APPLIED, assertNotNull(late).newResult)
        assertNull(harness.productionStore.get(ACCOUNT_ID, draft.executionIdentity))
        assertNull(harness.productionStore.activeBattleGate(ACCOUNT_ID))
    }

    @Test
    fun `LEGACY-SHADOW-ACTIVE 모드는 각자 계약에 맞는 투영과 저장소에만 기록한다`() {
        val modes = listOf(
            AutomationConvergenceMode.LEGACY,
            AutomationConvergenceMode.SHADOW,
            AutomationConvergenceMode.ACTIVE,
        )
        for (mode in modes) {
            val harness = CoordinatorHarness(mode, fixedNow)
            val draft = homeAcceptDraft("mode-${mode.name.lowercase()}")
            val managed = CountingManagedAction(draft)

            val selection = assertNotNull(harness.coordinator.newSelection(draft))
            val directive = harness.coordinator.prepare(ACCOUNT_ID, selection, retryUnsubmitted = false)
            val attemptId = (directive as? ConvergenceDirective.Submit)?.attemptId

            val execution = managed.execute()
            val evidence = assertNotNull(harness.coordinator.directEvidence(selection, execution, fixedNow))
            val direct = assertIs<AutomationResultCoordinator.DirectResult.Accepted>(
                harness.coordinator.applyDirect(managed, execution, evidence, attemptId),
            )
            harness.coordinator.finishDirect(ACCOUNT_ID, selection.stored, evidence, attemptId, direct.execution)

            assertEquals(1, managed.remoteSubmitCount, "$mode 모드에서 원격 제출은 정확히 1회여야 한다.")
            when (mode) {
                AutomationConvergenceMode.LEGACY -> {
                    assertNull(directive)
                    assertEquals(1, managed.legacyProjectionCount)
                    assertEquals(0, managed.policyProjectionCount)
                    assertNull(harness.productionStore.get(ACCOUNT_ID, draft.executionIdentity))
                    assertTrue(harness.shadowRecords.isEmpty())
                }
                AutomationConvergenceMode.SHADOW -> {
                    assertNull(directive)
                    assertEquals(1, managed.legacyProjectionCount)
                    assertEquals(0, managed.policyProjectionCount)
                    assertNull(harness.productionStore.get(ACCOUNT_ID, draft.executionIdentity))
                    assertEquals(1, harness.shadowRecords.size)
                }
                AutomationConvergenceMode.ACTIVE -> {
                    assertIs<ConvergenceDirective.Submit>(directive)
                    assertEquals(0, managed.legacyProjectionCount)
                    assertEquals(1, managed.policyProjectionCount)
                    assertEquals(
                        ActionConvergenceResult.APPLIED,
                        assertNotNull(harness.productionStore.get(ACCOUNT_ID, draft.executionIdentity)).result,
                    )
                    assertTrue(harness.shadowRecords.isEmpty())
                }
            }
        }
    }

    private fun homeAcceptDraft(executionIdentity: String): StoredTypedAutomationAction =
        StoredTypedAutomationAction(
            entryId = 10L,
            executionIdentity = executionIdentity,
            payload = StoredTypedActionPayload.HomeQuest(
                questId = "home-quest-a",
                actionId = "action-get-a",
                action = HomeQuestAutomationActionType.ACCEPT,
            ),
            settingsRevision = 1L,
        )

    private class CoordinatorHarness(
        mode: AutomationConvergenceMode,
        initialTime: Instant,
        nowSupplier: () -> Instant = { initialTime },
    ) {
        private val clock = TimeProvider(nowSupplier)
        val productionStore = InMemoryConvergenceStore()
        val shadowRecords = mutableListOf<DurableShadowEvaluation>()
        val shadowEvaluator = DefaultAutomationConvergenceShadowEvaluator(
            timeProvider = clock,
            recorder = AutomationConvergenceShadowRecorder(shadowRecords::add),
            productionStore = productionStore,
        )
        private val convergenceModule = DefaultAutomationActionConvergenceModule(productionStore, clock)
        val coordinator = AutomationResultCoordinator(
            actionLifecycleModule = Mockito.mock(AutomationActionLifecycleModule::class.java),
            sharedBattleCooldowns = Mockito.mock(SharedBattleCooldownService::class.java),
            convergenceModule = convergenceModule,
            convergenceSelectionFactory = StoredActionConvergenceSelectionFactory(),
            timeProvider = clock,
            rollout = AutomationConvergenceRollout(AutomationConvergenceProperties(mode = mode)),
            shadowEvaluator = shadowEvaluator,
            evidenceInterpreter = ProductionActionEvidenceInterpreter(DefaultActionEvidencePolicies()),
        )
    }

    private class CountingManagedAction(
        override val storedAction: StoredTypedAutomationAction,
    ) : ManagedAutomationAction {
        var remoteSubmitCount = 0
            private set
        var legacyProjectionCount = 0
            private set
        var policyProjectionCount = 0
            private set
        var resolvedProjectionCount = 0
            private set

        override val descriptor = AutomationActionDescriptor(
            source = AutomationType.HOME_QUEST,
            storageKind = "HOME_QUEST",
            actionKind = "HOME_QUEST",
            actionLabel = "자택 작업 수락",
            context = "home-quest-a",
            targetKey = "home-quest-a",
            targetName = "[A] 자택 작업",
        )

        override fun execute(): TypedAutomationExecution {
            remoteSubmitCount += 1
            return TypedAutomationExecution.ActionCompleted(
                observedState = HomeQuestObservedState(
                    fingerprint = "home|ACCEPT|home-quest-a|ACTIVE",
                    present = true,
                    state = HomeQuestState.ACTIVE,
                    actionId = null,
                ),
                responseShapeMaterial = ProductionEvidenceShapes.HOME_RESPONSE,
                sanitizedSnippet = "HomeResponse|targetPresent=true|state=ACTIVE",
                actionSuccessMarker = true,
            )
        }

        override fun applyLegacyExecution(execution: TypedAutomationExecution): TypedAutomationExecution {
            legacyProjectionCount += 1
            return execution
        }

        override fun applyPolicyAcceptedExecution(execution: TypedAutomationExecution): TypedAutomationExecution {
            policyProjectionCount += 1
            return execution
        }

        override fun applyPolicyResolvedExecution(
            execution: TypedAutomationExecution,
            evidence: AutomationActionEvidence,
        ) {
            resolvedProjectionCount += 1
        }

        override fun reconcile(): AmbiguousActionResolution =
            error("이 테스트 경로에서는 재관측을 호출하지 않는다.")
    }

    companion object {
        private const val ACCOUNT_ID = 77L
    }
}
