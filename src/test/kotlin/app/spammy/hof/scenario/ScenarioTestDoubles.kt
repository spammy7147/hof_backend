package app.spammy.hof.scenario

import app.spammy.hof.automation.kafka.AutomationWakeupConsumer
import app.spammy.hof.automation.outbox.AutomationOutboxEntity
import app.spammy.hof.automation.outbox.AutomationOutboxService
import app.spammy.hof.automation.outbox.AutomationOutboxTransport
import app.spammy.hof.captcha.service.CaptchaPassValidObservedEvent
import app.spammy.hof.common.time.TimeProvider
import app.spammy.hof.external.client.HofGateway
import app.spammy.hof.external.model.HofBattleResult
import app.spammy.hof.external.model.HofHttpResponse
import app.spammy.hof.external.model.HofRequest
import app.spammy.hof.external.parser.BattleResultParser
import com.sun.net.httpserver.HttpExchange
import com.sun.net.httpserver.HttpServer
import java.net.InetSocketAddress
import java.time.Duration
import java.time.Instant
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit.SECONDS
import java.util.concurrent.atomic.AtomicReference
import org.springframework.core.Ordered
import org.springframework.core.annotation.Order
import org.springframework.transaction.event.TransactionPhase
import org.springframework.transaction.event.TransactionalEventListener

/**
 * 시나리오 테스트마다 외부 HOF HTTP 경계를 위임하는 공유 라우팅 게이트웨이다.
 * 대역이 지정되지 않은 상태에서 외부 요청이 발생하면 즉시 실패한다.
 */
class RoutingTestHofGateway : HofGateway {
    private val delegate = AtomicReference<HofGateway?>(null)

    fun routeTo(gateway: HofGateway) {
        delegate.set(gateway)
    }

    fun routeTo(handler: (accountId: Long, request: HofRequest, cookies: Map<String, String>) -> HofHttpResponse) {
        delegate.set(
            object : HofGateway {
                override fun execute(
                    accountId: Long,
                    request: HofRequest,
                    cookies: Map<String, String>,
                ): HofHttpResponse = handler(accountId, request, cookies)
            },
        )
    }

    fun reset() {
        delegate.set(null)
    }

    override fun execute(accountId: Long, request: HofRequest, cookies: Map<String, String>): HofHttpResponse {
        val current = delegate.get()
            ?: error("테스트 HOF 게이트웨이가 설정되지 않았습니다: ${request.method} ${request.url}")
        return current.execute(accountId, request, cookies)
    }
}

class ObservableBattleResultParser : BattleResultParser() {
    private val observer = ThreadLocal<() -> Unit>()

    fun observeParse(onParse: () -> Unit, action: () -> Unit) {
        observer.set(onParse)
        try {
            action()
        } finally {
            observer.remove()
        }
    }

    override fun parseAll(html: String, playerName: String?, baseUrl: String): List<HofBattleResult> {
        observer.get()?.invoke()
        return super.parseAll(html, playerName, baseUrl)
    }
}

/**
 * 고정 시계(`fix`)와 스레드별 시각 오버라이드(`at`)를 함께 지원하는 테스트 시계다.
 * 고정값이 설정되지 않은 기본 상태에서는 시스템 UTC 시각을 반환한다.
 */
class TestTimeProvider : TimeProvider {
    private val fixed = AtomicReference<Instant?>(null)
    private val threadOverride = ThreadLocal<Instant>()

    override fun now(): Instant = threadOverride.get() ?: fixed.get() ?: Instant.now()

    fun fix(instant: Instant) {
        fixed.set(instant)
    }

    fun advance(duration: Duration): Instant {
        val next = now().plus(duration)
        fixed.set(next)
        return next
    }

    fun <T> at(instant: Instant, action: () -> T): T {
        val previous = threadOverride.get()
        threadOverride.set(instant)
        return try {
            action()
        } finally {
            if (previous == null) threadOverride.remove() else threadOverride.set(previous)
        }
    }

    fun reset() {
        fixed.set(null)
        threadOverride.remove()
    }
}

/**
 * Spring 애플리케이션 컨텍스트 수명주기에 맞춰 한 번만 기동되는 로컬 Zot 스텁 서버다.
 * 매 테스트 전 `reset()`으로 등록된 아티팩트와 핸들러만 비우고 서버 소켓은 유지한다.
 */
class TestZotServer : AutoCloseable {
    private val handlers = ConcurrentHashMap<String, (HttpExchange) -> Unit>()
    private val server: HttpServer = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0).apply {
        createContext("/") { exchange ->
            exchange.use {
                val handler = handlers[it.requestURI.path]
                if (handler != null) {
                    handler(it)
                } else {
                    it.sendResponseHeaders(404, -1)
                }
            }
        }
        start()
    }

    val baseUrl: String
        get() = "http://127.0.0.1:${server.address.port}"

    fun registerAndroidBlob(
        sha256: String,
        content: ByteArray,
        advertisedSize: Long = content.size.toLong(),
    ) {
        registerBlob(repository = ANDROID_REPOSITORY, digest = "sha256:${sha256.lowercase()}", content = content, advertisedSize = advertisedSize)
    }

    fun registerBlob(
        repository: String,
        digest: String,
        content: ByteArray,
        advertisedSize: Long = content.size.toLong(),
    ) {
        registerHandler("/v2/$repository/blobs/$digest") { exchange ->
            when (exchange.requestMethod) {
                "HEAD" -> {
                    exchange.responseHeaders.set("Content-Length", advertisedSize.toString())
                    exchange.sendResponseHeaders(200, -1)
                }
                "GET" -> {
                    exchange.sendResponseHeaders(200, content.size.toLong())
                    exchange.responseBody.write(content)
                }
                else -> exchange.sendResponseHeaders(405, -1)
            }
        }
    }

    fun registerHandler(path: String, handler: (HttpExchange) -> Unit) {
        handlers[path] = handler
    }

    fun reset() {
        handlers.clear()
    }

    override fun close() {
        server.stop(0)
    }

    companion object {
        const val PUBLISH_TOKEN = "scenario-release-publisher"
        const val ANDROID_REPOSITORY = "hof-app-android"
    }
}

/**
 * 테스트 컨텍스트에서 자동화 깨우기 outbox 행을 동기적으로 소비자에게 전달하는 로컬 전송 어댑터다.
 */
class TestAutomationOutboxTransport(
    private val consumer: AutomationWakeupConsumer,
) : AutomationOutboxTransport {
    private val publishedPayloads = CopyOnWriteArrayList<String>()

    override val supportedTopics: Set<String> = setOf(AutomationOutboxService.WAKEUP_TOPIC)

    val payloads: List<String>
        get() = publishedPayloads.toList()

    override fun publish(row: AutomationOutboxEntity) {
        publishedPayloads += row.payload
        var acknowledged = false
        consumer.consume(row.payload) { acknowledged = true }
        check(acknowledged) { "작업 소비자가 메시지를 확인하지 못했다" }
    }

    fun reset() {
        publishedPayloads.clear()
    }
}

/**
 * 통행증 커밋 직후 경합 지점을 동기화하기 위한 테스트 전용 이벤트 게이트다.
 * 등록된 계정이 없으면 아무 작업도 하지 않는다.
 */
class PassCommitGates {
    private val gates = ConcurrentHashMap<Long, Gate>()

    fun expect(accountId: Long): Gate = Gate().also { gates[accountId] = it }

    fun reset() {
        gates.values.forEach { it.proceed.countDown() }
        gates.clear()
    }

    @Order(Ordered.HIGHEST_PRECEDENCE)
    @TransactionalEventListener(phase = TransactionPhase.AFTER_COMMIT)
    fun awaitRowLock(event: CaptchaPassValidObservedEvent) {
        val gate = gates.remove(event.accountId) ?: return
        gate.reached.countDown()
        check(gate.proceed.await(10, SECONDS))
    }

    class Gate {
        val reached = CountDownLatch(1)
        val proceed = CountDownLatch(1)
    }
}
