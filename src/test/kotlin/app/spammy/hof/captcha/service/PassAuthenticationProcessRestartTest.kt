package app.spammy.hof.captcha.service

import app.spammy.hof.HofApplication
import app.spammy.hof.account.entity.HofAccountEntity
import app.spammy.hof.account.entity.HofCookieEntity
import app.spammy.hof.account.repository.AccountQueryRepository
import app.spammy.hof.auth.service.AccountAuthenticationLifecycleService
import app.spammy.hof.auth.service.RefreshTokenService
import app.spammy.hof.captcha.controller.CaptchaController
import app.spammy.hof.captcha.dto.SubmitCaptchaAnswerRequest
import app.spammy.hof.character.entity.CharacterEntity
import app.spammy.hof.common.time.TimeProvider
import app.spammy.hof.external.client.HofGateway
import app.spammy.hof.external.client.HofBinaryGateway
import app.spammy.hof.external.model.*
import jakarta.persistence.EntityManager
import java.net.URLClassLoader
import java.nio.file.Path
import java.time.Duration
import java.time.Instant
import java.util.concurrent.TimeUnit
import kotlin.io.path.exists
import kotlin.io.path.readText
import kotlin.io.path.writeText
import kotlin.random.Random
import kotlin.test.*
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import org.springframework.boot.builder.SpringApplicationBuilder
import org.springframework.boot.test.context.TestConfiguration
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Primary
import org.springframework.core.task.SyncTaskExecutor
import org.springframework.transaction.PlatformTransactionManager
import org.springframework.transaction.support.TransactionTemplate
import tools.jackson.module.kotlin.jacksonObjectMapper

class PassAuthenticationProcessRestartTest {
    @TempDir lateinit var directory: Path

    @Test
    fun `실패 대기 중 JVM 중단과 재로그인도 재확인 시각과 회차를 보존한다`() {
        assertEquals(71, runProcess("retry-seed"))
        assertEquals(0, runProcess("retry-future"))
        val mapper = jacksonObjectMapper()
        val waiting = mapper.readTree(directory.resolve("retry-future.json").readText())
        assertEquals("2026-11-18T01:30:00Z", waiting["nextAuthenticationAt"].asString())
        assertEquals("2026-11-18T01:31:00Z", waiting["nextRefreshAt"].asString())
        assertEquals(1, waiting["posts"].asInt())
        assertEquals(0, waiting["draws"].asInt())
        assertEquals(0, runProcess("retry-due"))
        val recovered = mapper.readTree(directory.resolve("retry-due.json").readText())
        assertEquals(2, recovered["posts"].asInt())
        assertEquals(1, recovered["draws"].asInt())
        assertEquals("GET:home", recovered["requests"][0].asString())
        assertEquals("2026-11-18T03:01:00Z", recovered["nextAuthenticationAt"].asString())
    }

    @Test
    fun `실제 JVM 중단과 재로그인 뒤 미래 예약을 재추첨하거나 인증하지 않는다`() {
        assertEquals(71, runProcess("seed"))
        for (phase in listOf("future", "future-again")) {
            assertEquals(0, runProcess(phase))
            val result = jacksonObjectMapper().readTree(directory.resolve("$phase.json").readText())
            assertEquals("2026-11-18T01:30:00Z", result["nextAuthenticationAt"].asString())
            assertEquals(1, result["posts"].asInt())
            assertEquals(0, result["draws"].asInt())
        }
    }

    @Test
    fun `여러 회차가 지난 JVM 복구는 현재 인증 한 번만 소비하고 다시 시작해도 보존한다`() {
        assertEquals(71, runProcess("seed"))
        assertEquals(0, runProcess("overdue"))
        val mapper = jacksonObjectMapper()
        val result = mapper.readTree(directory.resolve("overdue.json").readText())
        assertEquals(2, result["posts"].asInt())
        assertEquals(1, result["draws"].asInt())
        assertEquals("2026-11-18T09:50:00Z", result["nextAuthenticationAt"].asString())
        assertEquals("GET:home", result["requests"][0].asString())
        assertEquals(0, runProcess("overdue-again"))
        val again = mapper.readTree(directory.resolve("overdue-again.json").readText())
        assertEquals(2, again["posts"].asInt())
        assertEquals(0, again["draws"].asInt())
        assertEquals(result["nextAuthenticationAt"].asString(), again["nextAuthenticationAt"].asString())
    }

    private fun runProcess(phase: String): Int {
        val classpath = generateSequence(javaClass.classLoader) { it.parent }.filterIsInstance<URLClassLoader>()
            .flatMap { it.urLs.asSequence() }.map { Path.of(it.toURI()).toString() }.toList()
            .plus(System.getProperty("java.class.path").split(java.io.File.pathSeparator))
            .distinct().joinToString(java.io.File.pathSeparator)
        val output = directory.resolve("$phase.log").toFile()
        val process = ProcessBuilder(Path.of(System.getProperty("java.home"), "bin", "java").toString(), "-Xmx512m",
            "-cp", classpath, PassAuthenticationRestartProcess::class.java.name, directory.toString(), phase)
            .redirectErrorStream(true).redirectOutput(output).start()
        try {
            assertTrue(process.waitFor(60, TimeUnit.SECONDS), "child timed out: ${output.readText().takeLast(6_000)}")
            return process.exitValue().also { assertTrue(it in setOf(0, 71), output.readText().takeLast(8_000)) }
        } finally {
            if (process.isAlive) process.destroyForcibly().waitFor(5, TimeUnit.SECONDS)
        }
    }
}

internal data class PassRestartHofState(var validUntil: String? = null, var posts: Int = 0)

/** production Spring·JPA·scheduler·인증 경계를 유지하고 외부 HOF·OCR와 시간만 제어한다. */
object PassAuthenticationRestartProcess {
    private val mapper = jacksonObjectMapper()
    private val epoch = Instant.parse("2026-11-18T00:00:00Z")
    private lateinit var directory: Path
    private lateinit var phase: String
    private lateinit var remote: PassRestartHofState
    private var draws = 0
    private var failHome = false
    private val requests = mutableListOf<String>()

    @JvmStatic
    fun main(args: Array<String>) {
        directory = Path.of(args[0])
        phase = args[1]
        remote = if (directory.resolve("hof.json").exists()) {
            mapper.readValue(directory.resolve("hof.json").readText(), PassRestartHofState::class.java)
        } else PassRestartHofState()
        SpringApplicationBuilder(HofApplication::class.java, Remote::class.java).profiles("test").run(
            "--server.port=0", "--logging.level.root=WARN", "--spring.main.banner-mode=off",
            "--hof.automation-convergence.mode=ACTIVE",
            "--spring.datasource.url=jdbc:h2:file:${directory.resolve("database")};MODE=PostgreSQL;DATABASE_TO_LOWER=TRUE;WRITE_DELAY=0",
            "--hof.captcha-auto-solve.enabled=true", "--hof.captcha-auto-solve.base-url=https://ocr.example.test",
            "--hof.captcha-auto-solve.token=aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa", "--hof.captcha-auto-solve.ocr-retry-delay=0ms",
        ).use { context ->
            val clock = context.getBean(RestartClock::class.java)
            val maintenance = context.getBean(CaptchaPassMaintenanceService::class.java)
            val accounts = context.getBean(AccountQueryRepository::class.java)
            val authentication = context.getBean(AccountAuthenticationLifecycleService::class.java)
            if (phase in setOf("seed", "retry-seed")) {
                val entityManager = context.getBean(EntityManager::class.java)
                lateinit var account: HofAccountEntity
                TransactionTemplate(context.getBean(PlatformTransactionManager::class.java)).executeWithoutResult {
                    account = HofAccountEntity(loginId = "pass-restart", encryptedPassword = "fixture", createdAt = clock.now())
                    entityManager.persist(account)
                    entityManager.flush()
                    entityManager.persist(HofCookieEntity(account = account, name = "PHPSESSID", value = "fixture", updatedAt = clock.now()))
                    entityManager.persist(CharacterEntity(account = account, hofCharacterId = "101", name = "테스트", job = "Knight", updatedAt = clock.now()))
                }
                context.getBean(RefreshTokenService::class.java).issue(account, "NATIVE")
                authentication.activate(account.id, newLoginFamily = true)
                maintenance.observe(account.id, menu(clock), clock.now(), clock.now())
                val controller = context.getBean(CaptchaController::class.java)
                val prepared = controller.prepareCurrent(account.id)
                controller.submitAnswer(account.id, prepared.id, SubmitCaptchaAnswerRequest("1234", prepared.preparationVersion))
                check(maintenance.get(account.id).nextAuthenticationAt == epoch.plusSeconds(5_400))
                check(remote.posts == 1)
                if (phase == "retry-seed") {
                    clock.current = epoch.plusSeconds(5_400)
                    failHome = true
                    CaptchaPassMaintenanceScheduler(maintenance,
                        context.getBean(CaptchaPassRenewalCoordinator::class.java), clock, SyncTaskExecutor()).runDue()
                    check(maintenance.get(account.id).nextRefreshAt == epoch.plusSeconds(5_460))
                }
                directory.resolve("seed.json").writeText(mapper.writeValueAsString(mapOf("posts" to remote.posts)))
                Runtime.getRuntime().halt(71)
            }
            val account = accounts.findByLoginId("pass-restart") ?: error("missing persisted account")
            val planned = maintenance.get(account.id).nextAuthenticationAt
            authentication.activate(account.id, newLoginFamily = true)
            check(maintenance.get(account.id).nextAuthenticationAt == planned)
            val scheduler = CaptchaPassMaintenanceScheduler(maintenance,
                context.getBean(CaptchaPassRenewalCoordinator::class.java), clock, SyncTaskExecutor())
            scheduler.recoverOnStartup()
            if (phase.startsWith("future")) {
                maintenance.suspendForAuthentication(account.id)
                check(maintenance.get(account.id).nextAuthenticationAt == planned)
                maintenance.resumeAfterAuthentication(account.id)
                maintenance.setEnabled(account.id, false)
                maintenance.setEnabled(account.id, true)
                scheduler.runDue()
            }
            directory.resolve("$phase.json").writeText(mapper.writeValueAsString(mapOf(
                "nextAuthenticationAt" to maintenance.get(account.id).nextAuthenticationAt?.toString(),
                "nextRefreshAt" to maintenance.get(account.id).nextRefreshAt?.toString(),
                "posts" to remote.posts, "draws" to draws, "requests" to requests,
            )))
        }
    }

    private fun menu(clock: RestartClock): String {
        val remaining = remote.validUntil?.let { Duration.between(clock.now(), Instant.parse(it)).seconds } ?: 0
        return if (remaining <= 0) "<div id='menu'><font color='red'>자경단</font></div>"
            else "<div id='menu'>${remaining / 3_600}:${(remaining % 3_600 / 60).toString().padStart(2, '0')}:${(remaining % 60).toString().padStart(2, '0')}</div>"
    }

    class RestartClock : TimeProvider {
        var current: Instant = epoch.plusSeconds(when (phase) {
            "future" -> 600; "future-again" -> 601; "overdue" -> 30_000; "overdue-again" -> 30_001
            "retry-future" -> 5_410; "retry-due" -> 5_460
            else -> 0
        })
        override fun now(): Instant = current
    }

    @TestConfiguration(proxyBeanMethods = false)
    class Remote {
        @Bean @Primary fun restartClock() = RestartClock()
        @Bean fun passRandom(): Random = object : Random() {
            override fun nextBits(bitCount: Int): Int = 0
            override fun nextLong(from: Long, until: Long): Long {
                check(from == 1_800L && until == 7_201L)
                draws++
                return 5_400L
            }
        }
        @Bean @Primary fun recognizer() = CaptchaImageRecognizer { CaptchaRecognition("1234", "test") }
        @Bean @Primary fun images(): HofBinaryGateway = object : HofBinaryGateway {
            override fun get(accountId: Long, origin: HofRequestOrigin, url: String, cookies: Map<String, String>) =
                HofBinaryResponse(200, url, "image/png", byteArrayOf(1))
        }
        @Bean @Primary fun hof(clock: RestartClock): HofGateway = object : HofGateway {
            override fun execute(accountId: Long, request: HofRequest, cookies: Map<String, String>): HofHttpResponse {
                val police = request.url.contains("menu=police")
                requests += "${request.method}:${if (police) "police" else "home"}"
                if (!police && failHome) {
                    failHome = false
                    throw IllegalStateException("controlled transport failure before restart")
                }
                val body = if (police && request.method == HofHttpMethod.POST) {
                    remote.posts++
                    remote.validUntil = clock.now().plusSeconds(1_800).toString()
                    directory.resolve("hof.json").writeText(mapper.writeValueAsString(remote))
                    "통행증이 발급되었습니다."
                } else if (police && (remote.validUntil?.let(Instant::parse)?.isAfter(clock.now()) != true)) {
                    "<form action='index.php?menu=police' method='post'><img src='captcha.png'><input name='captcha'><input type='submit' value='인증'></form>"
                } else "<a href='index.php?char=101'>테스트</a>"
                return HofHttpResponse(200, request.url, menu(clock) +
                    "<div id='menu2'>Funds : $ 1 Time : 100/100</div>" + body, emptyMap())
            }
        }
    }
}
