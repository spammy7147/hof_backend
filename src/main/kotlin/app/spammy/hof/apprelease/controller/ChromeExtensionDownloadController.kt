package app.spammy.hof.apprelease.controller

import app.spammy.hof.apprelease.service.ChromeExtensionArtifact
import app.spammy.hof.apprelease.service.ZotReleaseArtifactStore
import org.springframework.core.io.InputStreamResource
import org.springframework.core.io.Resource
import org.springframework.http.ContentDisposition
import org.springframework.http.HttpHeaders
import org.springframework.http.MediaType
import org.springframework.http.ResponseEntity
import org.springframework.web.bind.annotation.GetMapping
import org.springframework.web.bind.annotation.RequestMapping
import org.springframework.web.bind.annotation.RequestMethod
import org.springframework.web.bind.annotation.RestController

@RestController
class ChromeExtensionDownloadController(
    private val artifactStore: ZotReleaseArtifactStore,
) {
    @GetMapping("/extension/lastest")
    fun downloadLatest(): ResponseEntity<Resource> {
        val artifact = artifactStore.resolveLatestChromeExtension()
        val stream = artifactStore.openChromeExtensionBlob(artifact)
        return headersFor(artifact).body(InputStreamResource(stream))
    }

    @RequestMapping(path = ["/extension/lastest"], method = [RequestMethod.HEAD])
    fun headLatest(): ResponseEntity<Void> {
        val artifact = artifactStore.resolveLatestChromeExtension()
        return headersFor(artifact).build()
    }

    private fun headersFor(artifact: ChromeExtensionArtifact): ResponseEntity.BodyBuilder =
        ResponseEntity.ok()
            .contentType(ZIP_MEDIA_TYPE)
            .contentLength(artifact.fileSize)
            .header(HttpHeaders.CACHE_CONTROL, "no-store")
            .header(
                HttpHeaders.CONTENT_DISPOSITION,
                ContentDisposition.attachment().filename(artifact.fileName).build().toString(),
            )

    companion object {
        private val ZIP_MEDIA_TYPE = MediaType.parseMediaType("application/zip")
    }
}
