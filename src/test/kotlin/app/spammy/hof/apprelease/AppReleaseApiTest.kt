package app.spammy.hof.apprelease

import app.spammy.hof.apprelease.repository.AppReleaseQueryRepository
import app.spammy.hof.apprelease.repository.AppReleaseRepository
import com.sun.net.httpserver.HttpExchange
import com.sun.net.httpserver.HttpServer
import java.net.InetSocketAddress
import java.security.MessageDigest
import java.util.Base64
import java.util.HexFormat
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.assertEquals
import org.junit.jupiter.api.AfterAll
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc
import org.springframework.http.HttpHeaders
import org.springframework.http.MediaType
import org.springframework.test.context.ActiveProfiles
import org.springframework.test.context.DynamicPropertyRegistry
import org.springframework.test.context.DynamicPropertySource
import org.springframework.test.web.servlet.MockMvc
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders.head
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post
import org.springframework.test.web.servlet.result.MockMvcResultMatchers.content
import org.springframework.test.web.servlet.result.MockMvcResultMatchers.header
import org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath
import org.springframework.test.web.servlet.result.MockMvcResultMatchers.status

@ActiveProfiles("test")
@SpringBootTest
@AutoConfigureMockMvc
class AppReleaseApiTest(
    @Autowired private val mockMvc: MockMvc,
    @Autowired private val repository: AppReleaseRepository,
    @Autowired private val queries: AppReleaseQueryRepository,
) {
    private val apkBytes = "signed-apk-fixture".toByteArray()
    private val fileName = "hof-app-1.0.0-build-46.apk"

    @BeforeEach
    fun prepareArtifacts() {
        zot.reset()
        zot.putBlob(ANDROID_REPO, apkBytes)
    }

    @AfterEach
    fun cleanDatabase() {
        repository.deleteAll(queries.findAll())
        zot.reset()
    }

    @Test
    fun jenkinsPublishesAndClientsReadAndDownloadReleaseFromZotWithoutBearerToken() {
        mockMvc.perform(
            post("/internal/app-releases/android")
                .header("X-HOF-Release-Token", PUBLISH_TOKEN)
                .contentType(MediaType.APPLICATION_JSON)
                .content(publishBody()),
        )
            .andExpect(status().isOk)
            .andExpect(jsonPath("$.versionCode").value(46))
            .andExpect(jsonPath("$.versionName").value("1.0.0+46"))
            .andExpect(jsonPath("$.downloadUrl").value("/api/app-releases/android/46/download"))

        mockMvc.perform(get("/api/app-releases/android/latest").param("currentVersionCode", "45"))
            .andExpect(status().isOk)
            .andExpect(jsonPath("$.updateAvailable").value(true))
            .andExpect(jsonPath("$.release.sha256").value(sha256(apkBytes)))

        mockMvc.perform(get("/api/app-releases/android/46/download"))
            .andExpect(status().isOk)
            .andExpect(content().contentType("application/vnd.android.package-archive"))
            .andExpect(content().bytes(apkBytes))
            .andExpect(header().longValue(HttpHeaders.CONTENT_LENGTH, apkBytes.size.toLong()))
            .andExpect(header().string(HttpHeaders.ETAG, "\"${sha256(apkBytes)}\""))
            .andExpect(header().string(HttpHeaders.CONTENT_DISPOSITION, "attachment; filename=\"$fileName\""))

        mockMvc.perform(get("/api/app-releases/android/latest/download"))
            .andExpect(status().isOk)
            .andExpect(content().contentType("application/vnd.android.package-archive"))
            .andExpect(content().bytes(apkBytes))
            .andExpect(header().string(HttpHeaders.CACHE_CONTROL, "no-store"))
            .andExpect(header().string(HttpHeaders.CONTENT_DISPOSITION, "attachment; filename=\"$fileName\""))
    }

    @Test
    fun chromeExtensionDownloadStreamsLatestZotArtifactAndHeadSkipsBlobDownload() {
        for (version in 1..2) {
            val name = "hof-chrome-extension-$version.zip"
            val bytes = "extension-zip-$version".toByteArray()
            zot.putExtensionManifest(tag = "latest", fileName = name, bytes = bytes)

            mockMvc.perform(get("/extension/lastest"))
                .andExpect(status().isOk)
                .andExpect(content().contentType("application/zip"))
                .andExpect(content().bytes(bytes))
                .andExpect(header().longValue(HttpHeaders.CONTENT_LENGTH, bytes.size.toLong()))
                .andExpect(header().string(HttpHeaders.CACHE_CONTROL, "no-store"))
                .andExpect(header().string(HttpHeaders.CONTENT_DISPOSITION, "attachment; filename=\"$name\""))

            val blobGetsBeforeHead = zot.blobGetCount.get()
            mockMvc.perform(head("/extension/lastest"))
                .andExpect(status().isOk)
                .andExpect(header().longValue(HttpHeaders.CONTENT_LENGTH, bytes.size.toLong()))
                .andExpect(header().string(HttpHeaders.CONTENT_DISPOSITION, "attachment; filename=\"$name\""))
            assertEquals(blobGetsBeforeHead, zot.blobGetCount.get())
        }
    }

    @Test
    fun chromeExtensionDownloadRejectsMissingManifestAndUnsafeArtifactTitle() {
        mockMvc.perform(get("/extension/lastest")).andExpect(status().isNotFound)

        zot.putExtensionManifest(tag = "latest", fileName = "../outside.zip", bytes = "bad".toByteArray())
        mockMvc.perform(get("/extension/lastest")).andExpect(status().isNotFound)

        zot.putExtensionManifest(tag = "latest", fileName = "extension.exe", bytes = "bad".toByteArray())
        mockMvc.perform(get("/extension/lastest")).andExpect(status().isNotFound)
    }

    @Test
    fun publishRequiresDedicatedTokenAndMatchingZotBlobMetadata() {
        mockMvc.perform(
            post("/internal/app-releases/android")
                .header("X-HOF-Release-Token", "wrong-token")
                .contentType(MediaType.APPLICATION_JSON)
                .content(publishBody()),
        )
            .andExpect(status().isUnauthorized)
            .andExpect(jsonPath("$.code").value("RELEASE_PUBLISH_UNAUTHORIZED"))

        mockMvc.perform(
            post("/internal/app-releases/android")
                .header("X-HOF-Release-Token", PUBLISH_TOKEN)
                .contentType(MediaType.APPLICATION_JSON)
                .content(publishBody(sha256 = "0".repeat(64))),
        )
            .andExpect(status().isConflict)
            .andExpect(jsonPath("$.code").value("RELEASE_CONFLICT"))

        mockMvc.perform(
            post("/internal/app-releases/android")
                .header("X-HOF-Release-Token", PUBLISH_TOKEN)
                .contentType(MediaType.APPLICATION_JSON)
                .content(publishBody(fileSize = apkBytes.size.toLong() + 1)),
        )
            .andExpect(status().isConflict)
            .andExpect(jsonPath("$.code").value("RELEASE_CONFLICT"))
    }

    @Test
    fun repeatedIdenticalPublishIsIdempotent() {
        repeat(2) {
            mockMvc.perform(
                post("/internal/app-releases/android")
                    .header("X-HOF-Release-Token", PUBLISH_TOKEN)
                    .contentType(MediaType.APPLICATION_JSON)
                    .content(publishBody()),
            ).andExpect(status().isOk)
        }

        assertEquals(1, queries.findAll().size)
    }

    @Test
    fun actuatorHealthProbesAreAccessibleWithoutAuthentication() {
        mockMvc.perform(get("/actuator/health/liveness"))
            .andExpect(status().isOk)
            .andExpect(jsonPath("$.status").value("UP"))
    }

    private fun publishBody(
        sha256: String = sha256(apkBytes),
        fileSize: Long = apkBytes.size.toLong(),
    ): String =
        """
        {
          "versionCode": 46,
          "versionName": "1.0.0+46",
          "fileName": "$fileName",
          "fileSize": $fileSize,
          "sha256": "$sha256",
          "gitRevision": "0123456789abcdef0123456789abcdef01234567",
          "jenkinsBuild": 46
        }
        """.trimIndent()

    private class FakeZotRegistry {
        private val server: HttpServer = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        private val blobs = ConcurrentHashMap<String, ByteArray>()
        private val manifests = ConcurrentHashMap<String, String>()
        val blobGetCount = AtomicInteger(0)

        val baseUrl: String
            get() = "http://127.0.0.1:${server.address.port}"

        init {
            server.createContext("/v2/") { exchange -> handle(exchange) }
            server.start()
        }

        fun reset() {
            blobs.clear()
            manifests.clear()
            blobGetCount.set(0)
        }

        fun putBlob(repo: String, bytes: ByteArray): String {
            val digest = "sha256:${sha256(bytes)}"
            blobs["$repo/$digest"] = bytes
            return digest
        }

        fun putExtensionManifest(tag: String, fileName: String, bytes: ByteArray) {
            val digest = putBlob(EXTENSION_REPO, bytes)
            manifests["$EXTENSION_REPO/$tag"] =
                """
                {
                  "schemaVersion": 2,
                  "mediaType": "application/vnd.oci.image.manifest.v1+json",
                  "artifactType": "application/zip",
                  "layers": [
                    {
                      "mediaType": "application/zip",
                      "digest": "$digest",
                      "size": ${bytes.size},
                      "annotations": {
                        "org.opencontainers.image.title": "$fileName"
                      }
                    }
                  ]
                }
                """.trimIndent()
        }

        fun stop() {
            server.stop(0)
        }

        private fun handle(exchange: HttpExchange) {
            try {
                if (exchange.requestHeaders.getFirst("Authorization") != EXPECTED_AUTH) {
                    exchange.sendResponseHeaders(401, -1)
                    return
                }
                val path = exchange.requestURI.path.removePrefix("/v2/")
                val parts = path.split("/")
                if (parts.size != 3) {
                    exchange.sendResponseHeaders(404, -1)
                    return
                }
                val (repo, kind, ref) = parts
                when (kind) {
                    "blobs" -> handleBlob(exchange, "$repo/$ref")
                    "manifests" -> handleManifest(exchange, "$repo/$ref")
                    else -> exchange.sendResponseHeaders(404, -1)
                }
            } finally {
                exchange.close()
            }
        }

        private fun handleBlob(exchange: HttpExchange, key: String) {
            val bytes = blobs[key]
            if (bytes == null) {
                exchange.sendResponseHeaders(404, -1)
                return
            }
            when (exchange.requestMethod) {
                "HEAD" -> {
                    exchange.responseHeaders.add("Content-Length", bytes.size.toString())
                    exchange.sendResponseHeaders(200, -1)
                }
                "GET" -> {
                    blobGetCount.incrementAndGet()
                    exchange.sendResponseHeaders(200, bytes.size.toLong())
                    exchange.responseBody.use { it.write(bytes) }
                }
                else -> exchange.sendResponseHeaders(405, -1)
            }
        }

        private fun handleManifest(exchange: HttpExchange, key: String) {
            val body = manifests[key]
            if (body == null) {
                exchange.sendResponseHeaders(404, -1)
                return
            }
            val bytes = body.toByteArray(Charsets.UTF_8)
            exchange.responseHeaders.add("Content-Type", "application/vnd.oci.image.manifest.v1+json")
            exchange.sendResponseHeaders(200, bytes.size.toLong())
            exchange.responseBody.use { it.write(bytes) }
        }
    }

    companion object {
        private const val PUBLISH_TOKEN = "test-release-publish-token"
        private const val ZOT_USER = "zot-test-user"
        private const val ZOT_PASS = "zot-test-pass"
        private const val ANDROID_REPO = "hof-app-android"
        private const val EXTENSION_REPO = "hof-chrome-extension"
        private val EXPECTED_AUTH = "Basic " + Base64.getEncoder()
            .encodeToString("$ZOT_USER:$ZOT_PASS".toByteArray(Charsets.UTF_8))
        private val zot = FakeZotRegistry()

        @JvmStatic
        @DynamicPropertySource
        fun releaseProperties(registry: DynamicPropertyRegistry) {
            registry.add("hof.app-release.publish-token") { PUBLISH_TOKEN }
            registry.add("hof.app-release.zot.base-url") { zot.baseUrl }
            registry.add("hof.app-release.zot.username") { ZOT_USER }
            registry.add("hof.app-release.zot.password") { ZOT_PASS }
            registry.add("hof.app-release.zot.android-repository") { ANDROID_REPO }
            registry.add("hof.app-release.zot.extension-repository") { EXTENSION_REPO }
        }

        @JvmStatic
        @AfterAll
        fun stopFakeZot() {
            zot.stop()
        }

        private fun sha256(bytes: ByteArray): String =
            HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes))
    }
}
