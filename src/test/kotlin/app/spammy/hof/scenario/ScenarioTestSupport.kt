package app.spammy.hof.scenario

import app.spammy.hof.auth.service.AuthRateLimiter
import app.spammy.hof.automation.service.AutomationProgressTelemetry
import app.spammy.hof.character.service.SessionPatternLoadTracker
import app.spammy.hof.external.client.HofRequestGovernor
import app.spammy.hof.status.service.DeferredHomeObservations
import app.spammy.hof.town.common.service.AccountHofMutationFence
import org.junit.jupiter.api.BeforeEach
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc
import org.springframework.context.annotation.Import
import org.springframework.test.context.ActiveProfiles
import org.springframework.test.context.ContextConfiguration
import org.springframework.test.web.servlet.MockMvc
import tools.jackson.databind.ObjectMapper

/**
 * 모든 백엔드 시나리오 테스트가 단 하나의 Spring `ApplicationContext`를 공유하고,
 * 매 테스트 시작 전에 DB와 모든 외부 경계 대역·인메모리 상태를 초기화하도록 보장하는 공통 기반 클래스다.
 */
@SpringBootTest
@ActiveProfiles("test")
@AutoConfigureMockMvc
@ContextConfiguration(initializers = [ScenarioTestContextInitializer::class])
@Import(ScenarioTestConfig::class)
abstract class ScenarioTestSupport {
    @Autowired
    protected lateinit var mvc: MockMvc

    @Autowired
    protected lateinit var mapper: ObjectMapper

    @Autowired
    protected lateinit var hofGateway: RoutingTestHofGateway

    @Autowired
    protected lateinit var clock: TestTimeProvider

    @Autowired
    protected lateinit var zotServer: TestZotServer

    @Autowired
    protected lateinit var outboxTransport: TestAutomationOutboxTransport

    @Autowired
    protected lateinit var passCommitGates: PassCommitGates

    @Autowired
    private lateinit var databaseCleaner: ScenarioDatabaseCleaner

    @Autowired
    private lateinit var deferredHomeObservations: DeferredHomeObservations

    @Autowired
    private lateinit var authRateLimiter: AuthRateLimiter

    @Autowired
    private lateinit var requestGovernor: HofRequestGovernor

    @Autowired
    private lateinit var sessionPatternLoadTracker: SessionPatternLoadTracker

    @Autowired
    private lateinit var accountHofMutationFence: AccountHofMutationFence

    @Autowired
    private lateinit var automationProgressTelemetry: AutomationProgressTelemetry

    @BeforeEach
    fun resetScenarioEnvironment() {
        passCommitGates.reset()
        hofGateway.reset()
        deferredHomeObservations.clearPending()
        databaseCleaner.clean()
        authRateLimiter.reset()
        requestGovernor.reset()
        sessionPatternLoadTracker.reset()
        accountHofMutationFence.reset()
        automationProgressTelemetry.reset()
        clock.reset()
        zotServer.reset()
        outboxTransport.reset()
    }
}
