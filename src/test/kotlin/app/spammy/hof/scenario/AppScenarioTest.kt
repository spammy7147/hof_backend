package app.spammy.hof.scenario

import app.spammy.hof.apprelease.repository.AppReleaseQueryRepository
import app.spammy.hof.auth.dto.TokenResponse
import app.spammy.hof.external.model.HofHttpMethod
import app.spammy.hof.external.model.HofHttpResponse
import java.security.MessageDigest
import java.util.HexFormat
import kotlin.test.assertEquals
import kotlin.test.assertNotEquals
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.http.HttpHeaders
import org.springframework.http.MediaType
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post
import org.springframework.test.web.servlet.result.MockMvcResultMatchers.content
import org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath
import org.springframework.test.web.servlet.result.MockMvcResultMatchers.status

class AppScenarioTest(
    @Autowired private val jdbc: JdbcTemplate,
    @Autowired private val releases: AppReleaseQueryRepository,
) : ScenarioTestSupport() {
    @Test
    fun `앱에서 로그인한 사용자는 세션을 갱신해 자동화 목록을 보고 로그아웃하면 다시 갱신할 수 없다`() {
        hofGateway.routeTo { _, request, cookies ->
            when {
                request.method == HofHttpMethod.GET ->
                    HofHttpResponse(200, request.url, "<html></html>", mapOf("PHPSESSID" to "scenario"))
                request.method == HofHttpMethod.POST && "Login" in request.formFields && cookies["PHPSESSID"] == "scenario" ->
                    HofHttpResponse(200, request.url, """<a href="?char=12345">소셜</a>""", mapOf("NO" to "42"))
                else -> error("예상하지 않은 로그인 요청")
            }
        }

        val login = postJson(
            "/api/auth/login",
            """{"loginId":"scenario-user","password":"scenario-password","clientType":"NATIVE"}""",
        )
            .andExpect(status().isOk).andReturn().response
        val firstRefresh = requireNotNull(mapper.readValue(login.contentAsByteArray, TokenResponse::class.java).refreshToken)

        val refresh = postJson("/api/auth/refresh", """{"refreshToken":"$firstRefresh"}""")
            .andExpect(status().isOk).andReturn().response
        val session = mapper.readValue(refresh.contentAsByteArray, TokenResponse::class.java)
        val nextRefresh = requireNotNull(session.refreshToken)
        assertNotEquals(firstRefresh, nextRefresh)
        mvc.perform(get("/api/automation/unified").header(HttpHeaders.AUTHORIZATION, "Bearer ${session.accessToken}"))
            .andExpect(status().isOk)
            .andExpect(jsonPath("$.entries").isArray)

        val logoutToken = """{"refreshToken":"$nextRefresh"}"""
        postJson("/api/auth/logout", logoutToken).andExpect(status().isNoContent)
        postJson("/api/auth/refresh", logoutToken).andExpect(status().isUnauthorized)
    }

    @Test
    fun `릴리스를 등록하면 이전 버전 앱에서 업데이트를 확인하고 안내받은 APK를 다운로드한다`() {
        val apk = "scenario APK".toByteArray()
        val digest = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(apk))
        zotServer.registerAndroidBlob(sha256 = digest, content = apk)

        mvc.perform(
            post("/internal/app-releases/android")
                .header("X-HOF-Release-Token", TestZotServer.PUBLISH_TOKEN)
                .contentType(MediaType.APPLICATION_JSON)
                .content("""{
                    "versionCode":46, "versionName":"1.0.0+46", "fileName":"hof-app-46.apk",
                    "fileSize":${apk.size}, "sha256":"$digest",
                    "gitRevision":"0123456789abcdef0123456789abcdef01234567", "jenkinsBuild":46
                }"""),
        ).andExpect(status().isOk)

        val latest = mvc.perform(get("/api/app-releases/android/latest").param("currentVersionCode", "45"))
            .andExpect(status().isOk)
            .andExpect(jsonPath("$.updateAvailable").value(true))
            .andExpect(jsonPath("$.release.versionCode").value(46))
            .andExpect(jsonPath("$.release.sha256").value(digest))
            .andReturn().response
        val downloadUrl = mapper.readTree(latest.contentAsByteArray)["release"]["downloadUrl"].asString()
        mvc.perform(get(downloadUrl))
            .andExpect(status().isOk)
            .andExpect(content().contentType("application/vnd.android.package-archive"))
            .andExpect(content().bytes(apk))
    }

    @Test
    fun `잘못된 자격증명과 누락되거나 변조된 Bearer 토큰은 401을 반환하고 세션 토큰·쿠키·완료된 로그인 시각을 저장하지 않는다`() {
        hofGateway.routeTo { _, request, _ ->
            when (request.method) {
                HofHttpMethod.GET ->
                    HofHttpResponse(200, request.url, "<html><form><input name='Login'></form></html>", mapOf("PHPSESSID" to "invalid-login"))
                HofHttpMethod.POST ->
                    HofHttpResponse(200, request.url, "<html><div>아이디 또는 비밀번호가 일치하지 않습니다.</div></html>", emptyMap())
            }
        }

        postJson(
            "/api/auth/login",
            """{"loginId":"wrong-user","password":"wrong-password","clientType":"NATIVE"}""",
        )
            .andExpect(status().isUnauthorized)
            .andExpect(jsonPath("$.code").value("HOF_LOGIN_FAILED"))

        assertEquals(0L, jdbc.queryForObject("select count(*) from refresh_tokens", Long::class.java))
        assertEquals(0L, jdbc.queryForObject("select count(*) from hof_cookies", Long::class.java))
        assertEquals(
            0L,
            jdbc.queryForObject("select count(*) from hof_accounts where last_login_at is not null", Long::class.java),
        )

        mvc.perform(get("/api/automation/unified"))
            .andExpect(status().isUnauthorized)
            .andExpect(jsonPath("$.code").value("AUTH_TOKEN_INVALID"))

        mvc.perform(get("/api/automation/unified").header(HttpHeaders.AUTHORIZATION, "Bearer not-a-valid-jwt"))
            .andExpect(status().isUnauthorized)
            .andExpect(jsonPath("$.code").value("AUTH_TOKEN_INVALID"))
    }

    @Test
    fun `릴리스 토큰이 일치하지 않으면 거부하고 릴리스 행을 DB에 저장하지 않는다`() {
        val apk = "unauthorized APK".toByteArray()
        val digest = sha256(apk)
        zotServer.registerAndroidBlob(sha256 = digest, content = apk)

        mvc.perform(
            post("/internal/app-releases/android")
                .header("X-HOF-Release-Token", "wrong-release-token")
                .contentType(MediaType.APPLICATION_JSON)
                .content(publishReleaseBody(versionCode = 47, fileSize = apk.size.toLong(), sha256 = digest)),
        )
            .andExpect(status().isUnauthorized)
            .andExpect(jsonPath("$.code").value("RELEASE_PUBLISH_UNAUTHORIZED"))

        mvc.perform(
            post("/internal/app-releases/android")
                .contentType(MediaType.APPLICATION_JSON)
                .content(publishReleaseBody(versionCode = 47, fileSize = apk.size.toLong(), sha256 = digest)),
        )
            .andExpect(status().isUnauthorized)
            .andExpect(jsonPath("$.code").value("RELEASE_PUBLISH_UNAUTHORIZED"))

        assertEquals(0, releases.findAll().size)
    }

    @Test
    fun `APK SHA-256 또는 바이트 크기 불일치와 버전 충돌은 409를 반환하고 DB를 부분 반영하지 않는다`() {
        val apk = "verified APK bytes".toByteArray()
        val realDigest = sha256(apk)
        val wrongDigest = sha256("other APK bytes".toByteArray())
        zotServer.registerAndroidBlob(sha256 = realDigest, content = apk)

        // SHA-256 불일치(Zot blob 부재) -> 409 RELEASE_CONFLICT, DB 저장 0건
        mvc.perform(
            post("/internal/app-releases/android")
                .header("X-HOF-Release-Token", TestZotServer.PUBLISH_TOKEN)
                .contentType(MediaType.APPLICATION_JSON)
                .content(publishReleaseBody(versionCode = 48, fileSize = apk.size.toLong(), sha256 = wrongDigest)),
        )
            .andExpect(status().isConflict)
            .andExpect(jsonPath("$.code").value("RELEASE_CONFLICT"))
        assertEquals(0, releases.findAll().size)

        // 바이트 크기 불일치 -> 409 RELEASE_CONFLICT, DB 저장 0건
        mvc.perform(
            post("/internal/app-releases/android")
                .header("X-HOF-Release-Token", TestZotServer.PUBLISH_TOKEN)
                .contentType(MediaType.APPLICATION_JSON)
                .content(publishReleaseBody(versionCode = 48, fileSize = apk.size.toLong() + 1, sha256 = realDigest)),
        )
            .andExpect(status().isConflict)
            .andExpect(jsonPath("$.code").value("RELEASE_CONFLICT"))
        assertEquals(0, releases.findAll().size)

        // 정상 등록 후 같은 versionCode에 다른 APK 게시 -> 409 RELEASE_CONFLICT, 기존 DB 행 보존
        mvc.perform(
            post("/internal/app-releases/android")
                .header("X-HOF-Release-Token", TestZotServer.PUBLISH_TOKEN)
                .contentType(MediaType.APPLICATION_JSON)
                .content(publishReleaseBody(versionCode = 48, fileSize = apk.size.toLong(), sha256 = realDigest)),
        ).andExpect(status().isOk)

        val conflictingApk = "conflicting APK payload".toByteArray()
        val conflictingDigest = sha256(conflictingApk)
        zotServer.registerAndroidBlob(sha256 = conflictingDigest, content = conflictingApk)

        mvc.perform(
            post("/internal/app-releases/android")
                .header("X-HOF-Release-Token", TestZotServer.PUBLISH_TOKEN)
                .contentType(MediaType.APPLICATION_JSON)
                .content(
                    publishReleaseBody(
                        versionCode = 48,
                        fileName = "hof-app-48-conflict.apk",
                        fileSize = conflictingApk.size.toLong(),
                        sha256 = conflictingDigest,
                    ),
                ),
        )
            .andExpect(status().isConflict)
            .andExpect(jsonPath("$.code").value("RELEASE_CONFLICT"))

        val persisted = releases.findAll().single()
        assertEquals(48L, persisted.versionCode)
        assertEquals(realDigest, persisted.sha256)
        assertEquals(apk.size.toLong(), persisted.fileSize)
    }

    private fun postJson(path: String, body: String) =
        mvc.perform(post(path).contentType(MediaType.APPLICATION_JSON).content(body))

    private fun sha256(bytes: ByteArray): String =
        HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes))

    private fun publishReleaseBody(
        versionCode: Long,
        fileSize: Long,
        sha256: String,
        fileName: String = "hof-app-$versionCode.apk",
    ): String = """{
        "versionCode":$versionCode, "versionName":"1.0.0+$versionCode", "fileName":"$fileName",
        "fileSize":$fileSize, "sha256":"$sha256",
        "gitRevision":"0123456789abcdef0123456789abcdef01234567", "jenkinsBuild":$versionCode
    }"""
}
