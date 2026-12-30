package id.wahyu.huaweishutter.watch

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import android.widget.Toast
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import id.wahyu.huaweishutter.EventLog
import com.awd.watchshutter.R
import id.wahyu.huaweishutter.LocaleHelper
import id.wahyu.huaweishutter.MainActivity
import id.wahyu.huaweishutter.Prefs
import id.wahyu.huaweishutter.RemoteEvent
import id.wahyu.huaweishutter.ShutterAccessibilityService
import id.wahyu.huaweishutter.StockCamera
import kotlinx.coroutines.flow.MutableStateFlow
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/** Keadaan koneksi jam yang dibaca UI (StateFlow). */
object WatchConnection {
    val state = MutableStateFlow(WatchConnState.DISCONNECTED)
    val statusText = MutableStateFlow("Belum terhubung")
    val deviceLabel = MutableStateFlow("")
    val linkParams = MutableStateFlow<LinkParamsInfo?>(null)
    val protocolLog = MutableStateFlow<List<String>>(emptyList())

    fun log(message: String) {
        val time = SimpleDateFormat("HH:mm:ss", Locale.getDefault()).format(Date())
        protocolLog.value = (listOf("$time  $message") + protocolLog.value).take(150)
    }

    fun clearLog() {
        protocolLog.value = emptyList()
    }
}

/**
 * Foreground service yang menjaga koneksi langsung ke jam Huawei tetap
 * hidup saat aplikasi di latar belakang. Reconnect otomatis hanya
 * selama sesi yang dimulai pengguna sendiri masih aktif (backoff di
 * HuaweiWatchClient); service tidak pernah menyambung sendiri.
 */
class WatchConnectionService : Service() {
    private var client: HuaweiWatchClient? = null
    private var wakeLock: android.os.PowerManager.WakeLock? = null

    override fun onBind(intent: Intent?): IBinder? = null

    override fun attachBaseContext(newBase: Context) {
        super.attachBaseContext(LocaleHelper.wrap(newBase))
    }

    override fun onCreate() {
        super.onCreate()
        createChannel()
        val pm = getSystemService(android.os.PowerManager::class.java)
        wakeLock = pm?.newWakeLock(
            android.os.PowerManager.PARTIAL_WAKE_LOCK, "ShutterHuawei:watch"
        )?.apply { setReferenceCounted(false) }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_CONNECT -> {
                val address = intent.getStringExtra(EXTRA_ADDRESS) ?: return START_NOT_STICKY
                val name = intent.getStringExtra(EXTRA_NAME) ?: ""
                val transport = runCatching {
                    WatchTransport.valueOf(intent.getStringExtra(EXTRA_TRANSPORT) ?: "AUTO")
                }.getOrDefault(WatchTransport.AUTO)
                if (!startForegroundCompat("Menghubungkan ke ${name.ifBlank { address }}…")) {
                    return START_NOT_STICKY
                }
                connect(address, name, transport)
            }
            ACTION_DISCONNECT -> {
                client?.disconnect()
                wakeLock?.release()
                stopForeground(STOP_FOREGROUND_REMOVE)
                stopSelf()
            }
            else -> {
                // Service dihidupkan ulang sistem tanpa perintah pengguna:
                // JANGAN menyambung sendiri ke jam terakhir. Jam hanya
                // terhubung saat pengguna mengetuk Hubungkan Jam.
                if (client == null) stopSelf()
            }
        }
        // NOT_STICKY: bila proses mati, sistem tidak menghidupkan ulang
        // service untuk menyambung sendiri. Reconnect di tengah sesi
        // aktif ditangani loop HuaweiWatchClient selama service hidup.
        return START_NOT_STICKY
    }

    override fun onDestroy() {
        client?.shutdown()
        client = null
        wakeLock?.release()
        super.onDestroy()
    }

    private fun connect(address: String, name: String, transport: WatchTransport) {
        val adapter = bluetoothAdapter(this)
        if (adapter == null || !adapter.isEnabled) {
            WatchConnection.state.value = WatchConnState.ERROR
            WatchConnection.statusText.value = "Bluetooth mati — nyalakan Bluetooth dulu"
            WatchConnection.log("Bluetooth tidak tersedia/mati")
            stopForeground(STOP_FOREGROUND_REMOVE)
            stopSelf()
            return
        }
        val device = runCatching { adapter.getRemoteDevice(address) }.getOrElse {
            WatchConnection.state.value = WatchConnState.ERROR
            WatchConnection.statusText.value = "Alamat jam tidak valid: $address"
            stopForeground(STOP_FOREGROUND_REMOVE)
            stopSelf()
            return
        }
        WatchConnection.deviceLabel.value = name.ifBlank { address }
        if (wakeLock?.isHeld != true) wakeLock?.acquire(4 * 60 * 60 * 1000L)
        client?.shutdown()
        val prefs = WatchPrefs(this)
        prefs.lastAddress = address
        prefs.lastName = name
        prefs.transport = transport
        client = HuaweiWatchClient(
            context = this,
            prefs = prefs,
            log = { WatchConnection.log(it) },
            onState = { state, text ->
                WatchConnection.state.value = state
                WatchConnection.statusText.value = text
                updateNotification(text)
            },
            onCameraEvent = { event -> dispatchCameraEvent(event) },
            onLinkParams = { WatchConnection.linkParams.value = it }
        ).also { it.connect(device, transport) }
    }

    /**
     * Teruskan event jam ke mekanisme kamera yang sudah ada:
     * layanan aksesibilitas (kamera bawaan / kamera internal), atau
     * cadangan membuka kamera bila aksesibilitas belum aktif.
     */
    private fun dispatchCameraEvent(event: RemoteEvent) {
        // Dipanggil dari thread Bluetooth: jangan sampai exception apa pun
        // (mis. Toast tanpa Looper) membunuh proses dan koneksi jam.
        runCatching { dispatchCameraEventInner(event) }
            .onFailure { WatchConnection.log("Event kamera gagal ditangani: ${it.message}") }
    }

    private fun dispatchCameraEventInner(event: RemoteEvent) {
        EventLog.add("Event jam (koneksi langsung): $event")
        val service = ShutterAccessibilityService.instance
        if (service != null) {
            service.handleEvent(event)
            return
        }
        val prefs = Prefs(this)
        if (event == RemoteEvent.OPEN_CAMERA) {
            if (prefs.captureKind == id.wahyu.huaweishutter.CaptureKind.VIDEO) {
                StockCamera.openVideo(this, prefs)
            } else {
                StockCamera.open(this, prefs)
            }
        }
        android.os.Handler(android.os.Looper.getMainLooper()).post {
            Toast.makeText(
                this,
                getString(R.string.toast_enable_accessibility),
                Toast.LENGTH_LONG
            ).show()
        }
    }

    private fun createChannel() {
        val manager = getSystemService(NotificationManager::class.java) ?: return
        manager.createNotificationChannel(
            NotificationChannel(
                CHANNEL_ID,
                getString(R.string.notification_channel_name),
                NotificationManager.IMPORTANCE_LOW
            ).apply { description = getString(R.string.notification_channel_desc) }
        )
    }

    private fun notification(text: String): Notification {
        val openIntent = PendingIntent.getActivity(
            this, 0,
            Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_stat_watchshutter)
            .setContentTitle(getString(R.string.app_name))
            .setContentText(text)
            .setContentIntent(openIntent)
            .setOngoing(true)
            .build()
    }

    private fun startForegroundCompat(text: String): Boolean {
        return try {
            if (Build.VERSION.SDK_INT >= 29) {
                startForeground(
                    NOTIFICATION_ID, notification(text),
                    ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE
                )
            } else {
                startForeground(NOTIFICATION_ID, notification(text))
            }
            true
        } catch (e: Exception) {
            WatchConnection.state.value = WatchConnState.ERROR
            WatchConnection.statusText.value = "Izin koneksi/notifikasi belum lengkap: ${e.message}"
            WatchConnection.log("startForeground gagal: ${e.message}")
            stopSelf()
            false
        }
    }

    private fun updateNotification(text: String) {
        val manager = getSystemService(NotificationManager::class.java) ?: return
        runCatching { manager.notify(NOTIFICATION_ID, notification(text)) }
    }

    companion object {
        private const val CHANNEL_ID = "watch_connection"
        private const val NOTIFICATION_ID = 1001
        const val ACTION_CONNECT = "id.wahyu.huaweishutter.watch.CONNECT"
        const val ACTION_DISCONNECT = "id.wahyu.huaweishutter.watch.DISCONNECT"
        const val EXTRA_ADDRESS = "address"
        const val EXTRA_NAME = "name"
        const val EXTRA_TRANSPORT = "transport"

        fun connect(context: Context, address: String, name: String, transport: WatchTransport) {
            val intent = Intent(context, WatchConnectionService::class.java).apply {
                action = ACTION_CONNECT
                putExtra(EXTRA_ADDRESS, address)
                putExtra(EXTRA_NAME, name)
                putExtra(EXTRA_TRANSPORT, transport.name)
            }
            ContextCompat.startForegroundService(context, intent)
        }

        fun disconnect(context: Context) {
            val intent = Intent(context, WatchConnectionService::class.java).apply {
                action = ACTION_DISCONNECT
            }
            runCatching { context.startService(intent) }
        }
    }
}
