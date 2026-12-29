package id.wahyu.huaweishutter

import android.content.Context
import android.content.res.Configuration
import android.content.Intent
import android.provider.MediaStore
import kotlinx.coroutines.flow.MutableStateFlow
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/** Event yang dikirim jam Huawei. */
enum class RemoteEvent { OPEN_CAMERA, TAKE_PICTURE, CLOSE_CAMERA }

/** Jenis tangkapan kamera bawaan: foto atau video. */
enum class CaptureKind { PHOTO, VIDEO }


/** Pilihan tema aplikasi: mengikuti sistem, terang, atau gelap. */
enum class ThemeMode { SYSTEM, LIGHT, DARK }

/** Pilihan bahasa aplikasi: mengikuti sistem, Indonesia, atau English. */
enum class LanguageMode { SYSTEM, INDONESIAN, ENGLISH }

/**
 * Menerapkan bahasa pilihan pengguna ke sebuah Context. Dipakai
 * attachBaseContext activity/service dan toast receiver agar teks
 * mengikuti bahasa terpilih, bukan hanya bahasa sistem.
 */
object LocaleHelper {
    fun wrap(base: Context): Context {
        val mode = runCatching {
            LanguageMode.valueOf(
                base.getSharedPreferences("shutter", Context.MODE_PRIVATE)
                    .getString("language_mode", LanguageMode.SYSTEM.name)!!
            )
        }.getOrDefault(LanguageMode.SYSTEM)
        val tag = when (mode) {
            LanguageMode.SYSTEM -> return base
            LanguageMode.INDONESIAN -> "id"
            LanguageMode.ENGLISH -> "en"
        }
        val locale = Locale.forLanguageTag(tag)
        Locale.setDefault(locale)
        val config = Configuration(base.resources.configuration)
        config.setLocale(locale)
        config.setLocales(android.os.LocaleList(locale))
        return base.createConfigurationContext(config)
    }
}

object EventLog {
    val lines = MutableStateFlow<List<String>>(emptyList())
    fun add(message: String) {
        val time = SimpleDateFormat("HH:mm:ss", Locale.getDefault()).format(Date())
        lines.value = (listOf("$time  $message") + lines.value).take(30)
    }
}

class Prefs(context: Context) {
    private val sp = context.getSharedPreferences("shutter", Context.MODE_PRIVATE)

    var themeMode: ThemeMode
        get() = runCatching { ThemeMode.valueOf(sp.getString("theme_mode", ThemeMode.SYSTEM.name)!!) }
            .getOrDefault(ThemeMode.SYSTEM)
        set(v) = sp.edit().putString("theme_mode", v.name).apply()

    var languageMode: LanguageMode
        get() = runCatching { LanguageMode.valueOf(sp.getString("language_mode", LanguageMode.SYSTEM.name)!!) }
            .getOrDefault(LanguageMode.SYSTEM)
        set(v) = sp.edit().putString("language_mode", v.name).apply()

    /** Paket aplikasi kamera bawaan, mis. com.sec.android.app.camera (Samsung),
     *  com.android.camera (Xiaomi), com.google.android.GoogleCamera (Pixel). */
    var targetPackage: String
        get() = sp.getString("target_package", "") ?: ""
        set(v) = sp.edit().putString("target_package", v.trim()).apply()

    /** Posisi cadangan tombol shutter dalam persen layar, dipakai bila
     *  tombol shutter tidak ditemukan lewat struktur tampilan. */
    var shutterXPercent: Float
        get() = sp.getFloat("shutter_x", 50f)
        set(v) = sp.edit().putFloat("shutter_x", v).apply()

    var shutterYPercent: Float
        get() = sp.getFloat("shutter_y", 88f)
        set(v) = sp.edit().putFloat("shutter_y", v).apply()

    /** Jeda setelah kamera bawaan dibuka sebelum shutter ditekan (ms). */
    var tapDelayMs: Long
        get() = sp.getLong("tap_delay", 1200L)
        set(v) = sp.edit().putLong("tap_delay", v).apply()

    /** Alternatif lama lewat Gadgetbridge resmi (tanpa patch): layanan
     *  aksesibilitas menebak event dari munculnya CameraActivity milik
     *  Gadgetbridge. Bawaan mati karena jalur utama sekarang koneksi
     *  langsung ke jam (paket watch/). */
    var noPatchMode: Boolean
        get() = sp.getBoolean("no_patch", false)
        set(v) = sp.edit().putBoolean("no_patch", v).apply()

    /**
     * Token pintu event eksternal: acak 32 byte, dibuat aplikasi,
     * disimpan terenkripsi (SecureStore/Keystore). Fail-closed:
     * bila enkripsi gagal token kosong dan dispatch menolak semua
     * event eksternal. Token plaintext lama dibuang, bukan dipakai.
     */
    val token: String
        get() {
            id.wahyu.huaweishutter.watch.SecureStore
                .decrypt(sp.getString("token_enc", null))?.let { return it }
            if (sp.contains("token")) sp.edit().remove("token").apply()
            val fresh = ByteArray(32).also { java.security.SecureRandom().nextBytes(it) }
                .joinToString("") { "%02x".format(it) }
            val enc = id.wahyu.huaweishutter.watch.SecureStore.encrypt(fresh)
                ?: return ""
            sp.edit().putString("token_enc", enc).apply()
            return fresh
        }

    /** Mode tangkapan: foto (bawaan) atau video. */
    var captureKind: CaptureKind
        get() = runCatching {
            CaptureKind.valueOf(sp.getString("capture_kind", CaptureKind.PHOTO.name)!!)
        }.getOrDefault(CaptureKind.PHOTO)
        set(v) = sp.edit().putString("capture_kind", v.name).apply()

    /** Timer jeda jepret dalam detik: 0 (bawaan), 3, 5, atau 10. */
    var timerSeconds: Int
        get() = sp.getInt("timer_seconds", 0).takeIf { it in listOf(0, 3, 5, 10) } ?: 0
        set(v) = sp.edit().putInt("timer_seconds", v).apply()

    /** Burst: jumlah jepretan foto 1 (bawaan), 3, atau 5. */
    var burstCount: Int
        get() = sp.getInt("burst_count", 1).takeIf { it in listOf(1, 3, 5) } ?: 1
        set(v) = sp.edit().putInt("burst_count", v).apply()

    /** Kalibrasi shutter tersimpan per aplikasi kamera, jadi berpindah HP /
     *  aplikasi kamera tidak mengacaukan kalibrasi merek lain. */
    fun shutterXFor(pkg: String): Float =
        sp.getFloat("shutter_x_$pkg", CameraProfiles.forPackage(pkg).shutterXPercent)

    fun shutterYFor(pkg: String): Float =
        sp.getFloat("shutter_y_$pkg", CameraProfiles.forPackage(pkg).shutterYPercent)

    fun setShutterFor(pkg: String, x: Float, y: Float) {
        sp.edit().putFloat("shutter_x_$pkg", x).putFloat("shutter_y_$pkg", y).apply()
    }

    fun resetShutterFor(pkg: String) {
        sp.edit().remove("shutter_x_$pkg").remove("shutter_y_$pkg").apply()
    }
}

/**
 * Profil universal kamera bawaan per merek HP.
 * shutterX/Y adalah perkiraan posisi tombol shutter (persen layar, potret)
 * untuk ketukan cadangan; pencarian tombol lewat struktur tampilan tetap
 * diutamakan. Nilai awal ini boleh dikalibrasi pengguna per aplikasi.
 */
data class CameraProfile(
    val brand: String,
    val packages: List<String>,
    val shutterXPercent: Float = 50f,
    val shutterYPercent: Float = 88f,
    val shutterViewIds: List<String> = listOf("shutter_button", "capture_button", "btn_capture")
)

object CameraProfiles {
    val all = listOf(
        CameraProfile(
            "Samsung", listOf("com.sec.android.app.camera"),
            shutterYPercent = 89f,
            shutterViewIds = listOf(
                "shutter_button", "capture_button", "camera_shutter_button",
                "btn_capture", "shutter"
            )
        ),
        CameraProfile("Xiaomi / Redmi / POCO", listOf("com.android.camera"), shutterYPercent = 88f),
        CameraProfile(
            "Google Pixel", listOf("com.google.android.GoogleCamera"),
            shutterYPercent = 90f, shutterViewIds = listOf("shutter_button")
        ),
        CameraProfile(
            "OPPO / OnePlus / realme",
            listOf("com.oplus.camera", "com.oneplus.camera", "com.coloros.camera", "com.oppo.camera"),
            shutterYPercent = 89f
        ),
        CameraProfile("vivo / iQOO", listOf("com.vivo.camera"), shutterYPercent = 88f),
        CameraProfile(
            "Huawei / Honor", listOf("com.huawei.camera", "com.hihonor.camera"),
            shutterYPercent = 88f
        ),
        CameraProfile(
            "Motorola", listOf("com.motorola.camera3", "com.motorola.camera2", "com.motorola.camera"),
            shutterYPercent = 88f
        ),
        CameraProfile(
            "Sony", listOf("com.sonymobile.camera", "com.sonyericsson.android.camera"),
            shutterYPercent = 88f
        ),
        CameraProfile("ASUS", listOf("com.asus.camera"), shutterYPercent = 88f),
        CameraProfile("Nothing", listOf("com.nothing.camera"), shutterYPercent = 89f),
        CameraProfile(
            "Infinix / Tecno / itel",
            listOf("com.transsion.camera", "com.infinix.camera", "com.tecno.camera"),
            shutterYPercent = 88f
        ),
        CameraProfile("LG", listOf("com.lge.camera"), shutterYPercent = 88f),
        CameraProfile(
            "AOSP / LineageOS", listOf("com.android.camera2", "org.lineageos.aperture"),
            shutterYPercent = 88f, shutterViewIds = listOf("shutter_button")
        )
    )

    private val generic = CameraProfile("Umum (universal)", emptyList())

    fun forPackage(pkg: String): CameraProfile =
        all.firstOrNull { pkg in it.packages } ?: generic
}

object StockCamera {
    /** Deteksi paket kamera bawaan dari intent kamera standar Android. */
    fun detectPackage(context: Context): String? {
        val pm = context.packageManager
        val candidates = listOf(
            Intent(MediaStore.INTENT_ACTION_STILL_IMAGE_CAMERA),
            Intent(MediaStore.ACTION_IMAGE_CAPTURE)
        )
        for (intent in candidates) {
            val resolved = pm.resolveActivity(intent, 0)
            val pkg = resolved?.activityInfo?.packageName
            if (!pkg.isNullOrBlank() && pkg != "android") return pkg
        }
        return null
    }

    fun launchIntent(context: Context, prefs: Prefs): Intent? {
        // Selalu kamera default/bawaan HP: deteksi ulang tiap kali membuka,
        // paket tersimpan hanya cadangan bila deteksi gagal.
        val pkg = detectPackage(context) ?: prefs.targetPackage
        if (pkg.isNotBlank()) {
            context.packageManager.getLaunchIntentForPackage(pkg)?.let {
                return it.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
        }
        return Intent(MediaStore.INTENT_ACTION_STILL_IMAGE_CAMERA)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
    }

    fun open(context: Context, prefs: Prefs): Boolean {
        val intent = launchIntent(context, prefs) ?: return false
        return runCatching { context.startActivity(intent) }.isSuccess
    }

    /**
     * Buka kamera bawaan dalam mode video. Urutan: intent VIDEO_CAMERA
     * ke paket kamera default, lalu VIDEO_CAMERA umum, terakhir kamera
     * bawaan biasa (pengguna pindah mode manual). False bila semua gagal.
     */
    fun openVideo(context: Context, prefs: Prefs): Boolean {
        val pkg = detectPackage(context) ?: prefs.targetPackage
        val attempts = mutableListOf<Intent>()
        if (pkg.isNotBlank()) {
            attempts += Intent(MediaStore.INTENT_ACTION_VIDEO_CAMERA)
                .setPackage(pkg).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        attempts += Intent(MediaStore.INTENT_ACTION_VIDEO_CAMERA)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        for (intent in attempts) {
            val resolved = runCatching {
                context.packageManager.resolveActivity(intent, 0)
            }.getOrNull()
            if (resolved != null &&
                runCatching { context.startActivity(intent) }.isSuccess
            ) return true
        }
        return open(context, prefs)
    }
}
