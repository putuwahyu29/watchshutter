package id.wahyu.huaweishutter.watch

/**
 * Gerbang perbaikan koneksi v1.0.6, pola yang sama dengan HuaFace
 * Studio v1.0.6 dan ditulis ulang sesuai struktur WatchShutter.
 *
 * Hanya model yang terbukti bermasalah yang masuk jalur baru:
 * Watch GT 6/GT 6 Pro, Watch GT 7/GT 7 Pro, Band 11, dan
 * Band 11 Pro. Model lain — termasuk Watch GT 5 dan Band 10 yang
 * sudah terbukti jalan (connect + foto dari jam), serta model tak
 * dikenal — tetap memakai jalur koneksi v1.0.5 persis seperti
 * sebelumnya, termasuk reconnect selama sesi yang dimulai pengguna.
 */
object GatedConnectionPolicy {

    enum class GatedModel { GT_6, GT_7, BAND_11, BAND_11_PRO }

    // "GT 6", "GT6", "GT 6 Pro", "WATCH GT 6-A2D"; bukan "GT 60"/"GT 6X".
    private val gt6Pattern = Regex("""\bGT\s?6(?:\s+PRO)?(?=$|[\s\-/()])""")
    private val gt7Pattern = Regex("""\bGT\s?7(?:\s+PRO)?(?=$|[\s\-/()])""")
    // "Band 11", "Band 11 Pro-512"; bukan "Band 110"/"Band 11X".
    private val band11ProPattern = Regex("""\bBAND\s?11\s+PRO(?=$|[\s\-/()])""")
    private val band11Pattern = Regex("""\bBAND\s?11(?=$|[\s\-/()])""")

    fun classify(deviceName: String?): GatedModel? {
        val name = deviceName?.uppercase()?.trim().orEmpty()
        if (name.isEmpty()) return null
        return when {
            band11ProPattern.containsMatchIn(name) -> GatedModel.BAND_11_PRO
            band11Pattern.containsMatchIn(name) -> GatedModel.BAND_11
            gt6Pattern.containsMatchIn(name) -> GatedModel.GT_6
            gt7Pattern.containsMatchIn(name) -> GatedModel.GT_7
            else -> null
        }
    }

    fun isGated(deviceName: String?): Boolean = classify(deviceName) != null

    /**
     * BLE untuk model gerbang hanya reconnect kunci tersimpan (HiChain
     * op=2) dan hanya bila iklan perangkat benar-benar terlihat hasil
     * scan. Pairing pertama (op=1) selalu lewat RFCOMM: balasan op=1
     * ±835 byte tiba sebagai notifikasi 514+321 byte dan Android 14+
     * membuang notifikasi di atas 512 byte, sehingga kepala frame
     * tidak pernah sampai ke aplikasi.
     */
    fun bleReconnectAllowed(hasSavedKey: Boolean, advertisementSeen: Boolean): Boolean =
        hasSavedKey && advertisementSeen

    /**
     * Urutan transport percobaan model gerbang. RFCOMM adalah jalur
     * utama; BLE hanya dicoba bila [bleReconnectAllowed] dan, bila
     * transport terakhir yang berhasil terautentikasi adalah BLE,
     * BLE dicoba dulu lalu RFCOMM sebagai fallback (juga saat auth
     * gagal, bukan hanya transport gagal dibuka).
     */
    fun transportOrder(
        remembered: WatchTransport?,
        hasSavedKey: Boolean,
        advertisementSeen: Boolean
    ): List<WatchTransport> {
        val bleAllowed = bleReconnectAllowed(hasSavedKey, advertisementSeen)
        return when {
            bleAllowed && remembered == WatchTransport.BLE ->
                listOf(WatchTransport.BLE, WatchTransport.CLASSIC)
            bleAllowed -> listOf(WatchTransport.CLASSIC, WatchTransport.BLE)
            else -> listOf(WatchTransport.CLASSIC)
        }
    }

    /** Batas payload satu write BLE untuk jalur gerbang. */
    fun blePayloadLimit(mtuLinkParams: Int?, mtuGatt: Int): Int {
        val linkLimit = mtuLinkParams?.takeIf { it > 0 } ?: 512
        return minOf(linkLimit, (mtuGatt - 3).coerceAtLeast(20), 512).coerceAtLeast(20)
    }

    /**
     * Ekor balasan HiChain op=1 yang kepala frame-nya dibuang stack
     * Android: chunk tidak diawali magic 0x5A dan berisi potongan JSON
     * groupName health_group_name.
     */
    fun isHealthGroupTail(chunk: ByteArray): Boolean {
        if (chunk.isEmpty()) return false
        if ((chunk[0].toInt() and 0xFF) == HuaweiPackets.MAGIC) return false
        val text = String(chunk, Charsets.US_ASCII)
        return text.contains("groupName") && text.contains("health_group")
    }

    /**
     * Nama dasar iklan tanpa sufiks unit "-XXX": "HUAWEI Band 11
     * Pro-512" dan "HUAWEI Band 11 Pro" adalah perangkat yang sama,
     * sedangkan "HUAWEI Band 11" berbeda dari "HUAWEI Band 11 Pro".
     */
    fun advertisementBaseName(name: String?): String {
        val normalized = name?.trim()?.uppercase().orEmpty()
        return normalized.replace(Regex("""-[A-Z0-9]{3,}$"""), "").trim()
    }

    fun advertisementMatches(candidateName: String?, targetName: String): Boolean {
        val candidate = advertisementBaseName(candidateName)
        val target = advertisementBaseName(targetName)
        return candidate.isNotEmpty() && target.isNotEmpty() && candidate == target
    }

    /** Instruksi unpair Huawei Health khusus model gerbang (ID). */
    const val UNPAIR_INSTRUCTION_ID: String =
        "Jam/band ini hanya bisa terikat ke satu aplikasi. Langkah berikutnya: " +
            "lepas pasangan (unpair/unbind) jam ini di Huawei Health, lalu ketuk " +
            "Hubungkan Jam lagi di WatchShutter dan konfirmasi pairing di layar " +
            "jam bila diminta. Jangan setujui peringatan hapus data di jam — " +
            "batalkan bila peringatan itu muncul. Sesudah selesai memakai " +
            "WatchShutter, jam bisa dipasangkan lagi ke Huawei Health. Paksa " +
            "Berhenti Huawei Health saja tidak cukup untuk model ini. Tidak " +
            "perlu Reset Kunci Pairing."

    /** Instruksi unpair Huawei Health khusus model gerbang (EN). */
    const val UNPAIR_INSTRUCTION_EN: String =
        "This watch/band can only be bound to one app. Next step: unpair/unbind " +
            "this watch in Huawei Health, then tap Connect Watch again in " +
            "WatchShutter and confirm pairing on the watch screen if prompted. " +
            "Do not accept any data-erasure warning on the watch — cancel if " +
            "that warning appears. After using WatchShutter, the watch can be " +
            "paired back to Huawei Health. Force Stopping Huawei Health alone " +
            "is not enough for this model. No need to Reset Pairing Key."
}

/**
 * Pembatas siklus reconnect untuk kegagalan auth model gerbang yang
 * sama berulang. WatchShutter memang reconnect selama sesi yang
 * dimulai pengguna (fitur tombol kamera), tetapi kegagalan auth
 * model gerbang tidak boleh diulang selamanya dengan cara yang sama
 * (mis. BLE-op=1 yang pasti gagal di Android 14+). Sesudah batas
 * tercapai sesi dihentikan dan pengguna diminta unpair lalu ketuk
 * Hubungkan lagi. Hanya dipakai sesi gerbang; perilaku reconnect
 * GT 5/Band 10 tidak berubah.
 */
class GatedAuthCycleLimiter(private val maxConsecutiveAuthFailures: Int = 3) {
    var consecutiveAuthFailures: Int = 0
        private set

    /** Catat satu kegagalan auth; true bila batas tercapai (berhenti). */
    fun recordAuthFailure(): Boolean {
        consecutiveAuthFailures++
        return consecutiveAuthFailures >= maxConsecutiveAuthFailures
    }

    fun recordSuccess() {
        consecutiveAuthFailures = 0
    }

    fun reset() {
        consecutiveAuthFailures = 0
    }
}
