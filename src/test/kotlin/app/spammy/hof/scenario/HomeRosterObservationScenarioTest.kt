package app.spammy.hof.scenario

import app.spammy.hof.account.repository.AccountQueryRepository
import app.spammy.hof.account.service.HofAccountService
import app.spammy.hof.auth.dto.TokenResponse
import app.spammy.hof.captcha.entity.CaptchaChallengeEntity
import app.spammy.hof.captcha.repository.CaptchaChallengeRepository
import app.spammy.hof.captcha.service.CaptchaPassStatusRefresher
import app.spammy.hof.captcha.service.CaptchaPassValidObservedEvent
import app.spammy.hof.character.entity.CharacterSyncJobEntity
import app.spammy.hof.character.entity.CharacterSyncJobStatus
import app.spammy.hof.character.entity.CharacterSyncFailureEntity
import app.spammy.hof.character.repository.CharacterSyncFailureCommandRepository
import app.spammy.hof.character.repository.CharacterSyncJobRepository
import app.spammy.hof.common.time.TimeProvider
import app.spammy.hof.external.client.HofGateway
import app.spammy.hof.external.model.HofHttpMethod
import app.spammy.hof.external.model.HofHttpResponse
import app.spammy.hof.external.model.HofRequest
import app.spammy.hof.town.common.service.AccountHofMutationFence
import java.net.URLDecoder
import java.nio.charset.StandardCharsets.UTF_8
import java.time.Instant
import java.time.temporal.ChronoUnit.MICROS
import java.util.concurrent.CompletableFuture
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CountDownLatch
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit.MILLISECONDS
import java.util.concurrent.TimeUnit.SECONDS
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.locks.LockSupport
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.boot.test.context.TestConfiguration
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Primary
import org.springframework.core.Ordered
import org.springframework.core.annotation.Order
import org.springframework.http.HttpHeaders
import org.springframework.http.MediaType
import org.springframework.mock.web.MockHttpServletResponse
import org.springframework.test.context.ActiveProfiles
import org.springframework.test.web.servlet.MockMvc
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get as httpGet
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post
import org.springframework.test.web.servlet.result.MockMvcResultMatchers.status
import org.springframework.transaction.support.TransactionSynchronizationManager
import org.springframework.transaction.support.TransactionTemplate
import org.springframework.transaction.event.TransactionPhase
import org.springframework.transaction.event.TransactionalEventListener
import tools.jackson.databind.JsonNode
import tools.jackson.databind.ObjectMapper

@SpringBootTest
@ActiveProfiles("test")
@AutoConfigureMockMvc
class HomeRosterObservationScenarioTest(
    @Autowired private val mvc: MockMvc,
    @Autowired private val mapper: ObjectMapper,
    @Autowired private val gateway: HomeGateway,
    @Autowired private val mutationFence: AccountHofMutationFence,
    @Autowired private val clock: RequestClock,
    @Autowired private val accounts: AccountQueryRepository,
    @Autowired private val syncJobs: CharacterSyncJobRepository,
    @Autowired private val syncFailures: CharacterSyncFailureCommandRepository,
    @Autowired private val challenges: CaptchaChallengeRepository,
    @Autowired private val passCommitGates: PassCommitGates,
    @Autowired private val transaction: TransactionTemplate,
    @Autowired private val accountService: HofAccountService,
    @Autowired private val passStatusRefresher: CaptchaPassStatusRefresher,
) {
    @Test
    fun `전체 상세 동기화 중 다음 캐릭터의 HOF ID가 바뀌면 이전 ID를 다시 조회하거나 복원하지 않는다`() {
        val session = login("detail-sync-relinked")
        gateway.homes[session.accountId] = Home(
            characterId = "101", funds = 100, time = 200, otherCharacterIds = listOf("202", "303"),
        )
        val details = DetailRequests()
        gateway.details[session.accountId] = details
        val jobId = session.submit("/api/characters/sync-jobs")["jobId"].asLong()
        val worker = Executors.newSingleThreadExecutor()
        try {
            check(details.firstRequested.await(5, SECONDS))
            val previous = session.recordId("202")
            val waiter = CompletableFuture<Thread>()
            val link = worker.submit {
                waiter.complete(Thread.currentThread())
                session.submit("/api/characters/identity/link", mapOf("characterId" to previous, "newHofCharacterId" to "404"))
            }
            awaitAccountChangeWaiter(waiter.get(5, SECONDS))

            details.releaseFirst.countDown()
            link.get(5, SECONDS)
            val completed = session.awaitSyncJob(jobId, "completed")
            assertEquals(listOf("101", "303"), details.requested.toList())
            assertEquals(2, completed["syncedCount"].asInt())
            assertEquals(listOf("202"), completed["failedCharacterIds"].asSequence().map { it.asString() }.toList())
            assertEquals(setOf("101", "303", "404"), session.allRoster())
            assertEquals(previous, session.recordId("404"))
        } finally {
            details.releaseFirst.countDown()
            worker.shutdown()
            check(worker.awaitTermination(10, SECONDS))
        }
    }

    @Test
    fun `전체 상세 동기화는 진행 중인 캐릭터를 마친 뒤 중지하고 명단 순서가 바뀌어도 남은 기록만 이어간다`() {
        val session = login("detail-sync-resume")
        gateway.homes[session.accountId] = Home(
            characterId = "101", funds = 100, time = 200, otherCharacterIds = listOf("202", "303"),
        )
        val details = DetailRequests()
        gateway.details[session.accountId] = details
        val jobId = session.submit("/api/characters/sync-jobs")["jobId"].asLong()
        try {
            check(details.firstRequested.await(5, SECONDS))
            val stop = session.submit("/api/characters/sync-jobs/$jobId/stop")
            assertEquals(true, stop["stopRequested"].asBoolean())
        } finally {
            details.releaseFirst.countDown()
        }
        val stopped = session.awaitSyncJob(jobId, "stopped")
        assertEquals(0, stopped["lastCompletedRosterIndex"].asInt())
        assertEquals(listOf("101"), details.requested.toList())

        gateway.homes[session.accountId] = Home(
            characterId = "303", funds = 100, time = 200, otherCharacterIds = listOf("101", "202", "404"),
        )
        session.submit("/api/characters/sync-jobs/$jobId/resume")
        val completed = session.awaitSyncJob(jobId, "completed")
        assertEquals(2, completed["lastCompletedRosterIndex"].asInt())
        assertEquals(3, completed["syncedCount"].asInt())
        assertEquals(listOf("101", "202", "303"), details.requested.toList())
        assertEquals(setOf("101", "202", "303", "404"), session.allRoster())
    }

    @Test
    fun `안정 대상 없이 중지된 이전 상세 작업은 새 순서에서 건너뛰는 대상 없이 다시 읽는다`() {
        val session = login("detail-sync-legacy-resume")
        gateway.details[session.accountId] = DetailRequests("먼저 완료 Lv.30 Mage").also { it.releaseFirst.countDown() }
        session.submit("/api/characters/records/${session.recordId("101")}/refresh")
        gateway.homes[session.accountId] = Home("202", 100, 200, otherCharacterIds = listOf("101", "303"))
        val details = DetailRequests().also { it.releaseFirst.countDown() }
        gateway.details[session.accountId] = details
        val jobId = requireNotNull(transaction.execute {
            val job = syncJobs.save(CharacterSyncJobEntity(
                account = requireNotNull(accounts.findById(session.accountId)),
                status = CharacterSyncJobStatus.STOPPED,
                startedAt = clock.now(),
                rosterCount = 3,
                syncedCount = 1,
                stopRequested = true,
                lastCompletedRosterIndex = 1,
            ))
            syncFailures.save(CharacterSyncFailureEntity(syncJob = job, failureOrder = 0, hofCharacterId = "303"))
            job.id
        })

        session.submit("/api/characters/sync-jobs/$jobId/resume")
        val completed = session.awaitSyncJob(jobId, "completed")
        assertEquals(2, completed["lastCompletedRosterIndex"].asInt())
        assertEquals(3, completed["syncedCount"].asInt())
        assertEquals(0, completed["failedCharacterIds"].size())
        assertEquals(listOf("202", "101", "303"), details.requested.toList())
    }

    @Test
    fun `명단에서 안정 기록을 확보하지 못한 상세 작업은 캐릭터 조회 전에 실패한다`() {
        val loginId = "detail-sync-no-stable-target"
        gateway.loginHomes[loginId] = Home("101", 100, 200, statusComplete = false)
        val session = login(loginId)
        gateway.homes[session.accountId] = Home("101", 100, 200, statusComplete = false)
        val details = DetailRequests().also { it.releaseFirst.countDown() }
        gateway.details[session.accountId] = details
        assertEquals(emptySet(), session.allRoster())

        val jobId = session.submit("/api/characters/sync-jobs")["jobId"].asLong()
        val failed = session.awaitSyncJob(jobId, "failed")
        assertEquals("캐릭터 목록을 갱신하지 못했습니다. 목록 동기화 후 다시 시도해 주세요.", failed["message"].asString())
        assertEquals(0, failed["syncedCount"].asInt())
        assertEquals(0, failed["failedCharacterIds"].size())
        assertEquals(emptyList(), details.requested.toList())
    }

    @Test
    fun `홈 상태는 계정 변경 잠금이 풀리기 전에 반환되고 명단은 이어서 반영된다`() {
        val session = login("home-roster-fence")
        val home = Home(characterId = "202", funds = 54321, time = 987)
        gateway.homes[session.accountId] = home

        val requestedAt = withAccountChange(session.accountId) { workers ->
            val status = workers.submit<MockHttpServletResponse> { session.get("/api/status") }
            check(home.requested.await(5, SECONDS))

            val body = read(status.get(3, SECONDS))
            assertEquals(54321L, body["funds"].asLong())
            assertEquals(987, body["timeCurrent"].asInt())
            assertEquals(true, body["characterRosterObservationPending"].asBoolean())
            assertEquals(true, read(session.get("/api/status/roster-observation"))["pending"].asBoolean())
            assertEquals(listOf("101"), session.activeRoster())
            assertEquals(1, home.calls.get())
            assertNotNull(body["characterRosterObservationRequestedAt"].asString())
        }

        val completion = session.awaitRosterObservation()
        assertEquals(requestedAt, observedStatus(completion)["characterRosterObservedAt"].asString())
        assertEquals(listOf("202"), session.activeRoster())
        assertEquals(1, home.calls.get())
    }

    @Test
    fun `뒤늦은 응답과 중복 관측은 최신 명단을 되돌리지 않고 다른 계정은 먼저 반영된다`() {
        val first = login("home-roster-order")
        val second = login("home-roster-other-account")
        val earlier = Instant.now().plusSeconds(1)
        val later = earlier.plusSeconds(1)
        val sendOlderResponse = CountDownLatch(1)
        val older = Home(characterId = "202", funds = 202, time = 202, release = sendOlderResponse)
        val newer = Home(characterId = "303", funds = 303, time = 303)
        val otherAccount = Home(characterId = "404", funds = 404, time = 404)
        gateway.homes[first.accountId] = older
        gateway.homes[second.accountId] = otherAccount

        withAccountChange(first.accountId) { workers ->
            val oldStatus = workers.submit<MockHttpServletResponse> { first.fetchAt(earlier) }
            try {
                check(older.requested.await(5, SECONDS))
                gateway.homes[first.accountId] = newer
                first.fetchAt(later)
            } finally {
                sendOlderResponse.countDown()
            }
            oldStatus.get(5, SECONDS)

            second.get("/api/status")
            second.awaitRosterObservation()
            assertEquals(listOf("404"), second.activeRoster())
            assertEquals(listOf("101"), first.activeRoster())
        }

        val appliedAt = observedStatus(first.awaitRosterObservation())["characterRosterObservedAt"].asString()
        assertEquals(listOf("303"), first.activeRoster())
        assertEquals(setOf("101", "303"), first.allRoster())

        val stale = Home(characterId = "505", funds = 505, time = 505)
        gateway.homes[first.accountId] = stale
        first.fetchAt(earlier)
        assertEquals(appliedAt, observedStatus(first.awaitRosterObservation())["characterRosterObservedAt"].asString())
        first.fetchAt(later)
        assertEquals(appliedAt, observedStatus(first.awaitRosterObservation())["characterRosterObservedAt"].asString())
        assertEquals(listOf("303"), first.activeRoster())
        assertEquals(setOf("101", "303"), first.allRoster())
        assertEquals(1, older.calls.get())
        assertEquals(1, newer.calls.get())
        assertEquals(1, otherAccount.calls.get())
        assertEquals(2, stale.calls.get())
    }

    @Test
    fun `늦게 도착한 홈 명단은 이후 조회한 상세와 활성 상태를 보존하고 새 캐릭터를 추가한다`() {
        val session = login("home-roster-newer-detail")
        gateway.homes[session.accountId] = Home("101", 100, 200, otherCharacterIds = listOf("303"))
        session.get("/api/status")
        session.awaitRosterObservation()
        val firstId = session.recordId("101")
        val secondId = session.recordId("303")
        gateway.details[session.accountId] = DetailRequests("최신 이름 Lv.32 Mage").also { it.releaseFirst.countDown() }
        val release = CountDownLatch(1)
        val oldHome = Home("101", 100, 200, release, listOf("202"), primaryCard = "이전 이름 Lv.14 Fighter")
        gateway.homes[session.accountId] = oldHome
        val worker = Executors.newSingleThreadExecutor()
        try {
            val requestStartedAt = clock.now().plusSeconds(1)
            val home = worker.submit<MockHttpServletResponse> { session.fetchAt(requestStartedAt) }
            check(oldHome.requested.await(5, SECONDS))
            val (first, second) = clock.at(requestStartedAt.plusSeconds(1)) {
                session.submit("/api/characters/records/$firstId/refresh") to
                    session.submit("/api/characters/records/$secondId/refresh")
            }
            release.countDown()
            home.get(5, SECONDS)
            session.awaitRosterObservation()

            val roster = read(session.get("/api/characters")).associateBy { it["hofCharacterId"].asString() }
            assertEquals(setOf("101", "202", "303"), roster.keys)
            assertEquals("최신 이름", roster.getValue("101")["name"].asString())
            assertEquals("Mage", roster.getValue("101")["job"].asString())
            assertEquals(32, roster.getValue("101")["level"].asInt())
            assertEquals(first["revision"].asString(), roster.getValue("101")["revision"].asString())
            assertEquals(second["revision"].asString(), roster.getValue("303")["revision"].asString())
            assertEquals("ACTIVE", roster.getValue("303")["lifecycle"].asString())

            gateway.homes[session.accountId] = Home("101", 100, 200, primaryCard = "새 이름 Lv.33 Wizard")
            session.fetchAt(requestStartedAt.plusSeconds(2))
            session.awaitRosterObservation()
            val latest = read(session.get("/api/characters?lifecycle=ACTIVE")).single()
            assertEquals("Wizard", latest["job"].asString())
            assertEquals(33, latest["level"].asInt())
        } finally {
            release.countDown()
            worker.shutdown()
            check(worker.awaitTermination(10, SECONDS))
        }
    }

    @Test
    fun `명단 저장 실패 뒤에도 홈 상태와 기존 명단을 읽고 다음 정상 홈으로 복구한다`() {
        val session = login("home-roster-retry")
        val loginWatermark = observedStatus(session.get("/api/characters"))["characterRosterObservedAt"].asString()
        val invalid = Home(characterId = "9".repeat(51), funds = 900, time = 999)
        gateway.homes[session.accountId] = invalid
        assertEquals(900L, read(session.get("/api/status"))["funds"].asLong())
        assertEquals(loginWatermark, observedStatus(session.awaitRosterObservation())["characterRosterObservedAt"].asString())
        assertEquals(listOf("101"), session.activeRoster())

        val valid = Home(characterId = "606", funds = 600, time = 666)
        gateway.homes[session.accountId] = valid
        val requestedAt = read(session.get("/api/status"))["characterRosterObservationRequestedAt"].asString()
        assertEquals(requestedAt, observedStatus(session.awaitRosterObservation())["characterRosterObservedAt"].asString())
        assertEquals(listOf("606"), session.activeRoster())
        assertEquals(1, invalid.calls.get())
        assertEquals(1, valid.calls.get())
    }

    @Test
    fun `잘린 홈은 표시 상태만 갱신하고 앞서 보류한 완전한 명단을 대체하지 않는다`() {
        val session = login("home-roster-truncated")
        val requestedAt = withAccountChange(session.accountId) {
            gateway.homes[session.accountId] = Home("101", 500, 500, otherCharacterIds = listOf("303"), pass = "0:24:06")
            val complete = read(session.get("/api/status"))
            assertEquals(true, complete["characterRosterObservationPending"].asBoolean())

            gateway.homes[session.accountId] = Home("101", 900, 900, complete = false)
            val truncated = read(session.get("/api/status"))
            assertEquals(900, truncated["funds"].asInt())
            assertEquals(900, truncated["timeCurrent"].asInt())
            assertEquals(false, truncated["characterRosterObservationPending"].asBoolean())
            assertEquals(true, truncated["characterRosterObservationRequestedAt"].isNull)
            assertEquals(true, read(session.get("/api/status/roster-observation"))["pending"].asBoolean())
            complete["characterRosterObservationRequestedAt"].asString()
        }

        val observed = observedStatus(session.awaitRosterObservation())
        assertEquals(900, observed["funds"].asInt())
        assertEquals(requestedAt, observed["characterRosterObservedAt"].asString())
        assertEquals(listOf("101", "303"), session.activeRoster())
        val pass = read(session.get("/api/captcha/pass-maintenance"))
        assertEquals("VALID", pass["passState"].asString())
        assertEquals(requestedAt, pass["observedAt"].asString())
    }

    @Test
    fun `홈 조회 전에 계정 행이 잠겨도 상태는 먼저 반환되고 상태 통행증 명단은 잠금 해제 뒤 반영된다`() {
        val first = login("home-roster-row-lock")
        val second = login("home-roster-free-row")
        val lockedHome = Home(characterId = "222", funds = 222, time = 222, pass = "0:24:06")
        gateway.homes[first.accountId] = lockedHome
        gateway.homes[second.accountId] = Home(characterId = "444", funds = 444, time = 444)
        val requestedAt = Instant.now().plusSeconds(1).truncatedTo(MICROS)
        val holdingRow = CountDownLatch(1)
        val releaseRow = CountDownLatch(1)
        val workers = Executors.newFixedThreadPool(2)
        try {
            val lockedRow = workers.submit {
                transaction.executeWithoutResult {
                    requireNotNull(accounts.findByIdForUpdate(first.accountId))
                    holdingRow.countDown()
                    check(releaseRow.await(10, SECONDS))
                }
            }
            check(holdingRow.await(5, SECONDS))
            val status = workers.submit<MockHttpServletResponse> { first.fetchAt(requestedAt) }
            check(lockedHome.requested.await(5, SECONDS))
            val body = read(status.get(3, SECONDS))
            assertEquals(222, body["funds"].asInt())
            assertEquals(222, body["timeCurrent"].asInt())
            assertEquals(true, body["characterRosterObservationPending"].asBoolean())
            assertEquals(listOf("101"), first.activeRoster())
            assertEquals(123, observedStatus(first.get("/api/characters"))["funds"].asInt())
            assertEquals("UNKNOWN", read(first.get("/api/captcha/pass-maintenance"))["passState"].asString())
            second.get("/api/status")
            second.awaitRosterObservation(timeoutMillis = 1_200)
            assertEquals(listOf("444"), second.activeRoster())
            assertEquals(true, read(first.get("/api/status/roster-observation"))["pending"].asBoolean())
            releaseRow.countDown()
            lockedRow.get(5, SECONDS)
        } finally {
            releaseRow.countDown()
            workers.shutdown()
            check(workers.awaitTermination(5, SECONDS))
        }

        val observed = observedStatus(first.awaitRosterObservation())
        assertEquals(222, observed["funds"].asInt())
        assertEquals(requestedAt, Instant.parse(observed["observedAt"].asString()))
        assertEquals(requestedAt, Instant.parse(observed["characterRosterObservedAt"].asString()))
        val pass = read(first.get("/api/captcha/pass-maintenance"))
        assertEquals("VALID", pass["passState"].asString())
        assertEquals(requestedAt, Instant.parse(pass["observedAt"].asString()))
        assertEquals(requestedAt.plusSeconds(1_446), Instant.parse(pass["validUntil"].asString()))
        assertEquals(listOf("222"), first.activeRoster())
        assertEquals(1, lockedHome.calls.get())
    }

    @Test
    fun `통행증 커밋 직후 계정 행이 다시 잠겨도 다른 계정은 진행하고 관문 확인은 이어서 완료된다`() {
        val first = login("home-pass-event-row-lock")
        val second = login("home-pass-event-other-account")
        transaction.executeWithoutResult {
            challenges.save(CaptchaChallengeEntity(
                account = requireNotNull(accounts.findById(first.accountId)), status = "DETECTED", prompt = "통행증",
                challengeKind = CaptchaChallengeEntity.KIND_VIGILANTE_PASS, imageUrl = null,
                sourceUrl = "https://hof.zerosic.com/index.php", answer = null, createdAt = clock.now(), answeredAt = null,
            ))
        }
        val challengeId = read(first.get("/api/captcha/current"))["id"].asLong()
        val commit = passCommitGates.expect(first.accountId)
        val holdingRow = CountDownLatch(1)
        val releaseRow = CountDownLatch(1)
        val worker = Executors.newSingleThreadExecutor()
        try {
            gateway.homes[first.accountId] = Home("222", 200, 300, pass = "0:24:06")
            first.get("/api/status")
            check(commit.reached.await(5, SECONDS))
            val lockedRow = worker.submit {
                transaction.executeWithoutResult {
                    requireNotNull(accounts.findByIdForUpdate(first.accountId))
                    holdingRow.countDown()
                    check(releaseRow.await(10, SECONDS))
                }
            }
            check(holdingRow.await(5, SECONDS))
            commit.proceed.countDown()

            gateway.homes[first.accountId] = Home("333", 300, 400)
            first.get("/api/status")
            gateway.homes[second.accountId] = Home("444", 400, 500)
            second.get("/api/status")
            second.awaitRosterObservation()
            assertEquals(listOf("444"), second.activeRoster())
            assertEquals("VALID", read(first.get("/api/captcha/pass-maintenance"))["passState"].asString())
            assertEquals(challengeId, read(first.get("/api/captcha/current"))["id"].asLong())
            releaseRow.countDown()
            lockedRow.get(5, SECONDS)
        } finally {
            commit.proceed.countDown()
            releaseRow.countDown()
            worker.shutdown()
            check(worker.awaitTermination(5, SECONDS))
        }

        first.awaitRosterObservation()
        assertEquals(listOf("333"), first.activeRoster())
        assertEquals("", first.get("/api/captcha/current").contentAsString)
    }

    @Test
    fun `마지막 앱 로그아웃 뒤 보류 명단을 반영하지 않고 새 로그인에서는 다시 관측한다`() {
        val loginId = "home-roster-logout"
        val session = login(loginId)
        val oldHome = Home(characterId = "707", funds = 700, time = 777)
        gateway.homes[session.accountId] = oldHome

        withAccountChange(session.accountId) {
            assertEquals(true, read(session.get("/api/status"))["characterRosterObservationPending"].asBoolean())
            session.logout()
        }

        session.awaitRosterObservation()
        assertEquals(setOf("101"), session.allRoster())
        val next = login(loginId)
        val newHome = Home(characterId = "808", funds = 800, time = 888)
        gateway.homes[next.accountId] = newHome
        next.get("/api/status")
        next.awaitRosterObservation()
        assertEquals(listOf("808"), next.activeRoster())
        assertEquals(setOf("101", "808"), next.allRoster())
        assertEquals(1, oldHome.calls.get())
        assertEquals(1, newHome.calls.get())
    }

    @Test
    fun `로그인과 재인증과 통행증 상태 갱신은 HOF HTTP 대기 중 DB 트랜잭션을 잡지 않고 명단 관측은 잠금 밖으로 지연한다`() {
        gateway.txActiveDuringHttp.clear()
        val session = login("no-tx-during-http")
        assertEquals(
            listOf(false, false),
            gateway.txActiveDuringHttp[session.accountId]?.toList(),
            "로그인의 홈·인증 HTTP 호출 중에는 DB 트랜잭션이 활성화되어 있으면 안 된다",
        )
        assertEquals(listOf("101"), session.activeRoster())

        gateway.txActiveDuringHttp.remove(session.accountId)
        accountService.reauthenticate(session.accountId)
        assertEquals(
            listOf(false, false),
            gateway.txActiveDuringHttp[session.accountId]?.toList(),
            "재인증 HTTP 호출 중에는 DB 트랜잭션이 활성화되어 있으면 안 된다",
        )

        gateway.txActiveDuringHttp.remove(session.accountId)
        gateway.homes[session.accountId] = Home(characterId = "909", funds = 909, time = 909, pass = "0:24:06")
        withAccountChange(session.accountId) {
            // 계정 변경 잠금이 잡혀 있어도 /api/captcha/pass-maintenance/refresh(HofStatusService.fetch)는 블로킹하지 않고
            // 통행증 상태를 동기 반영한 뒤 캐릭터 명단 관측만 DeferredHomeObservations로 지연한다.
            val refreshed = session.submit("/api/captcha/pass-maintenance/refresh")
            assertEquals("VALID", refreshed["passState"].asString())
            assertEquals(
                listOf(false),
                gateway.txActiveDuringHttp[session.accountId]?.toList(),
                "HofStatusService.fetch HTTP 호출 중에는 DB 트랜잭션이 활성화되어 있으면 안 된다",
            )
            assertEquals(true, read(session.get("/api/status/roster-observation"))["pending"].asBoolean())
            assertEquals(listOf("101"), session.activeRoster())

            // CaptchaPassStatusRefresher.refresh 도 즉시 갱신된 통행증 관측 시각을 확인한다.
            passStatusRefresher.refresh(session.accountId)
        }

        session.awaitRosterObservation()
        assertEquals(listOf("909"), session.activeRoster())
    }

    private fun <T> withAccountChange(accountId: Long, scenario: (ExecutorService) -> T): T {
        val acquired = CountDownLatch(1)
        val release = CountDownLatch(1)
        val workers = Executors.newFixedThreadPool(2)
        val mutation = workers.submit {
            mutationFence.execute(accountId) {
                acquired.countDown()
                check(release.await(10, SECONDS))
            }
        }
        return try {
            check(acquired.await(5, SECONDS))
            scenario(workers)
        } finally {
            release.countDown()
            workers.shutdown()
            mutation.get(5, SECONDS)
            check(workers.awaitTermination(10, SECONDS))
        }
    }

    private fun awaitAccountChangeWaiter(waiter: Thread) {
        val deadline = System.nanoTime() + SECONDS.toNanos(5)
        do {
            if (waiter.state == Thread.State.WAITING && waiter.stackTrace.any {
                    it.className == AccountHofMutationFence::class.java.name
                }) return
            LockSupport.parkNanos(MILLISECONDS.toNanos(10))
        } while (System.nanoTime() < deadline)
        error("계정 변경 요청이 잠금을 기다리지 않았습니다.")
    }

    private fun login(loginId: String): Session {
        val response = mvc.perform(
            post("/api/auth/login").contentType(MediaType.APPLICATION_JSON)
                .content("""{"loginId":"$loginId","password":"fixture","clientType":"NATIVE"}"""),
        ).andExpect(status().isOk).andReturn().response
        val tokens = mapper.readValue(response.contentAsByteArray, TokenResponse::class.java)
        return Session(gateway.accounts.getValue(loginId), tokens)
    }

    private fun read(response: MockHttpServletResponse): JsonNode = mapper.readTree(response.contentAsByteArray)

    private fun observedStatus(response: MockHttpServletResponse): JsonNode =
        mapper.readTree(URLDecoder.decode(requireNotNull(response.getHeader("X-HOF-Observed-Status")), UTF_8))

    private inner class Session(val accountId: Long, private val tokens: TokenResponse) {
        fun get(path: String): MockHttpServletResponse = mvc.perform(
            httpGet(path).header(HttpHeaders.AUTHORIZATION, "Bearer ${tokens.accessToken}"),
        ).andExpect(status().isOk).andReturn().response

        fun fetchAt(requestedAt: Instant): MockHttpServletResponse = clock.at(requestedAt) { get("/api/status") }

        fun submit(path: String, body: Map<String, Any> = emptyMap()): JsonNode = read(
            mvc.perform(
                post(path).header(HttpHeaders.AUTHORIZATION, "Bearer ${tokens.accessToken}")
                    .contentType(MediaType.APPLICATION_JSON).content(mapper.writeValueAsBytes(body)),
            ).andExpect(status().isOk).andReturn().response,
        )

        fun recordId(hofCharacterId: String): Long = read(get("/api/characters"))
            .single { it["hofCharacterId"].asString() == hofCharacterId }["id"].asLong()

        fun awaitSyncJob(jobId: Long, status: String): JsonNode {
            val deadline = System.nanoTime() + SECONDS.toNanos(10)
            do {
                val job = read(get("/api/characters/sync-jobs/$jobId"))
                if (job["status"].asString() in setOf("completed", "failed", "stopped")) {
                    assertEquals(status, job["status"].asString(), job.toString())
                    return job
                }
                LockSupport.parkNanos(MILLISECONDS.toNanos(20))
            } while (System.nanoTime() < deadline)
            error("캐릭터 동기화 작업이 끝나지 않았습니다.")
        }

        fun activeRoster(): List<String> = read(get("/api/characters?lifecycle=ACTIVE"))
            .asSequence().map { it["hofCharacterId"].asString() }.toList()

        fun allRoster(): Set<String> = read(get("/api/characters"))
            .asSequence().map { it["hofCharacterId"].asString() }.toSet()

        fun logout() {
            mvc.perform(
                post("/api/auth/logout").contentType(MediaType.APPLICATION_JSON)
                    .content(mapper.writeValueAsBytes(mapOf("refreshToken" to tokens.refreshToken))),
            ).andExpect(status().isNoContent)
        }

        fun awaitRosterObservation(timeoutMillis: Long = 5_000): MockHttpServletResponse {
            val deadline = System.nanoTime() + MILLISECONDS.toNanos(timeoutMillis)
            do {
                val response = get("/api/status/roster-observation")
                if (!read(response)["pending"].asBoolean()) return response
                LockSupport.parkNanos(MILLISECONDS.toNanos(20))
            } while (System.nanoTime() < deadline)
            error("홈 캐릭터 명단 관측이 끝나지 않았습니다.")
        }
    }

    class Home(
        val characterId: String,
        val funds: Int,
        val time: Int,
        val release: CountDownLatch? = null,
        val otherCharacterIds: List<String> = emptyList(),
        val pass: String? = null,
        val primaryCard: String? = null,
        val complete: Boolean = true,
        val statusComplete: Boolean = true,
    ) {
        val requested = CountDownLatch(1)
        val calls = AtomicInteger()

        fun response(url: String, cookies: Map<String, String> = emptyMap()) = HofHttpResponse(
            200,
            url,
            pass?.let { """<div id="menu">$it</div>""" }.orEmpty() +
                """<div id="menu2"><div><span>테스트 유저</span><span>Funds: $$funds</span>
                <span>Time: $time / 3000</span><span>Work: 없음</span>${if (statusComplete) "<span>Auction: 없음</span>" else ""}</div></div>
                """ + (listOf(characterId) + otherCharacterIds).joinToString("") { id ->
                    if (id == characterId && primaryCard != null) """<div><a href="?char=$id"></a>$primaryCard</div>"""
                    else """<a href="?char=$id">캐릭터 $id</a>"""
                } + if (complete) """<div id="foot"><h5>Copy Right fixture</h5><h6>H.O.F Korean Ver fixture</h6><img src="image/zerohof.gif"></div>""" else "",
            cookies,
        )
    }

    class DetailRequests(private val profile: String? = null) {
        val requested = CopyOnWriteArrayList<String>()
        val firstRequested = CountDownLatch(1)
        val releaseFirst = CountDownLatch(1)

        fun respond(request: HofRequest, characterId: String): HofHttpResponse {
            requested += characterId
            if (requested.size == 1) {
                firstRequested.countDown()
                check(releaseFirst.await(10, SECONDS))
            }
            val html = profile?.let { """<div class="carpet_frame">$it</div>""" } ?: "<h1>캐릭터 $characterId</h1>"
            return HofHttpResponse(200, request.url, html, emptyMap())
        }
    }

    class HomeGateway : HofGateway {
        val homes = ConcurrentHashMap<Long, Home>()
        val accounts = ConcurrentHashMap<String, Long>()
        val details = ConcurrentHashMap<Long, DetailRequests>()
        val loginHomes = ConcurrentHashMap<String, Home>()
        val txActiveDuringHttp = ConcurrentHashMap<Long, CopyOnWriteArrayList<Boolean>>()

        override fun execute(accountId: Long, request: HofRequest, cookies: Map<String, String>): HofHttpResponse {
            txActiveDuringHttp.computeIfAbsent(accountId) { CopyOnWriteArrayList() }
                .add(TransactionSynchronizationManager.isActualTransactionActive())
            if (request.method == HofHttpMethod.POST && "Login" in request.formFields) {
                val loginId = request.formFields.getValue("id")
                accounts[loginId] = accountId
                val home = loginHomes[loginId] ?: Home(characterId = "101", funds = 123, time = 456)
                return home.response(request.url, mapOf("NO" to "42"))
            }
            check(request.method == HofHttpMethod.GET)
            if (cookies.isEmpty()) return HofHttpResponse(200, request.url, "", mapOf("PHPSESSID" to "fixture"))
            if ("?char=" in request.url) {
                val characterId = request.url.substringAfter("?char=").substringBefore('&')
                return details.getValue(accountId).respond(request, characterId)
            }
            val home = homes.getValue(accountId)
            home.calls.incrementAndGet()
            home.requested.countDown()
            home.release?.let { check(it.await(10, SECONDS)) }
            return home.response(request.url)
        }
    }

    class RequestClock : TimeProvider {
        private val requestTime = ThreadLocal<Instant>()

        override fun now(): Instant = requestTime.get() ?: Instant.now()

        fun <T> at(instant: Instant, action: () -> T): T {
            requestTime.set(instant)
            return try { action() } finally { requestTime.remove() }
        }
    }

    class PassCommitGates {
        private val gates = ConcurrentHashMap<Long, Gate>()

        fun expect(accountId: Long): Gate = Gate().also { gates[accountId] = it }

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

    @TestConfiguration(proxyBeanMethods = false)
    class Config {
        @Bean @Primary fun homeGateway() = HomeGateway()
        @Bean @Primary fun requestClock() = RequestClock()
        @Bean fun passCommitGates() = PassCommitGates()
    }
}
