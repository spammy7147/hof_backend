package app.spammy.hof.scenario

import app.spammy.hof.automation.kafka.AutomationWakeupConsumer
import app.spammy.hof.automation.kafka.KafkaAutomationWakeupAdapter
import app.spammy.hof.automation.lease.AccountAutomationLeaseService
import app.spammy.hof.automation.outbox.AutomationConsumedEventService
import app.spammy.hof.automation.outbox.AutomationOutboxService
import app.spammy.hof.automation.outbox.AutomationOutboxTransport
import app.spammy.hof.automation.port.AutomationWakeupPort
import app.spammy.hof.automation.service.UnifiedAutomationRunner
import app.spammy.hof.common.time.TimeProvider
import javax.sql.DataSource
import org.springframework.boot.test.context.TestConfiguration
import org.springframework.context.ApplicationContextInitializer
import org.springframework.context.ConfigurableApplicationContext
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Primary
import org.springframework.context.event.ContextClosedEvent
import org.springframework.core.env.MapPropertySource
import tools.jackson.databind.ObjectMapper

/**
 * 공유 시나리오 테스트 컨텍스트 기동 시 로컬 Zot 스텁 서버를 한 번 시작하고 동적 주소를 주입한다.
 * 컨텍스트 종료 시점에 맞춰 서버를 닫아 테스트 클래스별 `@AfterAll` 종료로 인한 누수·오염을 막는다.
 */
class ScenarioTestContextInitializer : ApplicationContextInitializer<ConfigurableApplicationContext> {
    override fun initialize(applicationContext: ConfigurableApplicationContext) {
        val zotServer = TestZotServer()
        applicationContext.beanFactory.registerSingleton("testZotServer", zotServer)
        applicationContext.addApplicationListener { event ->
            if (event is ContextClosedEvent && event.applicationContext === applicationContext) {
                zotServer.close()
            }
        }
        applicationContext.environment.propertySources.addFirst(
            MapPropertySource(
                "scenarioTestProperties",
                mapOf("hof.app-release.zot.base-url" to zotServer.baseUrl),
            ),
        )
    }
}

/**
 * 모든 백엔드 시나리오 테스트가 공유하는 단일 Spring 컨텍스트용 외부 경계 대역 설정이다.
 */
@TestConfiguration(proxyBeanMethods = false)
class ScenarioTestConfig {
    @Bean
    @Primary
    fun routingTestHofGateway(): RoutingTestHofGateway = RoutingTestHofGateway()

    @Bean
    @Primary
    fun observableBattleResultParser(): ObservableBattleResultParser = ObservableBattleResultParser()

    @Bean
    @Primary
    fun testTimeProvider(): TestTimeProvider = TestTimeProvider()

    @Bean
    @Primary
    fun durableWakeups(outbox: AutomationOutboxService): AutomationWakeupPort =
        KafkaAutomationWakeupAdapter(outbox)

    @Bean
    @Primary
    fun testAutomationOutboxTransport(
        mapper: ObjectMapper,
        consumed: AutomationConsumedEventService,
        lease: AccountAutomationLeaseService,
        runner: UnifiedAutomationRunner,
        clock: TimeProvider,
    ): TestAutomationOutboxTransport = TestAutomationOutboxTransport(
        AutomationWakeupConsumer(mapper, consumed, lease, runner, clock),
    )

    @Bean
    fun passCommitGates(): PassCommitGates = PassCommitGates()

    @Bean
    fun scenarioDatabaseCleaner(dataSource: DataSource): ScenarioDatabaseCleaner =
        ScenarioDatabaseCleaner(dataSource)
}
