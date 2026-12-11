package app.spammy.hof.account.service

import java.util.Base64
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotEquals

class AesGcmCredentialCipherTest {
    private val key = Base64.getEncoder().encodeToString(ByteArray(32) { index -> (index + 1).toByte() })

    @Test
    fun encryptsWithRandomNonceAndDecryptsToOriginalPassword() {
        val cipher = AesGcmCredentialCipher(key)

        val first = cipher.encrypt("hof-password")
        val second = cipher.encrypt("hof-password")

        assertNotEquals(first, second)
        assertEquals("hof-password", cipher.decrypt(first))
        assertEquals("hof-password", cipher.decrypt(second))
    }

    @Test
    fun rejectsCiphertextEncryptedWithAnotherKey() {
        val encrypted = AesGcmCredentialCipher(key).encrypt("hof-password")
        val anotherKey = Base64.getEncoder().encodeToString(ByteArray(32) { index -> (index + 2).toByte() })

        assertFailsWith<IllegalArgumentException> {
            AesGcmCredentialCipher(anotherKey).decrypt(encrypted)
        }
    }

    @Test
    fun encryptsEmptyAndUtf8PasswordsRoundTrip() {
        val cipher = AesGcmCredentialCipher(key)

        assertEquals("", cipher.decrypt(cipher.encrypt("")))
        assertEquals("비밀번호!@#123", cipher.decrypt(cipher.encrypt("비밀번호!@#123")))
    }

    @Test
    fun rejectsMalformedOrTamperedCiphertext() {
        val cipher = AesGcmCredentialCipher(key)
        val encrypted = cipher.encrypt("hof-password")
        val tampered = encrypted.dropLast(1) + if (encrypted.last() == 'A') "B" else "A"
        val shortNonce = Base64.getUrlEncoder().withoutPadding().encodeToString(ByteArray(8))
        val dummyCiphertext = Base64.getUrlEncoder().withoutPadding().encodeToString(ByteArray(24))

        assertFailsWith<IllegalArgumentException> { cipher.decrypt("") }
        assertFailsWith<IllegalArgumentException> { cipher.decrypt("plain-password") }
        assertFailsWith<IllegalArgumentException> { cipher.decrypt("v2.$shortNonce.$dummyCiphertext") }
        assertFailsWith<IllegalArgumentException> { cipher.decrypt("v1.$shortNonce.$dummyCiphertext") }
        assertFailsWith<IllegalArgumentException> { cipher.decrypt(tampered) }
    }

    @Test
    fun requiresExactly256BitBase64Key() {
        val shortKey = Base64.getEncoder().encodeToString(ByteArray(16))
        val thirtyOneByteKey = Base64.getEncoder().encodeToString(ByteArray(31))
        val thirtyThreeByteKey = Base64.getEncoder().encodeToString(ByteArray(33))

        assertFailsWith<IllegalArgumentException> { AesGcmCredentialCipher("") }
        assertFailsWith<IllegalArgumentException> { AesGcmCredentialCipher("not-valid-base64!!!") }
        assertFailsWith<IllegalArgumentException> { AesGcmCredentialCipher(shortKey) }
        assertFailsWith<IllegalArgumentException> { AesGcmCredentialCipher(thirtyOneByteKey) }
        assertFailsWith<IllegalArgumentException> { AesGcmCredentialCipher(thirtyThreeByteKey) }
    }
}
