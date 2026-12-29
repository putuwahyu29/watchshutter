package id.wahyu.huaweishutter.watch

import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Log
import java.security.KeyStore
import java.util.Base64
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/**
 * Enkripsi nilai sensitif (Account ID, secret key jam) dengan
 * AES-256-GCM; kunci dibuat dan disimpan di Android Keystore,
 * tidak pernah keluar dari perangkat. Tanpa library tambahan.
 *
 * Format tersimpan: "enc1:<base64 IV>:<base64 ciphertext>".
 * Semua kegagalan mengembalikan null agar pemanggil bisa fallback
 * aman fail-closed (tidak crash, tidak jatuh ke plaintext).
 */
object SecureStore {
    private const val TAG = "WatchShutter"
    private const val KEY_ALIAS = "watchshutter_secure_store"
    private const val PREFIX = "enc1:"
    private const val TRANSFORMATION = "AES/GCM/NoPadding"

    private fun key(): SecretKey? = runCatching {
        val ks = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        (ks.getEntry(KEY_ALIAS, null) as? KeyStore.SecretKeyEntry)?.secretKey
            ?: run {
                val generator = KeyGenerator.getInstance(
                    KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore"
                )
                generator.init(
                    KeyGenParameterSpec.Builder(
                        KEY_ALIAS,
                        KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT
                    )
                        .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                        .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                        .setKeySize(256)
                        .build()
                )
                generator.generateKey()
            }
    }.onFailure { Log.w(TAG, "Keystore tidak tersedia: ${it.message}") }
        .getOrNull()

    /** Enkripsi [plain]; null bila Keystore/kripto gagal. */
    fun encrypt(plain: String): String? {
        if (plain.isEmpty()) return null
        val secretKey = key() ?: return null
        return encryptWithKey(plain, secretKey)
            .also { if (it == null) Log.w(TAG, "Enkripsi gagal") }
    }

    /** Bagian murni enkripsi (bisa diuji JVM dengan kunci biasa). */
    fun encryptWithKey(plain: String, secretKey: SecretKey): String? =
        runCatching {
            val cipher = Cipher.getInstance(TRANSFORMATION)
            cipher.init(Cipher.ENCRYPT_MODE, secretKey)
            val iv = cipher.iv
            val ct = cipher.doFinal(plain.toByteArray(Charsets.UTF_8))
            PREFIX +
                Base64.getEncoder().encodeToString(iv) + ":" +
                Base64.getEncoder().encodeToString(ct)
        }.getOrNull()

    /** Dekripsi nilai berformat enc1:; null bila gagal/bukan formatnya. */
    fun decrypt(stored: String?): String? {
        if (stored.isNullOrEmpty() || !stored.startsWith(PREFIX)) return null
        val parts = stored.removePrefix(PREFIX).split(":")
        if (parts.size != 2) return null
        val secretKey = key() ?: return null
        return decryptWithKey(stored, secretKey)
            .also { if (it == null) Log.w(TAG, "Dekripsi gagal") }
    }

    /** Bagian murni dekripsi (bisa diuji JVM dengan kunci biasa). */
    fun decryptWithKey(stored: String?, secretKey: SecretKey): String? {
        if (stored.isNullOrEmpty() || !stored.startsWith(PREFIX)) return null
        val parts = stored.removePrefix(PREFIX).split(":")
        if (parts.size != 2) return null
        return runCatching {
            val iv = Base64.getDecoder().decode(parts[0])
            val ct = Base64.getDecoder().decode(parts[1])
            val cipher = Cipher.getInstance(TRANSFORMATION)
            cipher.init(Cipher.DECRYPT_MODE, secretKey, GCMParameterSpec(128, iv))
            String(cipher.doFinal(ct), Charsets.UTF_8)
        }.getOrNull()
    }

    fun isEncrypted(stored: String?): Boolean =
        !stored.isNullOrEmpty() && stored.startsWith(PREFIX)
}
