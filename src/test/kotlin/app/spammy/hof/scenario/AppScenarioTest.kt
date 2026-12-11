package app.spammy.hof.scenario

import app.spammy.hof.auth.dto.TokenResponse
import app.spammy.hof.external.model.HofHttpMethod
import app.spammy.hof.external.model.HofHttpResponse
import java.security.MessageDigest
import java.util.HexFormat
import kotlin.test.assertNotEquals
import org.junit.jupiter.api.Test
import org.springframework.http.HttpHeaders
import org.springframework.http.MediaType
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post
import org.springframework.test.web.servlet.result.MockMvcResultMatchers.content
import org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath
import org.springframework.test.web.servlet.result.MockMvcResultMatchers.status

class AppScenarioTest : ScenarioTestSupport() {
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

    private fun postJson(path: String, body: String) =
        mvc.perform(post(path).contentType(MediaType.APPLICATION_JSON).content(body))
}
