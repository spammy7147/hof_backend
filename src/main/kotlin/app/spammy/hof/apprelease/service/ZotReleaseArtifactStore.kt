package app.spammy.hof.apprelease.service

import app.spammy.hof.apprelease.config.AppReleaseProperties
import app.spammy.hof.common.error.ApiException
import app.spammy.hof.common.error.ErrorCode
import java.io.IOException
import java.io.InputStream
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.util.Base64
import org.slf4j.LoggerFactory
import org.springframework.stereotype.Component
import tools.jackson.databind.ObjectMapper

data class ChromeExtensionArtifact(
    val digest: String,
    val fileName: String,
    val fileSize: Long,
)

@Component
class ZotReleaseArtifactStore(
    private val properties: AppReleaseProperties,
    private val objectMapper: ObjectMapper,
) {
    private val zot = properties.zot
    private val normalizedBaseUrl: String = zot.baseUrl.trimEnd('/')
    private val basicAuthHeader: String? =
        if (zot.username.isNotBlank() || zot.password.isNotBlank()) {
            val encoded = Base64.getEncoder()
                .encodeToString("${zot.username}:${zot.password}".toByteArray(Charsets.UTF_8))
            "Basic $encoded"
        } else {
            null
        }
    private val httpClient: HttpClient = HttpClient.newBuilder()
        .connectTimeout(zot.connectTimeout)
        .followRedirects(HttpClient.Redirect.NEVER)
        .build()

    fun verifyAndroidBlob(sha256: String, expectedSize: Long) {
        val normalizedSha = sha256.lowercase()
        val uri = blobUri(zot.androidRepository, "sha256:$normalizedSha")
        val request = requestBuilder(uri)
            .method("HEAD", HttpRequest.BodyPublishers.noBody())
            .build()
        val response = send(request, HttpResponse.BodyHandlers.discarding(), "APK 메타데이터 확인")
        when (response.statusCode()) {
            200 -> {
                val contentLength = response.headers().firstValueAsLong("Content-Length")
                if (contentLength.isEmpty || contentLength.asLong != expectedSize) {
                    throw ApiException(
                        ErrorCode.RELEASE_CONFLICT,
                        "APK 파일의 크기 또는 SHA-256이 등록 정보와 일치하지 않습니다.",
                    )
                }
            }
            404 -> throw ApiException(
                ErrorCode.RELEASE_CONFLICT,
                "APK 파일을 Zot 레지스트리에서 찾을 수 없거나 SHA-256이 일치하지 않습니다.",
            )
            else -> {
                log.warn("Zot HEAD {} failed with status {}", uri.path, response.statusCode())
                throw ApiException(ErrorCode.HOF_REQUEST_FAILED, "Zot 레지스트리에서 APK를 확인하지 못했습니다.")
            }
        }
    }

    fun openAndroidBlob(sha256: String, expectedSize: Long): InputStream {
        val uri = blobUri(zot.androidRepository, "sha256:${sha256.lowercase()}")
        val request = requestBuilder(uri).GET().build()
        val response = send(request, HttpResponse.BodyHandlers.ofInputStream(), "APK 다운로드")
        if (response.statusCode() == 404) {
            response.body().close()
            throw ApiException(ErrorCode.RESOURCE_NOT_FOUND, "APK 파일을 저장소에서 찾을 수 없습니다.")
        }
        if (response.statusCode() != 200) {
            response.body().close()
            log.warn("Zot GET {} failed with status {}", uri.path, response.statusCode())
            throw ApiException(ErrorCode.HOF_REQUEST_FAILED, "Zot 레지스트리에서 APK를 다운로드하지 못했습니다.")
        }
        val contentLength = response.headers().firstValueAsLong("Content-Length")
        if (contentLength.isPresent && contentLength.asLong != expectedSize) {
            response.body().close()
            throw ApiException(ErrorCode.RELEASE_CONFLICT, "저장된 APK 파일 크기가 등록 정보와 일치하지 않습니다.")
        }
        return response.body()
    }

    fun resolveLatestChromeExtension(): ChromeExtensionArtifact {
        val uri = manifestUri(zot.extensionRepository, "latest")
        val request = requestBuilder(uri)
            .header("Accept", MANIFEST_ACCEPT)
            .GET()
            .build()
        val response = send(request, HttpResponse.BodyHandlers.ofString(Charsets.UTF_8), "Chrome 확장 매니페스트 조회")
        if (response.statusCode() == 404) {
            throw ApiException(ErrorCode.RESOURCE_NOT_FOUND, "등록된 Chrome 확장 프로그램이 없습니다.")
        }
        if (response.statusCode() != 200) {
            log.warn("Zot GET {} failed with status {}", uri.path, response.statusCode())
            throw ApiException(ErrorCode.HOF_REQUEST_FAILED, "Zot 레지스트리에서 Chrome 확장 정보를 조회하지 못했습니다.")
        }

        val root = try {
            objectMapper.readTree(response.body())
        } catch (ex: Exception) {
            log.warn("Invalid OCI manifest JSON from Zot {}", uri.path, ex)
            throw ApiException(ErrorCode.RESOURCE_NOT_FOUND, "등록된 Chrome 확장 프로그램이 없습니다.")
        }
        val firstLayer = root.path("layers").firstOrNull()
            ?: throw ApiException(ErrorCode.RESOURCE_NOT_FOUND, "등록된 Chrome 확장 프로그램이 없습니다.")
        val digest = firstLayer.path("digest").asString("")
        val size = firstLayer.path("size").asLong(-1L)
        val title = firstLayer.path("annotations").path(OCI_TITLE_ANNOTATION).asString("")

        if (!SHA256_DIGEST.matches(digest) || size <= 0L || !EXTENSION_FILE_NAME.matches(title)) {
            throw ApiException(ErrorCode.RESOURCE_NOT_FOUND, "등록된 Chrome 확장 프로그램이 없습니다.")
        }
        return ChromeExtensionArtifact(digest = digest, fileName = title, fileSize = size)
    }

    fun openChromeExtensionBlob(artifact: ChromeExtensionArtifact): InputStream {
        val uri = blobUri(zot.extensionRepository, artifact.digest)
        val request = requestBuilder(uri).GET().build()
        val response = send(request, HttpResponse.BodyHandlers.ofInputStream(), "Chrome 확장 다운로드")
        if (response.statusCode() == 404) {
            response.body().close()
            throw ApiException(ErrorCode.RESOURCE_NOT_FOUND, "등록된 Chrome 확장 프로그램이 없습니다.")
        }
        if (response.statusCode() != 200) {
            response.body().close()
            log.warn("Zot GET {} failed with status {}", uri.path, response.statusCode())
            throw ApiException(ErrorCode.HOF_REQUEST_FAILED, "Zot 레지스트리에서 Chrome 확장 파일을 다운로드하지 못했습니다.")
        }
        val contentLength = response.headers().firstValueAsLong("Content-Length")
        if (contentLength.isPresent && contentLength.asLong != artifact.fileSize) {
            response.body().close()
            throw ApiException(ErrorCode.RELEASE_CONFLICT, "저장된 Chrome 확장 파일 크기가 매니페스트와 일치하지 않습니다.")
        }
        return response.body()
    }

    private fun blobUri(repository: String, digest: String): URI =
        URI.create("$normalizedBaseUrl/v2/${validateRepository(repository)}/blobs/$digest")

    private fun manifestUri(repository: String, reference: String): URI =
        URI.create("$normalizedBaseUrl/v2/${validateRepository(repository)}/manifests/$reference")

    private fun validateRepository(repository: String): String {
        val trimmed = repository.trim().trim('/')
        if (!REPOSITORY_NAME.matches(trimmed)) {
            throw ApiException(ErrorCode.INVALID_REQUEST, "유효하지 않은 Zot 리포지토리 이름입니다.")
        }
        return trimmed
    }

    private fun requestBuilder(uri: URI): HttpRequest.Builder {
        val builder = HttpRequest.newBuilder(uri)
            .timeout(zot.requestTimeout)
        basicAuthHeader?.let { builder.header("Authorization", it) }
        return builder
    }

    private fun <T> send(
        request: HttpRequest,
        handler: HttpResponse.BodyHandler<T>,
        operation: String,
    ): HttpResponse<T> =
        try {
            httpClient.send(request, handler)
        } catch (ex: InterruptedException) {
            Thread.currentThread().interrupt()
            log.warn("Interrupted during Zot {} ({})", operation, request.uri().path, ex)
            throw ApiException(ErrorCode.HOF_REQUEST_FAILED, "Zot 레지스트리 통신이 중단되었습니다.")
        } catch (ex: IOException) {
            log.warn("I/O error during Zot {} ({}): {}", operation, request.uri().path, ex.message)
            throw ApiException(ErrorCode.HOF_REQUEST_FAILED, "Zot 레지스트리에 연결하지 못했습니다.")
        }

    companion object {
        private val log = LoggerFactory.getLogger(ZotReleaseArtifactStore::class.java)
        private const val MANIFEST_ACCEPT =
            "application/vnd.oci.image.manifest.v1+json, application/vnd.docker.distribution.manifest.v2+json"
        private const val OCI_TITLE_ANNOTATION = "org.opencontainers.image.title"
        private val SHA256_DIGEST = Regex("^sha256:[0-9a-f]{64}$")
        private val EXTENSION_FILE_NAME = Regex("^[A-Za-z0-9][A-Za-z0-9._-]{0,250}\\.zip$")
        private val REPOSITORY_NAME = Regex("^[a-z0-9]+(?:[._/-][a-z0-9]+)*$")
    }
}
