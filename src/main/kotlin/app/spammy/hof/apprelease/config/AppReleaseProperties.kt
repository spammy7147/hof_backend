package app.spammy.hof.apprelease.config

import java.time.Duration
import org.springframework.boot.context.properties.ConfigurationProperties

@ConfigurationProperties("hof.app-release")
data class AppReleaseProperties(
    val publishToken: String = "",
    val zot: ZotProperties = ZotProperties(),
) {
    data class ZotProperties(
        val baseUrl: String = "https://registry.spammy.app",
        val username: String = "",
        val password: String = "",
        val androidRepository: String = "hof-app-android",
        val extensionRepository: String = "hof-chrome-extension",
        val connectTimeout: Duration = Duration.ofSeconds(5),
        val requestTimeout: Duration = Duration.ofSeconds(30),
    )
}
