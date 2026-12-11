package app.spammy.hof.auth.service

import app.spammy.hof.auth.config.AuthProperties
import app.spammy.hof.auth.config.JwtCryptoConfig
import app.spammy.hof.common.time.TimeProvider
import java.time.Duration
import java.time.Instant
import java.util.Base64
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import org.springframework.security.oauth2.jwt.JwtException
import org.springframework.security.oauth2.jwt.JwtValidationException

class JwtTokenServiceTest {
    private var now: Instant = INITIAL_NOW
    private val timeProvider = TimeProvider { now }
    private val properties = AuthProperties(
        jwtSecret = "AQIDBAUGBwgJCgsMDQ4PEBESExQVFhcYGRobHB0eHyA=",
        credentialEncryptionKey = "ICEiIyQlJicoKSorLC0uLzAxMjM0NTY3ODk6Ozw9Pj8=",
        cookieEncryptionKey = "KSorLC0uLzAxMjM0NTY3ODk6Ozw9Pj9AQUJDREVGR0g=",
        accessTokenTtl = Duration.ofMinutes(30),
        issuer = "hof-backend",
        audience = "hof-api",
    )
    private val cryptoConfig = JwtCryptoConfig(properties, timeProvider)
    private val service = JwtTokenService(cryptoConfig.jwtEncoder(), properties, timeProvider)

    @Test
    fun issuesHs256AccessTokenWithAccountSubjectAndThirtyMinuteLifetime() {
        val issued = service.issue(42L)
        val jwt = cryptoConfig.jwtDecoder().decode(issued.value)

        assertEquals("42", jwt.subject)
        assertEquals("hof-backend", jwt.getClaimAsString("iss"))
        assertEquals(listOf("hof-api"), jwt.audience)
        assertEquals(INITIAL_NOW.epochSecond, requireNotNull(jwt.issuedAt).epochSecond)
        assertEquals(INITIAL_NOW.plus(Duration.ofMinutes(30)).epochSecond, requireNotNull(jwt.expiresAt).epochSecond)
        assertEquals(requireNotNull(jwt.expiresAt).epochSecond, issued.expiresAt.epochSecond)
        assertEquals("HS256", jwt.headers["alg"])
    }

    @Test
    fun rejectsExpiredTokenWhenClockAdvancesPastExpirationAndClockSkew() {
        val issued = service.issue(42L)
        val decoder = cryptoConfig.jwtDecoder()

        now = INITIAL_NOW.plus(Duration.ofMinutes(31)).plusSeconds(1)

        assertFailsWith<JwtValidationException> {
            decoder.decode(issued.value)
        }
    }

    @Test
    fun rejectsTokenWithWrongSecretIssuerAudienceOrMalformedFormat() {
        val issued = service.issue(42L)
        val differentSecretDecoder = JwtCryptoConfig(
            properties.copy(jwtSecret = Base64.getEncoder().encodeToString(ByteArray(32) { 9 })),
            timeProvider,
        ).jwtDecoder()
        val differentIssuerDecoder = JwtCryptoConfig(
            properties.copy(issuer = "other-issuer"),
            timeProvider,
        ).jwtDecoder()
        val differentAudienceDecoder = JwtCryptoConfig(
            properties.copy(audience = "other-audience"),
            timeProvider,
        ).jwtDecoder()

        assertFailsWith<JwtException> { differentSecretDecoder.decode(issued.value) }
        assertFailsWith<JwtValidationException> { differentIssuerDecoder.decode(issued.value) }
        assertFailsWith<JwtValidationException> { differentAudienceDecoder.decode(issued.value) }
        assertFailsWith<JwtException> { cryptoConfig.jwtDecoder().decode("") }
        assertFailsWith<JwtException> { cryptoConfig.jwtDecoder().decode("not.a.jwt") }
    }

    @Test
    fun rejectsInvalidOrShortHs256SecretConfiguration() {
        val shortSecret = Base64.getEncoder().encodeToString(ByteArray(31))

        assertFailsWith<IllegalArgumentException> {
            JwtCryptoConfig(properties.copy(jwtSecret = "not-base64!!!"), timeProvider).jwtEncoder()
        }
        assertFailsWith<IllegalArgumentException> {
            JwtCryptoConfig(properties.copy(jwtSecret = shortSecret), timeProvider).jwtDecoder()
        }
    }

    private companion object {
        val INITIAL_NOW: Instant = Instant.parse("2026-07-13T00:00:00Z")
    }
}
