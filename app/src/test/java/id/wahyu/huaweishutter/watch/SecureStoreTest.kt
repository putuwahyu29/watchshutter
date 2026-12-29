package id.wahyu.huaweishutter.watch

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import javax.crypto.spec.SecretKeySpec

class SecureStoreTest {

    private val key = SecretKeySpec(ByteArray(32) { it.toByte() }, "AES")

    @Test
    fun encryptDecryptRoundTrip() {
        val stored = SecureStore.encryptWithKey("12345678901234567", key)!!
        assertTrue(stored.startsWith("enc1:"))
        assertFalse(stored.contains("12345678901234567"))
        assertEquals("12345678901234567", SecureStore.decryptWithKey(stored, key))
    }

    @Test
    fun decryptRejectsTamperedAndForeignFormats() {
        val stored = SecureStore.encryptWithKey("rahasia", key)!!
        val tampered = stored.dropLast(2) + "AA"
        assertNull(SecureStore.decryptWithKey(tampered, key))
        assertNull(SecureStore.decryptWithKey("plaintext", key))
        assertNull(SecureStore.decryptWithKey(null, key))
        assertNull(SecureStore.decryptWithKey("", key))
        assertNull(SecureStore.decryptWithKey("enc1:onlyonepart", key))
    }

    @Test
    fun isEncryptedFormat() {
        assertTrue(SecureStore.isEncrypted("enc1:iv:ct"))
        assertFalse(SecureStore.isEncrypted("12345678901234567"))
        assertFalse(SecureStore.isEncrypted(null))
        assertFalse(SecureStore.isEncrypted(""))
    }
}
