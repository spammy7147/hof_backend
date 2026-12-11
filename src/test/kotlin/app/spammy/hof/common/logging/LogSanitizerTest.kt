package app.spammy.hof.common.logging

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class LogSanitizerTest {
    @Test
    fun sanitizeBodyMasksPasswordFields() {
        val sanitized = LogSanitizer.sanitizeBody(
            """{"loginId":"abcd12","password":"qwer12","pass":"secret"}""",
        )

        assertTrue(sanitized.contains(""""loginId":"abcd12""""))
        assertTrue(sanitized.contains(""""password":"***""""))
        assertTrue(sanitized.contains(""""pass":"***""""))
        assertFalse(sanitized.contains("qwer12"))
        assertFalse(sanitized.contains("secret"))
    }

    @Test
    fun sanitizeBodyMasksConcreteAccessAndRefreshTokenFields() {
        val sanitized = LogSanitizer.sanitizeBody(
            """{"accessToken":"access-secret","refreshToken":"refresh-secret"}""",
        )

        assertTrue(sanitized.contains(""""accessToken":"***""""))
        assertTrue(sanitized.contains(""""refreshToken":"***""""))
        assertFalse(sanitized.contains("access-secret"))
        assertFalse(sanitized.contains("refresh-secret"))
    }

    @Test
    fun sanitizeBodyHandlesEmptyBodyAndCaseInsensitiveSensitiveFields() {
        assertEquals("", LogSanitizer.sanitizeBody(""))
        val sanitized = LogSanitizer.sanitizeBody(
            """{"PASSWORD":"p1","encryptedPassword":"enc","cookieValue":"cv","Authorization":"Bearer x"}""",
        )

        assertTrue(sanitized.contains(""""PASSWORD":"***""""))
        assertTrue(sanitized.contains(""""encryptedPassword":"***""""))
        assertTrue(sanitized.contains(""""cookieValue":"***""""))
        assertTrue(sanitized.contains(""""Authorization":"***""""))
        assertFalse(sanitized.contains("p1"))
        assertFalse(sanitized.contains("Bearer x"))
    }

    @Test
    fun sanitizeHeaderMasksSensitiveHeaders() {
        assertEquals("Authorization=<masked>", LogSanitizer.sanitizeHeader("Authorization", "Bearer token"))
        assertEquals("Cookie=<masked>", LogSanitizer.sanitizeHeader("Cookie", "PHPSESSID=abc"))
        assertEquals("SET-COOKIE=<masked>", LogSanitizer.sanitizeHeader("SET-COOKIE", "PHPSESSID=abc"))
        assertEquals("X-API-Key=<masked>", LogSanitizer.sanitizeHeader("X-API-Key", "secret"))
        assertEquals("User-Agent=Spammy", LogSanitizer.sanitizeHeader("User-Agent", "Spammy"))
        assertEquals("X-Empty=", LogSanitizer.sanitizeHeader("X-Empty", ""))
    }

    @Test
    fun previewTruncatesLongValuesAndPreservesBoundaryLengths() {
        assertEquals("", LogSanitizer.preview("", maxLength = 4))
        assertEquals("abcd", LogSanitizer.preview("abcd", maxLength = 4))
        assertEquals("abcd...(6 chars)", LogSanitizer.preview("abcdef", maxLength = 4))
        assertEquals("...(3 chars)", LogSanitizer.preview("abc", maxLength = 0))
    }
}
