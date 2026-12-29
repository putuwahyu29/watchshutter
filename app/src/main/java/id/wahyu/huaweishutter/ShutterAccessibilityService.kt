package id.wahyu.huaweishutter

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.GestureDescription
import android.graphics.Path
import android.graphics.Rect
import android.os.Handler
import android.os.Looper
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import android.widget.Toast

/**
 * Inti penyelesaian masalahnya.
 *
 * Gadgetbridge menerima perintah shutter dari jam Huawei, tetapi perintah itu
 * hanya diteruskan ke CameraActivity internal Gadgetbridge (kamera sederhana
 * tanpa pemrosesan foto khas pabrikan, sehingga hasil foto jelek).
 *
 * Layanan ini menerima event yang sama (lewat Gadgetbridge yang di-patch,
 * atau ditebak dari munculnya CameraActivity Gadgetbridge pada mode tanpa
 * patch), lalu:
 *   OPEN_CAMERA  -> membuka aplikasi kamera BAWAAN HP
 *   TAKE_PICTURE -> menekan tombol shutter kamera bawaan itu
 * Dengan begitu pemrosesan foto (HDR, night mode, AI scene, dll) tetap
 * dikerjakan aplikasi kamera bawaan, sama seperti memencet shutter sendiri.
 */
class ShutterAccessibilityService : AccessibilityService() {

    companion object {
        @Volatile
        var instance: ShutterAccessibilityService? = null
            private set

        /** Jeda antarjepretan burst. */
        const val BURST_INTERVAL_MS = 800L

        const val GADGETBRIDGE_PACKAGE = "nodomain.freeyourgadget.gadgetbridge"
        const val GADGETBRIDGE_CAMERA_ACTIVITY =
            "nodomain.freeyourgadget.gadgetbridge.activities.CameraActivity"
    }

    private val handler = Handler(Looper.getMainLooper())
    private lateinit var prefs: Prefs

    // Keadaan untuk mode tanpa patch
    private var sessionOpen = false
    private var sessionOpenedAt = 0L
    private var lastTakeAt = 0L

    override fun onServiceConnected() {
        super.onServiceConnected()
        instance = this
        prefs = Prefs(this)
        EventLog.add("Layanan aksesibilitas aktif")
    }

    override fun onDestroy() {
        handler.removeCallbacksAndMessages(null)
        if (instance == this) instance = null
        super.onDestroy()
    }

    override fun onInterrupt() = Unit

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        if (event == null || !::prefs.isInitialized) return
        if (!prefs.noPatchMode) return
        if (event.eventType != AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED) return
        if (event.packageName?.toString() != GADGETBRIDGE_PACKAGE) return
        if (event.className?.toString() != GADGETBRIDGE_CAMERA_ACTIVITY) return

        val now = System.currentTimeMillis()
        // Sesi lama dianggap selesai bila tidak ada aktivitas 90 detik,
        // karena event CLOSE_CAMERA tidak terlihat dari luar Gadgetbridge.
        if (sessionOpen && now - maxOf(sessionOpenedAt, lastTakeAt) > 90_000) {
            sessionOpen = false
        }

        if (!sessionOpen) {
            sessionOpen = true
            sessionOpenedAt = now
            EventLog.add("Tanpa patch: CameraActivity Gadgetbridge muncul -> OPEN_CAMERA")
            handleEvent(RemoteEvent.OPEN_CAMERA)
        } else if (now - sessionOpenedAt > 2_500 && now - lastTakeAt > 2_500) {
            lastTakeAt = now
            EventLog.add("Tanpa patch: CameraActivity Gadgetbridge muncul lagi -> TAKE_PICTURE")
            handleEvent(RemoteEvent.TAKE_PICTURE)
        }
    }

    fun handleEvent(event: RemoteEvent) {
        if (!::prefs.isInitialized) prefs = Prefs(this)
        EventLog.add("Event diterima: $event")
        when (event) {
            RemoteEvent.OPEN_CAMERA -> openStockCamera()
            RemoteEvent.TAKE_PICTURE -> takeWithStockCamera()
            RemoteEvent.CLOSE_CAMERA -> {
                sessionOpen = false
                // Batalkan timer/burst yang masih menunggu.
                handler.removeCallbacksAndMessages(null)
                EventLog.add("Sesi remote shutter ditutup jam")
            }
        }
    }

    private fun openStockCamera() {
        val video = prefs.captureKind == CaptureKind.VIDEO
        val ok = if (video) StockCamera.openVideo(this, prefs)
        else StockCamera.open(this, prefs)
        if (ok) {
            EventLog.add(
                if (video) "Kamera bawaan dibuka (mode video)"
                else "Kamera bawaan dibuka"
            )
        } else {
            toast("Gagal membuka kamera bawaan. Periksa paket kamera di pengaturan.")
        }
    }

    /**
     * Event TAKE dari jam. Mode foto: tunggu timer (0/3/5/10 detik)
     * lalu jepret burst (1/3/5 kali, jeda 800 ms). Mode video: TAKE
     * menekan tombol rekam yang sama untuk mulai/berhenti merekam
     * (timer tetap berlaku, burst diabaikan). Bawaan timer 0 +
     * burst 1 + foto = perilaku lama persis.
     */
    private fun takeWithStockCamera() {
        val timerMs = prefs.timerSeconds * 1000L
        if (timerMs > 0) {
            EventLog.add("Timer ${prefs.timerSeconds} detik sebelum jepret")
            handler.postDelayed({ takeNow() }, timerMs)
        } else {
            takeNow()
        }
    }

    private fun takeNow() {
        val target = prefs.targetPackage.ifBlank { StockCamera.detectPackage(this) ?: "" }
        val foreground = rootInActiveWindow?.packageName?.toString()
        val burst = if (prefs.captureKind == CaptureKind.VIDEO) 1 else prefs.burstCount
        fun tapBurst(index: Int) {
            tapShutter()
            if (index + 1 < burst) {
                handler.postDelayed({ tapBurst(index + 1) }, BURST_INTERVAL_MS)
            }
        }
        if (target.isNotBlank() && foreground != target) {
            // Kamera bawaan belum di depan (mis. baru dibuka jam).
            openStockCamera()
            handler.postDelayed({ tapBurst(0) }, prefs.tapDelayMs)
        } else {
            tapBurst(0)
        }
    }

    private fun tapShutter() {
        val root = rootInActiveWindow
        val node = root?.let { findShutterNode(it) }
        if (node != null) {
            val rect = Rect()
            node.getBoundsInScreen(rect)
            EventLog.add("Tombol shutter ditemukan (${rect.centerX()}, ${rect.centerY()}), menekannya")
            if (!node.performAction(AccessibilityNodeInfo.ACTION_CLICK)) {
                dispatchTap(rect.centerX().toFloat(), rect.centerY().toFloat())
            }
            return
        }
        // Cadangan: ketuk koordinat hasil kalibrasi pengguna untuk
        // aplikasi kamera ini (preset merek bila belum dikalibrasi).
        val pkg = root?.packageName?.toString()
            ?: prefs.targetPackage.ifBlank { StockCamera.detectPackage(this) ?: "" }
        val metrics = resources.displayMetrics
        val x = metrics.widthPixels * prefs.shutterXFor(pkg) / 100f
        val y = metrics.heightPixels * prefs.shutterYFor(pkg) / 100f
        EventLog.add("Shutter tidak ditemukan di struktur tampilan, mengetuk koordinat kalibrasi (${x.toInt()}, ${y.toInt()})")
        dispatchTap(x, y)
    }

    /**
     * Cari tombol shutter dari struktur tampilan kamera bawaan:
     * contentDescription / resource-id mengandung kata shutter/capture/dll,
     * bisa diklik, dan berada di paruh bawah layar. Di antara kandidat,
     * pilih yang paling besar (tombol shutter biasanya paling besar).
     */
    private fun findShutterNode(root: AccessibilityNodeInfo): AccessibilityNodeInfo? {
        val pkg = root.packageName?.toString() ?: ""
        val profile = CameraProfiles.forPackage(pkg)
        val keywords = listOf(
            "shutter", "capture", "take photo", "take picture", "jepret",
            "ambil foto", "photo button", "camera button", "record",
            "start recording", "rekam"
        )
        val metrics = resources.displayMetrics
        val presetX = metrics.widthPixels * prefs.shutterXFor(pkg) / 100f
        val presetY = metrics.heightPixels * prefs.shutterYFor(pkg) / 100f
        var best: AccessibilityNodeInfo? = null
        var bestScore = Int.MIN_VALUE

        fun visit(node: AccessibilityNodeInfo) {
            val desc = node.contentDescription?.toString()?.lowercase() ?: ""
            val viewId = node.viewIdResourceName?.lowercase() ?: ""
            val text = node.text?.toString()?.lowercase() ?: ""
            val exactId = profile.shutterViewIds.any { viewId.endsWith(":id/$it") || viewId == it }
            val keyword = keywords.any { desc.contains(it) || viewId.contains(it) || text == it }
            if ((exactId || keyword) && (node.isClickable || node.parent?.isClickable == true)) {
                val rect = Rect()
                node.getBoundsInScreen(rect)
                if (rect.centerY() > metrics.heightPixels / 2 && rect.width() > 0) {
                    // Skor: id persis paling kuat, lalu kata kunci, ukuran
                    // tombol, dan kedekatan dengan posisi preset merek.
                    var score = 0
                    if (exactId) score += 1000
                    if (keyword) score += 300
                    score += (rect.width() * rect.height() / 1000).coerceAtMost(200)
                    val dx = (rect.centerX() - presetX) / metrics.widthPixels
                    val dy = (rect.centerY() - presetY) / metrics.heightPixels
                    score -= ((dx * dx + dy * dy) * 1000).toInt()
                    if (score > bestScore) {
                        best = if (node.isClickable) node else node.parent
                        bestScore = score
                    }
                }
            }
            for (i in 0 until node.childCount) {
                node.getChild(i)?.let { visit(it) }
            }
        }
        visit(root)
        if (best != null) {
            EventLog.add("Profil ${profile.brand}: shutter ditemukan (skor $bestScore)")
        }
        return best
    }

    private fun dispatchTap(x: Float, y: Float) {
        val path = Path().apply { moveTo(x, y) }
        val gesture = GestureDescription.Builder()
            .addStroke(GestureDescription.StrokeDescription(path, 0, 60))
            .build()
        dispatchGesture(gesture, object : GestureResultCallback() {
            override fun onCompleted(gestureDescription: GestureDescription?) {
                EventLog.add("Ketukan shutter terkirim")
            }
            override fun onCancelled(gestureDescription: GestureDescription?) {
                EventLog.add("Ketukan shutter dibatalkan sistem")
            }
        }, null)
    }

    private fun toast(message: String) {
        handler.post { Toast.makeText(LocaleHelper.wrap(this), message, Toast.LENGTH_LONG).show() }
        EventLog.add(message)
    }
}
