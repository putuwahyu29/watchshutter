package id.wahyu.huaweishutter.watch

import android.content.Context
import kotlin.random.Random

enum class WatchTransport { AUTO, CLASSIC, BLE }

/**
 * Identitas persisten untuk koneksi langsung ke jam Huawei.
 * Disimpan terpisah dari prefs kamera agar reset pairing tidak
 * mengganggu kalibrasi shutter.
 */
class WatchPrefs(context: Context) {
    private val sp = context.getSharedPreferences("watch_direct", Context.MODE_PRIVATE)

    /**
     * Account ID Huawei 17 digit (dari cookie userId cloud.huawei.com).
     * Disimpan terenkripsi AES-256-GCM (kunci Android Keystore).
     * Nilai plaintext lama dimigrasi otomatis saat pertama dibaca.
     */
    var accountId: String
        get() = readSecure("account_id")
        set(v) {
            writeSecure("account_id", v.trim())
        }

    /** Simpan Account ID secara fail-closed; kembalikan false bila enkripsi gagal. */
    fun trySetAccountId(value: String): Boolean = writeSecure("account_id", value.trim())

    /**
     * Baca nilai sensitif: bentuk terenkripsi "<key>_enc" didahulukan.
     * Plaintext lama "<key>" dimigrasi ke terenkripsi lalu DIHAPUS
     * dalam semua keadaan (fail-closed: tidak ada sisa plaintext,
     * walau enkripsi gagal nilai hanya dikembalikan sekali ini).
     */
    private fun readSecure(key: String): String {
        SecureStore.decrypt(sp.getString(key + "_enc", null))?.let { plain ->
            if (sp.contains(key)) sp.edit().remove(key).apply()
            return plain
        }
        val plain = sp.getString(key, "") ?: ""
        if (plain.isNotEmpty()) {
            val enc = SecureStore.encrypt(plain)
            val editor = sp.edit().remove(key)
            if (enc != null) editor.putString(key + "_enc", enc)
            editor.apply()
        }
        return plain
    }

    /**
     * Tulis nilai sensitif HANYA terenkripsi. Bila enkripsi gagal,
     * nilai tidak disimpan sama sekali (fail-closed), tidak pernah
     * jatuh ke plaintext. Nama/nilai rahasia tidak pernah di-log.
     */
    private fun writeSecure(key: String, value: String): Boolean {
        if (value.isEmpty()) {
            sp.edit().remove(key).remove(key + "_enc").apply()
            return true
        }
        val enc = SecureStore.encrypt(value)
        return if (enc != null) {
            sp.edit().putString(key + "_enc", enc).remove(key).apply()
            true
        } else {
            android.util.Log.w("WatchShutter", "Enkripsi gagal, nilai sensitif tidak disimpan")
            sp.edit().remove(key).remove(key + "_enc").apply()
            false
        }
    }

    private fun removeSecure(key: String) {
        sp.edit().remove(key).remove(key + "_enc").apply()
    }

    var lastAddress: String
        get() = sp.getString("last_address", "") ?: ""
        set(v) = sp.edit().putString("last_address", v).apply()

    var lastName: String
        get() = sp.getString("last_name", "") ?: ""
        set(v) = sp.edit().putString("last_name", v).apply()

    var transport: WatchTransport
        get() = runCatching {
            WatchTransport.valueOf(sp.getString("transport", WatchTransport.AUTO.name)!!)
        }.getOrDefault(WatchTransport.AUTO)
        set(v) = sp.edit().putString("transport", v.name).apply()

    /**
     * Transport terakhir yang berhasil terautentikasi per alamat,
     * hanya untuk model gerbang v1.0.6 (GT 6/GT 7/Band 11/11 Pro).
     * Bukan rahasia; model lain tidak membaca/menulis ini.
     */
    fun gatedTransport(address: String): WatchTransport? =
        runCatching {
            sp.getString("gated_transport_$address", null)
                ?.let { WatchTransport.valueOf(it) }
        }.getOrNull()?.takeIf { it != WatchTransport.AUTO }

    fun setGatedTransport(address: String, transport: WatchTransport) {
        if (transport == WatchTransport.AUTO) return
        sp.edit().putString("gated_transport_$address", transport.name).apply()
    }

    /** ID acak 16 byte (hex uppercase 32 char), dibuat sekali, terenkripsi. */
    val androidId: String
        get() {
            var id = readSecure("android_id")
            if (id.isEmpty()) {
                id = randomBytes(16).toHex()
                writeSecure("android_id", id)
            }
            return id
        }

    /** MAC palsu FF:FF:FF:xx:xx:xx, dibuat sekali, terenkripsi. */
    val fakeMac: String
        get() {
            var mac = readSecure("fake_mac")
            if (mac.isEmpty()) {
                val sb = StringBuilder("FF:FF:FF")
                repeat(3) { sb.append(String.format(":%02X", Random.nextInt(255))) }
                mac = sb.toString()
                writeSecure("fake_mac", mac)
            }
            return mac
        }

    /** Serial = 6 char hex terakhir MAC palsu (tanpa titik dua). */
    val serial: String get() = fakeMac.replace(":", "").substring(6, 12)

    /**
     * Secret key / auth token persisten per alamat jam (hex).
     * Untuk HiChain ini authToken hasil pairing pertama; untuk mode
     * normal/HiChainLite ini secretKey acak yang dibonding ke jam.
     */
    fun secretKey(address: String): ByteArray? =
        readSecure("secret_key_$address").takeIf { it.isNotEmpty() }?.hexToBytes()

    fun setSecretKey(address: String, key: ByteArray) {
        writeSecure("secret_key_$address", key.toHex())
    }

    fun hasSecretKey(address: String): Boolean = secretKey(address) != null

    /** Hapus hanya kunci pairing satu jam (identitas lokal tetap). */
    fun forgetSecretKey(address: String) {
        removeSecure("secret_key_$address")
    }

    /**
     * Hapus kunci pairing untuk satu jam terpilih (account ID dan identitas
     * lokal tetap disimpan agar tidak mengganggu jam lain yang tersimpan).
     */
    fun resetPairing(address: String, resetIdentity: Boolean = false) {
        removeSecure("secret_key_$address")
        if (resetIdentity) {
            removeSecure("android_id")
            removeSecure("fake_mac")
        }
    }
}
