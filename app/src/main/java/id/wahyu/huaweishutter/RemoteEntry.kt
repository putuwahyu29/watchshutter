package id.wahyu.huaweishutter

import android.app.Activity
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.widget.Toast
import com.awd.watchshutter.R

/**
 * Pintu event eksternal yang DITUTUP demi keamanan: activity ini
 * exported=false dan dispatch fail-closed wajib token acak
 * terenkripsi, jadi aplikasi lain di HP tidak bisa memicu kamera
 * atau jepret tanpa izin. Jalur utama aplikasi adalah koneksi
 * langsung ke jam (paket watch/), bukan pintu ini.
 */
class RemoteActivity : Activity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        dispatch(this, intent)
        finish()
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        dispatch(this, intent)
        finish()
    }

    companion object {
        const val EXTRA_EVENT = "event"
        const val EXTRA_TOKEN = "token"

        fun dispatch(context: Context, intent: Intent?) {
            val raw = intent?.getStringExtra(EXTRA_EVENT) ?: return
            val event = runCatching { RemoteEvent.valueOf(raw) }.getOrNull() ?: return
            val prefs = Prefs(context)
            // Fail-closed: token tersimpan wajib ada dan cocok persis
            // (perbandingan constant-time). Token kosong/tidak cocok
            // = tolak total. Komponennya juga exported=false.
            val expected = prefs.token
            val provided = intent.getStringExtra(EXTRA_TOKEN) ?: ""
            val ok = expected.isNotEmpty() && java.security.MessageDigest.isEqual(
                expected.toByteArray(Charsets.UTF_8),
                provided.toByteArray(Charsets.UTF_8)
            )
            if (!ok) {
                EventLog.add("Event eksternal $event ditolak: token tidak valid")
                return
            }
            val service = ShutterAccessibilityService.instance
            if (service != null) {
                service.handleEvent(event)
            } else {
                // Layanan aksesibilitas belum aktif: minimal buka kameranya,
                // dan beri tahu pengguna apa yang kurang.
                EventLog.add("Event $event diterima, tetapi layanan aksesibilitas belum aktif")
                if (event == RemoteEvent.OPEN_CAMERA) {
                    if (prefs.captureKind == CaptureKind.VIDEO) StockCamera.openVideo(context, prefs)
                    else StockCamera.open(context, prefs)
                }
                val localized = LocaleHelper.wrap(context)
                Toast.makeText(
                    localized,
                    localized.getString(R.string.toast_enable_accessibility),
                    Toast.LENGTH_LONG
                ).show()
            }
        }
    }
}

/**
 * Receiver broadcast internal saja (exported=false): aplikasi lain
 * tidak bisa mengirim event kamera ke sini.
 */
class RemoteReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        RemoteActivity.dispatch(context, intent)
    }
}
