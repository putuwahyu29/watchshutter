package id.wahyu.huaweishutter.watch

import android.annotation.SuppressLint
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothProfile
import android.bluetooth.le.ScanCallback
import android.bluetooth.le.ScanFilter
import android.bluetooth.le.ScanResult
import android.bluetooth.le.ScanSettings
import android.content.BroadcastReceiver
import android.os.ParcelUuid
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.Build
import id.wahyu.huaweishutter.RemoteEvent
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONObject
import java.io.IOException
import java.util.Calendar
import java.util.concurrent.ConcurrentHashMap

enum class WatchConnState {
    DISCONNECTED, CONNECTING, BONDING, AUTHENTICATING, INITIALIZING,
    CONNECTED, RECONNECTING, ERROR
}

data class LinkParamsInfo(
    val protocolVersion: Int,
    val sliceSize: Int,
    val mtu: Int,
    val authVersion: Int,
    val deviceSupportType: Int,
    val authAlgo: Int,
    val bondState: Int,
    val encryptMethod: Int
) {
    override fun toString(): String =
        "LinkParams: protocol=$protocolVersion slice=$sliceSize mtu=$mtu " +
            "authVersion=$authVersion deviceSupportType=$deviceSupportType " +
            "authAlgo=$authAlgo bondState=$bondState encryptMethod=$encryptMethod"
}

/**
 * Klien protokol Huawei mandiri: connect transport -> LinkParams ->
 * (DeviceStatus untuk Classic) -> cabang autentikasi sesuai
 * deviceSupportType (Normal / HiChainLite / HiChain-HiChain3) ->
 * capability -> ExtendedAccount -> ENABLE_CAMERA.
 *
 * Event kamera jam diteruskan lewat [onCameraEvent]; CAMERA_STARTED
 * dikirim 3 detik setelah OPEN, CAMERA_STOPPED setelah CLOSE.
 */
@SuppressLint("MissingPermission")
class HuaweiWatchClient(
    private val context: Context,
    private val prefs: WatchPrefs,
    private val log: (String) -> Unit,
    private val onState: (WatchConnState, String) -> Unit,
    private val onCameraEvent: (RemoteEvent) -> Unit,
    private val onLinkParams: (LinkParamsInfo) -> Unit
) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val session = HuaweiSession()
    private val parser = HuaweiPacketParser(session)
    private var transport: HuaweiTransport? = null
    private var device: BluetoothDevice? = null
    private var usedTransport: WatchTransport = WatchTransport.CLASSIC

    // Sesi model gerbang v1.0.6 (GT 6/GT 7/Band 11/11 Pro saja).
    // Model lain tidak pernah mengisi ini dan tetap jalur v1.0.5.
    @Volatile private var gatedModel: GatedConnectionPolicy.GatedModel? = null
    private val isGatedSession: Boolean get() = gatedModel != null
    @Volatile private var gatedHealthGroupTailSeen = false
    private val gatedAuthLimiter = GatedAuthCycleLimiter()

    /** Kegagalan LinkParams/auth sesi gerbang (untuk fallback + batas siklus). */
    private class GatedAuthFailureException(message: String, cause: Throwable? = null) :
        IOException(message, cause)

    @Volatile var userWantConnected = false
        private set
    @Volatile private var ready = false
    private var reconnectJob: Job? = null
    private var connectJob: Job? = null
    private var cameraStartedJob: Job? = null

    private data class PendingRequest(
        val deferred: CompletableDeferred<HuaweiPacket>,
        val accept: ((HuaweiPacket) -> Boolean)? = null
    )

    private val requestMutex = Mutex()
    private val pending = ConcurrentHashMap<Int, PendingRequest>()

    private var supportedServices: Set<Int> = emptySet()
    private var commandsPerService: Map<Int, Set<Int>> = emptyMap()
    private var expandCapabilities: ByteArray = ByteArray(0)
    var cameraSupported: Boolean = false
        private set

    private fun supportsCommand(service: Int, command: Int): Boolean =
        commandsPerService[service]?.contains(command) == true

    /** Account ID valid = 6-32 digit angka (misalnya 17 atau 19 digit); selain itu kosong. */
    private fun normalizeAccountId(raw: String): String? {
        val digits = raw.trim()
        return if (digits.length in 6..32 && digits.all { it.isDigit() }) digits else null
    }

    private fun supportsExpand(which: Int): Boolean {
        if (which >= expandCapabilities.size * 8) return false
        val bit = 1 shl (which % 8)
        return (expandCapabilities[which / 8].toInt() and bit) == bit
    }

    // ------------------------------------------------------------ lifecycle

    fun connect(device: BluetoothDevice, transportChoice: WatchTransport) {
        userWantConnected = true
        // Klasifikasi gerbang per nama model; GT 5/Band 10/model lain
        // menghasilkan null dan seluruh sesi tetap perilaku v1.0.5.
        gatedModel = GatedConnectionPolicy.classify(device.name)
        gatedAuthLimiter.reset()
        gatedHealthGroupTailSeen = false
        reconnectJob?.cancel()
        connectJob?.cancel()
        connectJob = scope.launch {
            var attempt = 0
            while (userWantConnected) {
                val waiter = CompletableDeferred<Unit>()
                disconnectWaiter = waiter
                try {
                    connectOnce(device, transportChoice)
                    attempt = 0
                    // connectOnce kembali hanya bila koneksi sudah siap;
                    // tunggu sinyal putus dari transport (aman dari race).
                    waiter.await()
                } catch (e: Exception) {
                    log("Koneksi gagal: ${e.message}")
                    onState(WatchConnState.ERROR, e.message ?: "Koneksi gagal")
                    // Batas siklus auth hanya model gerbang: kegagalan
                    // auth yang sama tidak diulang selamanya. Sesi
                    // GT 5/Band 10 reconnect seperti sebelumnya.
                    if (isGatedSession && e is GatedAuthFailureException &&
                        gatedAuthLimiter.recordAuthFailure()
                    ) {
                        userWantConnected = false
                        val msg = "Autentikasi model ini gagal berulang " +
                            "(${gatedAuthLimiter.consecutiveAuthFailures}x) — reconnect dihentikan " +
                            "agar tidak mengulang cara yang sama. " +
                            GatedConnectionPolicy.UNPAIR_INSTRUCTION_ID
                        log(msg)
                        onState(WatchConnState.ERROR, msg)
                    }
                }
                cleanupTransport()
                if (!userWantConnected) break
                attempt++
                val backoff = when (attempt) {
                    1 -> 1_000L; 2 -> 2_000L; 3 -> 5_000L; 4 -> 10_000L; else -> 30_000L
                }
                onState(WatchConnState.RECONNECTING, "Mencoba lagi dalam ${backoff / 1000} detik")
                log("Reconnect otomatis dalam ${backoff / 1000} detik (percobaan $attempt)")
                delay(backoff)
            }
            onState(WatchConnState.DISCONNECTED, "Terputus")
        }
    }

    fun disconnect() {
        // Pengguna mengetuk Putuskan: berhenti total, tidak reconnect.
        // Reconnect otomatis hanya berjalan selama userWantConnected
        // masih true, yaitu sesi yang pengguna mulai sendiri.
        userWantConnected = false
        reconnectJob?.cancel()
        connectJob?.cancel()
        disconnectWaiter?.complete(Unit)
        cameraStartedJob?.cancel()
        cleanupTransport()
        onState(WatchConnState.DISCONNECTED, "Terputus")
    }

    fun shutdown() {
        disconnect()
        scope.cancel()
    }

    @Volatile private var disconnectWaiter: CompletableDeferred<Unit>? = null

    private fun cleanupTransport() {
        ready = false
        cameraSupported = false
        pending.values.forEach { it.deferred.completeExceptionally(IOException("Koneksi ditutup")) }
        pending.clear()
        parser.reset()
        parser.streamMode = false
        transport?.close()
        transport = null
    }

    // ------------------------------------------------------------- connect

    private fun bondStateLabel(state: Int): String = when (state) {
        BluetoothDevice.BOND_BONDED -> "BONDED"
        BluetoothDevice.BOND_BONDING -> "BONDING"
        BluetoothDevice.BOND_NONE -> "NONE"
        else -> "$state"
    }

    private fun deviceTypeLabel(type: Int): String = when (type) {
        BluetoothDevice.DEVICE_TYPE_CLASSIC -> "CLASSIC"
        BluetoothDevice.DEVICE_TYPE_LE -> "LE"
        BluetoothDevice.DEVICE_TYPE_DUAL -> "DUAL"
        else -> "UNKNOWN"
    }

    private fun isConnectedInOsGatt(address: String): Boolean = runCatching {
        val mgr = context.getSystemService(Context.BLUETOOTH_SERVICE) as? BluetoothManager ?: return false
        mgr.getConnectedDevices(BluetoothProfile.GATT)
            .any { it.address.equals(address, ignoreCase = true) }
    }.getOrDefault(false)

    private suspend fun connectOnce(dev: BluetoothDevice, choice: WatchTransport) {
        if (isGatedSession) {
            connectOnceGated(dev, choice)
            return
        }
        device = dev
        onState(WatchConnState.CONNECTING, "Menghubungkan ke ${dev.name ?: dev.address}…")
        val osGattConnected = isConnectedInOsGatt(dev.address)
        log("Connect ke ${dev.name ?: "?"} (${dev.address}), pilihan transport $choice")
        log(
            "Diagnostik HP/perangkat: ${Build.MANUFACTURER} ${Build.MODEL} • Android ${Build.VERSION.RELEASE} (API ${Build.VERSION.SDK_INT}) • " +
                "type=${deviceTypeLabel(dev.type)} bond=${bondStateLabel(dev.bondState)} osGattConnected=$osGattConnected"
        )
        if (osGattConnected) {
            log(
                "Peringatan: ${dev.name ?: dev.address} masih terhubung di GATT sistem OS " +
                    "(kemungkinan dipegang Huawei Health / aplikasi lain). Ini sering memicu status=147 atau callback MTU ganda."
            )
        }

        val order = when (choice) {
            WatchTransport.CLASSIC -> listOf(WatchTransport.CLASSIC)
            WatchTransport.BLE -> listOf(WatchTransport.BLE)
            WatchTransport.AUTO -> autoOrder(dev)
        }
        var lastError: Exception? = null
        for ((index, kind) in order.withIndex()) {
            try {
                openTransport(dev, kind)
                usedTransport = kind
                break
            } catch (e: Exception) {
                lastError = e
                log("Transport $kind gagal: ${e.message}")
                cleanupTransport()
                if (index == order.lastIndex) throw e
            }
        }
        if (transport == null) throw lastError ?: IOException("Transport tidak tersedia")
        log("Transport aktif: ${transport?.name}")

        onState(WatchConnState.AUTHENTICATING, "Negosiasi LinkParams…")
        val link = requestLinkParams()
        onLinkParams(link)
        log(link.toString())

        if (usedTransport == WatchTransport.CLASSIC) {
            val status = runCatching { requestDeviceStatus() }.getOrElse {
                log("DeviceStatus gagal (${it.message}), lanjut autentikasi")
                -1
            }
            log("DeviceStatus: $status")
            if (status !in listOf(-1, 0, 1)) {
                log("Peringatan: DeviceStatus $status di luar -1/0/1, tetap lanjut autentikasi")
            }
        }

        authenticate(dev)
        onState(WatchConnState.INITIALIZING, "Inisialisasi layanan jam…")
        initialize(dev)
        ready = true
        prefs.lastAddress = dev.address
        prefs.lastName = dev.name ?: ""
        onState(
            WatchConnState.CONNECTED,
            if (cameraSupported) "Terhubung — Remote Shutter aktif"
            else "Terhubung — jam tidak mendukung Remote Shutter (0x01/0x29 tidak ada)"
        )
        log("Siap. Kamera remote: ${if (cameraSupported) "didukung" else "TIDAK didukung jam ini"}")
    }

    // ---- Jalur model gerbang v1.0.6: GT 6/GT 7/Band 11/11 Pro ----
    // Model di luar gerbang tidak pernah masuk fungsi-fungsi ini.

    private suspend fun connectOnceGated(dev: BluetoothDevice, choice: WatchTransport) {
        device = dev
        gatedHealthGroupTailSeen = false
        onState(WatchConnState.CONNECTING, "Menghubungkan ke ${dev.name ?: dev.address}…")
        val osGattConnected = isConnectedInOsGatt(dev.address)
        log("Connect gerbang ke ${dev.name ?: "?"} (${dev.address}), pilihan transport $choice")
        log(
            "Diagnostik HP/perangkat: ${Build.MANUFACTURER} ${Build.MODEL} • Android ${Build.VERSION.RELEASE} (API ${Build.VERSION.SDK_INT}) • " +
                "type=${deviceTypeLabel(dev.type)} bond=${bondStateLabel(dev.bondState)} osGattConnected=$osGattConnected " +
                "modelGerbang=$gatedModel rute=RFCOMM-utama"
        )
        val hasSavedKey = prefs.hasSecretKey(dev.address)
        val remembered = prefs.gatedTransport(dev.address)
        var advertiser: BluetoothDevice? = null
        var advertiserScanned = false
        suspend fun scanAdvertiser(): BluetoothDevice? {
            if (!advertiserScanned) {
                advertiserScanned = true
                advertiser = findGatedAdvertiser(dev)
            }
            return advertiser
        }

        val queue = mutableListOf<WatchTransport>()
        when (choice) {
            WatchTransport.CLASSIC -> queue.add(WatchTransport.CLASSIC)
            WatchTransport.BLE -> {
                val adv = if (hasSavedKey) scanAdvertiser() else null
                if (!GatedConnectionPolicy.bleReconnectAllowed(hasSavedKey, adv != null)) {
                    throw IOException(
                        "BLE model ini hanya untuk reconnect kunci tersimpan dari iklan yang " +
                            "terlihat; pairing pertama harus lewat Bluetooth Classic. " +
                            GatedConnectionPolicy.UNPAIR_INSTRUCTION_ID
                    )
                }
                queue.add(WatchTransport.BLE)
            }
            WatchTransport.AUTO -> {
                if (remembered == WatchTransport.BLE && hasSavedKey) {
                    val adv = scanAdvertiser()
                    queue.addAll(
                        GatedConnectionPolicy.transportOrder(remembered, hasSavedKey, adv != null)
                    )
                } else {
                    // RFCOMM dulu; BLE ditambahkan sebagai fallback hanya
                    // bila RFCOMM gagal dan iklan benar-benar terlihat.
                    queue.add(WatchTransport.CLASSIC)
                }
            }
        }

        val tried = mutableSetOf<WatchTransport>()
        var lastError: Exception? = null
        var index = 0
        while (index < queue.size) {
            val kind = queue[index++]
            if (!tried.add(kind)) continue
            try {
                usedTransport = kind
                if (kind == WatchTransport.BLE) {
                    val adv = advertiser ?: scanAdvertiser()
                        ?: throw IOException(
                            "Iklan BLE ${dev.name ?: dev.address} tidak terlihat — " +
                                "tidak menghubungi alamat tersimpan yang diam. " +
                                GatedConnectionPolicy.UNPAIR_INSTRUCTION_ID
                        )
                    openGatedBleTransport(adv)
                } else {
                    openTransport(dev, WatchTransport.CLASSIC, gated = true)
                }
                log("Transport gerbang aktif: ${transport?.name}")
                try {
                    authenticateGated(dev, kind)
                } catch (e: Exception) {
                    // Fallback transport juga saat auth gagal, bukan
                    // hanya transport gagal dibuka.
                    throw if (e is GatedAuthFailureException) e else GatedAuthFailureException(
                        gatedAuthFailureMessage(kind, e), e
                    )
                }
                // Sukses terautentikasi: ingat transport per alamat.
                prefs.setGatedTransport(dev.address, kind)
                gatedAuthLimiter.recordSuccess()
                ready = true
                prefs.lastAddress = dev.address
                prefs.lastName = dev.name ?: ""
                onState(
                    WatchConnState.CONNECTED,
                    if (cameraSupported) "Terhubung — Remote Shutter aktif"
                    else "Terhubung — jam tidak mendukung Remote Shutter (0x01/0x29 tidak ada)"
                )
                log("Siap. Kamera remote: ${if (cameraSupported) "didukung" else "TIDAK didukung jam ini"}")
                return
            } catch (e: Exception) {
                lastError = e
                log("Transport gerbang $kind gagal: ${e.message}")
                cleanupTransport()
                // Tambahkan fallback transport lain bila belum dicoba
                // dan diizinkan kebijakan gerbang.
                if (choice == WatchTransport.AUTO) {
                    val other = if (kind == WatchTransport.CLASSIC) {
                        WatchTransport.BLE
                    } else {
                        WatchTransport.CLASSIC
                    }
                    if (other !in tried && other !in queue) {
                        if (other == WatchTransport.BLE) {
                            if (hasSavedKey) {
                                val adv = scanAdvertiser()
                                if (GatedConnectionPolicy.bleReconnectAllowed(
                                        hasSavedKey, adv != null
                                    )
                                ) {
                                    log("Fallback BLE reconnect (op=2) dari iklan terlihat")
                                    queue.add(other)
                                } else {
                                    log(
                                        "Iklan BLE tidak terlihat — tidak ada fallback GATT " +
                                            "alamat tersimpan untuk model gerbang"
                                    )
                                }
                            } else {
                                log(
                                    "Belum ada kunci tersimpan — pairing pertama model gerbang " +
                                        "tidak lewat BLE"
                                )
                            }
                        } else {
                            log("Fallback Bluetooth Classic RFCOMM sesudah BLE gagal")
                            queue.add(other)
                        }
                    }
                }
            }
        }
        throw lastError ?: IOException(
            "Koneksi model gerbang gagal. " + GatedConnectionPolicy.UNPAIR_INSTRUCTION_ID
        )
    }

    private fun gatedAuthFailureMessage(kind: WatchTransport, e: Exception): String {
        if (gatedHealthGroupTailSeen && kind == WatchTransport.BLE) {
            return "Pairing pertama lewat BLE tidak bisa diterima HP ini: balasan HiChain " +
                "op=1 terpotong batas notifikasi Android 14+ (ekor JSON health_group_name " +
                "tanpa kepala frame). Cara ini tidak diulang; pairing pertama model ini " +
                "harus lewat Bluetooth Classic. " +
                GatedConnectionPolicy.UNPAIR_INSTRUCTION_ID
        }
        return "Autentikasi gerbang lewat $kind gagal: ${e.message}. " +
            GatedConnectionPolicy.UNPAIR_INSTRUCTION_ID
    }

    /** LinkParams -> DeviceStatus (Classic) -> autentikasi -> inisialisasi. */
    private suspend fun authenticateGated(dev: BluetoothDevice, kind: WatchTransport) {
        onState(WatchConnState.AUTHENTICATING, "Negosiasi LinkParams…")
        val link = requestLinkParams()
        onLinkParams(link)
        log(link.toString())
        if (kind == WatchTransport.BLE) {
            val limit = GatedConnectionPolicy.blePayloadLimit(
                link.mtu, transport?.negotiatedMtu ?: 23
            )
            (transport as? BleTransport)?.payloadLimitOverride = limit
            session.maxSliceSize = (limit - 8).coerceAtLeast(20)
            log("Payload write BLE gerbang dibatasi $limit byte (mtuLinkParams=${link.mtu})")
        }
        if (kind == WatchTransport.CLASSIC) {
            val status = runCatching { requestDeviceStatus() }.getOrElse {
                log("DeviceStatus gagal (${it.message}), lanjut autentikasi")
                -1
            }
            log("DeviceStatus: $status")
        }
        authenticate(dev)
        onState(WatchConnState.INITIALIZING, "Inisialisasi layanan jam…")
        initialize(dev)
    }

    /**
     * BLE gerbang: direct connect dipotong 8 detik maks dua kali,
     * lalu satu autoConnect 20 detik. Selalu TRANSPORT_LE. Hanya
     * tahap membuka transport yang diulang; kegagalan auth sesudah
     * transport terbuka ditangani fallback transport di pemanggil.
     */
    private suspend fun openGatedBleTransport(advertiser: BluetoothDevice) {
        val attempts = listOf(false to 8_000L, false to 8_000L, true to 20_000L)
        var lastError: Exception? = null
        for ((i, attempt) in attempts.withIndex()) {
            val (autoConnect, timeoutMs) = attempt
            try {
                log(
                    "Menghubungkan BLE GATT gerbang percobaan ${i + 1}" +
                        "${if (autoConnect) " (autoConnect)" else ""}, TRANSPORT_LE…"
                )
                openTransport(
                    advertiser, WatchTransport.BLE, gated = true,
                    autoConnect = autoConnect, gatedConnectTimeoutMs = timeoutMs
                )
                return
            } catch (e: Exception) {
                lastError = e
                log("BLE gerbang percobaan ${i + 1} gagal: ${e.message}")
                cleanupTransport()
            }
        }
        throw lastError ?: IOException(
            "BLE gerbang tetap tidak tersambung sesudah 2x direct connect + 1x autoConnect. " +
                GatedConnectionPolicy.UNPAIR_INSTRUCTION_ID
        )
    }

    /** Satu scan tanpa filter 6 detik; cocok alamat atau nama dasar. */
    private suspend fun findGatedAdvertiser(dev: BluetoothDevice): BluetoothDevice? {
        val adapter = bluetoothAdapter(context) ?: return null
        val scanner = adapter.bluetoothLeScanner ?: return null
        val targetName = dev.name ?: ""
        val found = CompletableDeferred<BluetoothDevice>()
        var seenCount = 0
        val cb = object : ScanCallback() {
            override fun onScanResult(callbackType: Int, result: ScanResult) {
                seenCount++
                val name = result.scanRecord?.deviceName
                    ?: runCatching { result.device.name }.getOrNull()
                if (result.device.address.equals(dev.address, ignoreCase = true) ||
                    GatedConnectionPolicy.advertisementMatches(name, targetName)
                ) {
                    if (!found.isCompleted) {
                        log(
                            "Iklan BLE gerbang ditemukan: ${name ?: result.device.address} " +
                                "(${result.device.address}, rssi=${result.rssi})"
                        )
                        found.complete(result.device)
                    }
                }
            }

            override fun onScanFailed(errorCode: Int) {
                if (!found.isCompleted) {
                    log("Pindai iklan BLE gerbang gagal (kode=$errorCode)")
                    found.completeExceptionally(IOException("scan failed $errorCode"))
                }
            }
        }
        return try {
            scanner.startScan(
                null,
                ScanSettings.Builder().setScanMode(ScanSettings.SCAN_MODE_LOW_LATENCY).build(),
                cb
            )
            val matched = withTimeoutOrNull(6_000L) { found.await() }
            runCatching { scanner.stopScan(cb) }
            if (matched == null) {
                log(
                    "Iklan BLE gerbang tidak terlihat (tanpa-filter=$seenCount paket dalam 6 dtk)"
                )
            } else {
                delay(250)
            }
            matched
        } catch (_: Exception) {
            runCatching { scanner.stopScan(cb) }
            null
        }
    }

    private fun autoOrder(dev: BluetoothDevice): List<WatchTransport> {
        val name = (dev.name ?: "").lowercase()
        return when {
            dev.type == BluetoothDevice.DEVICE_TYPE_LE -> listOf(WatchTransport.BLE, WatchTransport.CLASSIC)
            dev.type == BluetoothDevice.DEVICE_TYPE_CLASSIC -> listOf(WatchTransport.CLASSIC, WatchTransport.BLE)
            "band" in name -> listOf(WatchTransport.BLE, WatchTransport.CLASSIC)
            // Jam GT/Watch/Fit generasi baru = Classic; coba itu dulu.
            else -> listOf(WatchTransport.CLASSIC, WatchTransport.BLE)
        }
    }

    private suspend fun openTransport(
        dev: BluetoothDevice,
        kind: WatchTransport,
        gated: Boolean = false,
        autoConnect: Boolean = false,
        gatedConnectTimeoutMs: Long? = null
    ) {
        val adapter = bluetoothAdapter(context)
        val t: HuaweiTransport = when (kind) {
            WatchTransport.CLASSIC -> {
                if (dev.bondState != BluetoothDevice.BOND_BONDED) {
                    onState(WatchConnState.BONDING, "Bonding Bluetooth — konfirmasi di jam/HP bila diminta")
                    log("Jam belum ter-bonding Android, memulai createBond()")
                    bondAndWait(dev)
                }
                RfcommTransport(dev, gated = gated) {
                    runCatching { adapter?.cancelDiscovery() }
                }
            }
            else -> if (gated) {
                // dev di sini sudah perangkat iklan hasil scan gerbang.
                BleTransport(
                    context, dev, onLog = log, gated = true,
                    autoConnect = autoConnect,
                    gatedConnectTimeoutMs = gatedConnectTimeoutMs
                )
            } else {
                BleTransport(context, findBleAdvertiser(dev), onLog = log)
            }
        }
        parser.streamMode = gated
        parser.onBadMagic = { actual, detail ->
            log("Packet error: Bad magic byte: 0x${actual.toString(16).uppercase()} (expected 0x5A) [$detail]")
        }
        t.onData = { chunk ->
            if (gated) {
                // Log per chunk sesi gerbang saja: ukuran + 2 byte awal,
                // tanpa Account ID/kunci/identitas.
                val head = chunk.take(2).toByteArray().toHex()
                log("RX gerbang ${t.name}: ${chunk.size}B head=$head")
                if (kind == WatchTransport.BLE &&
                    GatedConnectionPolicy.isHealthGroupTail(chunk)
                ) {
                    gatedHealthGroupTailSeen = true
                    log(
                        "Ekor JSON health_group_name terdeteksi tanpa kepala frame — " +
                            "balasan HiChain op=1 terpotong batas notifikasi Android 14+"
                    )
                }
            }
            val packets = runCatching { parser.feed(chunk) }.getOrElse {
                log("Paket masuk tidak valid: ${it.message}")
                emptyList()
            }
            packets.forEach { handlePacket(it) }
        }
        t.onDisconnected = { reason ->
            log(reason)
            if (ready || userWantConnected) {
                onState(WatchConnState.RECONNECTING, reason)
            }
            disconnectWaiter?.complete(Unit)
            pending.values.forEach { it.deferred.completeExceptionally(IOException(reason)) }
            pending.clear()
        }
        transport = t
        t.connect()
        session.maxSliceSize = if (kind == WatchTransport.CLASSIC) {
            Int.MAX_VALUE
        } else {
            val maxAttr = minOf(maxOf(20, t.negotiatedMtu - 3), 512)
            (maxAttr - 8).coerceAtLeast(20)
        }
    }

    /**
     * Alamat iklan BLE jam bisa berbeda dari alamat Classic-nya.
     * Sebelum connect GATT, pindai 2 tahap: filter (2,5 dtk) lalu
     * tanpa filter (3,5 dtk) untuk menangani OEM yang membuang hasil filter
     * atau iklan tanpa service UUID FE86.
     */
    private suspend fun findBleAdvertiser(dev: BluetoothDevice): BluetoothDevice {
        val adapter = bluetoothAdapter(context) ?: return dev
        val scanner = adapter.bluetoothLeScanner ?: return dev
        val targetName = dev.name ?: ""
        fun sameNamePrefix(candidate: String?): Boolean {
            if (candidate.isNullOrBlank() || targetName.isBlank()) return false
            val a = candidate.lowercase()
            val b = targetName.lowercase()
            return a == b || a.startsWith(b.substringBefore("-")) ||
                b.startsWith(a.substringBefore("-"))
        }

        suspend fun runScanPass(
            filters: List<ScanFilter>?,
            timeoutMs: Long,
            phaseLabel: String
        ): Pair<BluetoothDevice?, Int> {
            val found = CompletableDeferred<BluetoothDevice>()
            var seenCount = 0
            val cb = object : ScanCallback() {
                override fun onScanResult(callbackType: Int, result: ScanResult) {
                    seenCount++
                    val rec = result.scanRecord
                    val name = rec?.deviceName
                        ?: runCatching { result.device.name }.getOrNull()
                    if (result.device.address.equals(dev.address, ignoreCase = true) ||
                        sameNamePrefix(name)
                    ) {
                        val hasSvc = rec?.serviceUuids.orEmpty().any {
                            it.uuid == HuaweiUuids.BLE_SERVICE || it.uuid == HuaweiUuids.HONOR_SERVICE
                        }
                        if (!found.isCompleted) {
                            log(
                                "Iklan BLE ditemukan ($phaseLabel): ${name ?: result.device.address} " +
                                    "(${result.device.address}, rssi=${result.rssi}, fe86=$hasSvc)"
                            )
                            found.complete(result.device)
                        }
                    }
                }

                override fun onScanFailed(errorCode: Int) {
                    if (!found.isCompleted) {
                        log("Pindai iklan BLE gagal ($phaseLabel, kode=$errorCode)")
                        found.completeExceptionally(IOException("scan failed $errorCode"))
                    }
                }
            }
            return try {
                scanner.startScan(
                    filters,
                    ScanSettings.Builder().setScanMode(ScanSettings.SCAN_MODE_LOW_LATENCY).build(),
                    cb
                )
                val matched = withTimeoutOrNull(timeoutMs) { found.await() }
                runCatching { scanner.stopScan(cb) }
                matched to seenCount
            } catch (_: Exception) {
                runCatching { scanner.stopScan(cb) }
                null to seenCount
            }
        }

        val filters = buildList {
            add(ScanFilter.Builder().setServiceUuid(ParcelUuid(HuaweiUuids.BLE_SERVICE)).build())
            add(ScanFilter.Builder().setServiceUuid(ParcelUuid(HuaweiUuids.HONOR_SERVICE)).build())
            add(ScanFilter.Builder().setDeviceAddress(dev.address).build())
            if (targetName.isNotBlank()) {
                add(ScanFilter.Builder().setDeviceName(targetName).build())
            }
        }
        val (filteredMatch, filteredSeen) = runScanPass(filters, 2_500L, "filtered")
        if (filteredMatch != null) {
            if (!filteredMatch.address.equals(dev.address, ignoreCase = true)) {
                log("Alamat BLE berbeda dari Classic (${dev.address} → ${filteredMatch.address}), memakai alamat BLE")
            }
            delay(250)
            return filteredMatch
        }
        val (unfilteredMatch, unfilteredSeen) = runScanPass(null, 3_500L, "unfiltered")
        if (unfilteredMatch != null) {
            if (!unfilteredMatch.address.equals(dev.address, ignoreCase = true)) {
                log("Alamat BLE berbeda dari Classic (${dev.address} → ${unfilteredMatch.address}), memakai alamat BLE")
            }
            delay(250)
            return unfilteredMatch
        }
        log(
            "Iklan BLE tidak terlihat (filter=$filteredSeen paket, tanpa-filter=$unfilteredSeen paket). " +
                "Jika masih terhubung ke Huawei Health / HP lain, jam berhenti beriklan — mencoba alamat tersimpan ${dev.address}"
        )
        return dev
    }

    private suspend fun bondAndWait(dev: BluetoothDevice) {
        val deferred = CompletableDeferred<Boolean>()
        val receiver = object : BroadcastReceiver() {
            override fun onReceive(c: Context, intent: Intent) {
                if (intent.action != BluetoothDevice.ACTION_BOND_STATE_CHANGED) return
                val changed: BluetoothDevice? =
                    if (Build.VERSION.SDK_INT >= 33) {
                        intent.getParcelableExtra(BluetoothDevice.EXTRA_DEVICE, BluetoothDevice::class.java)
                    } else {
                        @Suppress("DEPRECATION")
                        intent.getParcelableExtra(BluetoothDevice.EXTRA_DEVICE)
                    }
                if (changed?.address != dev.address) return
                when (intent.getIntExtra(BluetoothDevice.EXTRA_BOND_STATE, BluetoothDevice.BOND_NONE)) {
                    BluetoothDevice.BOND_BONDED -> deferred.complete(true)
                    BluetoothDevice.BOND_NONE -> deferred.complete(false)
                }
            }
        }
        val filter = IntentFilter(BluetoothDevice.ACTION_BOND_STATE_CHANGED)
        if (Build.VERSION.SDK_INT >= 33) {
            context.registerReceiver(receiver, filter, Context.RECEIVER_NOT_EXPORTED)
        } else {
            context.registerReceiver(receiver, filter)
        }
        try {
            if (!dev.createBond()) {
                log("createBond() ditolak Android; lanjut mencoba RFCOMM")
                return
            }
            val ok = withTimeoutOrNull(60_000) { deferred.await() }
            log("Hasil bonding: ${ok ?: "timeout"}")
        } finally {
            runCatching { context.unregisterReceiver(receiver) }
        }
    }

    // ------------------------------------------------------- request/response

    private fun handlePacket(packet: HuaweiPacket) {
        // Event kamera selalu asinkron, jangan sampai tertelan pending.
        if (packet.serviceId == 0x01 && packet.commandId == 0x29) {
            handleCameraPacket(packet)
            return
        }
        val key = (packet.serviceId shl 8) or packet.commandId
        val waiter = pending[key]
        if (waiter != null) {
            val accepted = waiter.accept?.invoke(packet) ?: true
            if (accepted) {
                pending.remove(key, waiter)
                waiter.deferred.complete(packet)
            } else {
                log("Paket perantara/basi diabaikan svc=0x${packet.serviceId.toString(16)} cmd=0x${packet.commandId.toString(16)}")
            }
        } else {
            log("Paket asinkron svc=0x${packet.serviceId.toString(16)} cmd=0x${packet.commandId.toString(16)}")
        }
    }

    private suspend fun send(
        serviceId: Int,
        commandId: Int,
        tlv: Tlv,
        encrypted: Boolean = true,
        sliced: Boolean = true
    ) {
        val t = transport ?: throw IOException("Transport belum terhubung")
        val frames = HuaweiPackets.build(session, serviceId, commandId, tlv, encrypted, sliced)
        for (frame in frames) {
            t.write(frame)
            if (isGatedSession) {
                log(
                    "TX gerbang ${t.name}: ${frame.size}B svc=0x${serviceId.toString(16)} " +
                        "cmd=0x${commandId.toString(16)} status=ok"
                )
            }
        }
    }

    /** Kirim request dan tunggu balasan service/command yang sama. */
    private suspend fun request(
        serviceId: Int,
        commandId: Int,
        tlv: Tlv,
        encrypted: Boolean = true,
        sliced: Boolean = true,
        timeoutMs: Long = 10_000,
        accept: ((HuaweiPacket) -> Boolean)? = null
    ): HuaweiPacket = requestMutex.withLock {
        val key = (serviceId shl 8) or commandId
        val deferred = CompletableDeferred<HuaweiPacket>()
        pending[key] = PendingRequest(deferred, accept)
        try {
            send(serviceId, commandId, tlv, encrypted, sliced)
            withTimeoutOrNull(timeoutMs) { deferred.await() }
                ?: throw IOException(
                    "Timeout menunggu balasan svc=0x${serviceId.toString(16)} cmd=0x${commandId.toString(16)}"
                )
        } finally {
            pending.remove(key)
        }
    }

    /** Request opsional init: kegagalan dicatat, tidak menggagalkan koneksi. */
    private suspend fun optionalRequest(
        label: String,
        serviceId: Int,
        commandId: Int,
        tlv: Tlv,
        timeoutMs: Long = 5_000
    ): HuaweiPacket? = runCatching {
        request(serviceId, commandId, tlv, timeoutMs = timeoutMs)
    }.onFailure { log("$label gagal: ${it.message}") }.getOrNull()

    // ------------------------------------------------------------ LinkParams

    private suspend fun requestLinkParams(): LinkParamsInfo {
        val tlv = Tlv().put(0x01).put(0x02).put(0x03).put(0x04)
        val resp = try {
            request(0x01, 0x01, tlv, encrypted = false, sliced = false, timeoutMs = 8_000)
        } catch (e: IOException) {
            if (e.message?.startsWith("Timeout") != true) throw e
            log("LinkParams belum dibalas dalam 8 detik — mencoba sekali lagi...")
            delay(600)
            request(0x01, 0x01, tlv, encrypted = false, sliced = false, timeoutMs = 10_000)
        }
        session.protocolVersion = resp.tlv.byte(0x01) ?: 0
        session.sliceSize = resp.tlv.short(0x02) ?: 0xF4
        session.mtu = resp.tlv.short(0x03) ?: 0x14
        session.interval = resp.tlv.short(0x04) ?: 0
        val auth = resp.tlv.bytes(0x05)
            ?: throw IOException("LinkParams tanpa tag 0x05 (authVersion/nonce)")
        require(auth.size >= 18) { "Tag 0x05 LinkParams terlalu pendek: ${auth.size}" }
        session.authVersion = auth.u8(1)
        session.serverNonce = auth.copyOfRange(2, 18)
        session.deviceSupportType = resp.tlv.byte(0x07) ?: 0
        session.authAlgo = resp.tlv.byte(0x08) ?: 0
        session.bondState = resp.tlv.byte(0x09) ?: 0
        session.encryptMethod = resp.tlv.byte(0x0C) ?: 0
        session.encryptionCounter = 0
        session.secretKey = null
        session.firstKey = null
        session.pinCode = null
        return LinkParamsInfo(
            session.protocolVersion, session.sliceSize, session.mtu,
            session.authVersion, session.deviceSupportType, session.authAlgo,
            session.bondState, session.encryptMethod
        )
    }

    private suspend fun requestDeviceStatus(): Int {
        val resp = request(0x01, 0x16, Tlv().put(0x01), encrypted = false)
        return resp.tlv.byte(0x01)?.let { if (it > 127) it - 256 else it } ?: -1
    }

    // ------------------------------------------------------------ autentikasi

    private suspend fun authenticate(dev: BluetoothDevice) {
        val type = session.deviceSupportType
        if (type !in listOf(1, 2, 3, 4)) {
            log("Cabang autentikasi: Normal (deviceSupportType=$type)")
            session.authMode = 0
            authenticateNormalOrLite(dev, hiChainLite = false)
            return
        }
        session.authMode = if (type == 4) 4 else 2
        val authType = requestSecurityNegotiation()
        log("SecurityNegotiation authType=$authType (authMode=${session.authMode})")
        // Gating HiChainLite mengikuti HuaFace Studio yang terbukti:
        // hanya authVersion 1 + type 2 + bukan GCM + authAlgo 0/1.
        val hiChainLite = session.authVersion == 1 && type == 2 && !session.useGcm &&
            session.authAlgo in listOf(0, 1) && authType in listOf(1, 2)
        when {
            hiChainLite -> {
                log("Cabang autentikasi: HiChainLite")
                authenticateNormalOrLite(dev, hiChainLite = true)
            }
            authType == 0x186A0 || (authType xor 1) == 4 || (authType xor 2) == 4 -> {
                log("Cabang autentikasi: HiChain${if (type == 4) "3" else ""}")
                authenticateHiChain(dev)
            }
            else -> throw IOException("authType SecurityNegotiation tidak dikenal: $authType")
        }
    }

    private suspend fun requestSecurityNegotiation(): Int {
        val tlv = Tlv().put(0x01, session.authMode)
        if (session.authMode == 2 || session.authMode == 4) tlv.put(0x02, 1)
        tlv.put(0x05, prefs.androidId.toByteArray(Charsets.UTF_8))
            .put(0x03, 1)
            .put(0x04, 0)
        if (session.authMode == 4) {
            tlv.put(0x06).putString(0x07, Build.MODEL ?: "Android")
        }
        if (session.encryptMethod == 1) tlv.put(0x0D, 1)
        val resp = request(0x01, 0x33, tlv, encrypted = false)
        return parseSecurityNegotiationAuthType(resp.tlv)
    }

    private suspend fun requestPinCode(): ByteArray {
        // Pengguna mungkin harus konfirmasi di layar jam: beri 60 detik
        // (pola HuaFace Studio), bukan timeout request biasa 10 detik.
        val resp = request(0x01, 0x2C, Tlv().put(0x01), encrypted = false, timeoutMs = 60_000)
        val message = resp.tlv.bytes(0x01) ?: throw IOException("PinCode tanpa tag 0x01")
        val iv = resp.tlv.bytes(0x02) ?: throw IOException("PinCode tanpa IV tag 0x02")
        val pin = HuaweiCrypto.decryptPinCode(session, message, iv)
        session.pinCode = pin
        log("PinCode diterima (${pin.size} byte)")
        return pin
    }

    /** Mode Normal dan HiChainLite berbagi Auth + BondParams + Bond. */
    private suspend fun authenticateNormalOrLite(dev: BluetoothDevice, hiChainLite: Boolean) {
        var secretKey = prefs.secretKey(dev.address)
        if (secretKey == null) {
            secretKey = randomBytes(16)
            prefs.setSecretKey(dev.address, secretKey)
            log("Secret key baru dibuat untuk jam ini")
        }
        session.secretKey = secretKey

        if (hiChainLite && session.pinCode == null && session.authVersion != 2) {
            requestPinCode()
        }
        requestAuth(secretKey)

        // Normal di Classic: cukup Auth. Normal BLE dan HiChainLite:
        // lanjut BondParams + Bond.
        if (!hiChainLite && usedTransport == WatchTransport.CLASSIC) {
            log("Mode Normal Classic: BondParams/Bond dilewati")
            return
        }
        val bondStatus = requestBondParams()
        if (!hiChainLite && bondStatus == 1) {
            log("BondParams status=1: sudah ter-bond, Bond dilewati")
            return
        }
        requestBond(dev, hiChainLite)
    }

    private suspend fun requestAuth(secretKey: ByteArray) {
        val clientNonce = randomBytes(16)
        val doubleNonce = session.serverNonce + clientNonce
        val key = if (session.authMode == 2) {
            if (session.authVersion == 2) secretKey else session.pinCode
        } else null
        val digest = HuaweiCrypto.digestAuth(
            session, HuaweiCrypto.MESSAGE_CHALLENGE, key, doubleNonce
        )
        val challenge = digest.copyOfRange(0, 32)
        session.firstKey = digest.copyOfRange(32, 48)
        val nonce = u16beBytes(session.authVersion) + clientNonce
        val tlv = Tlv().put(0x01, challenge).put(0x02, nonce)
        if (session.authMode == 2) tlv.put(0x03, session.authAlgo)
        val resp = request(0x01, 0x13, tlv, encrypted = false)
        val expected = HuaweiCrypto.digestAuth(
            session, HuaweiCrypto.MESSAGE_RESPONSE, key, doubleNonce
        ).copyOfRange(0, 32)
        val actual = resp.tlv.bytes(0x01)
            ?: throw IOException("Balasan Auth tanpa challenge tag 0x01")
        if (!expected.contentEquals(actual)) {
            throw IOException(
                "Jawaban challenge Auth tidak cocok — kemungkinan jam terikat " +
                    "akun/aplikasi lain. Pastikan Huawei Health terputus dan " +
                    "account ID benar, atau reset pairing di aplikasi ini."
            )
        }
        log("Auth challenge OK")
    }

    private suspend fun requestBondParams(): Int {
        val tlv = Tlv()
            .put(0x01)
            .put(0x03, prefs.serial.toByteArray(Charsets.UTF_8))
            .put(0x04, 2)
            .put(0x05)
            .put(0x07, prefs.fakeMac.toByteArray(Charsets.UTF_8))
            .put(0x09)
        val resp = request(0x01, 0x0F, tlv, encrypted = false)
        val status = resp.tlv.byte(0x01) ?: 0
        resp.tlv.int(0x09)?.let { session.encryptionCounter = it.toLong() and 0xFFFFFFFFL }
        log("BondParams status=$status encryptionCounter=${session.encryptionCounter}")
        return status
    }

    private suspend fun requestBond(dev: BluetoothDevice, hiChainLite: Boolean) {
        val secretKey = session.secretKey ?: throw IOException("Secret key kosong saat Bond")
        val iv = session.nextIv()
        val encryptionKey = if (hiChainLite) {
            session.firstKey ?: throw IOException("firstKey kosong saat Bond HiChainLite")
        } else {
            HuaweiCrypto.createBondingKeyFromMac(session.authVersion, dev.address)
        }
        val encryptedKey = HuaweiCrypto.encryptBondingKey(
            session.encryptMethod, secretKey, encryptionKey, iv
        )
        val tlv = Tlv()
            .put(0x01)
            .put(0x03, 0)
            .put(0x05, prefs.serial.toByteArray(Charsets.UTF_8))
            .put(0x06, encryptedKey)
            .put(0x07, iv)
        // Jam mungkin tidak membalas Bond dengan paket yang sama; jangan
        // jadikan timeout sebagai kegagalan fatal.
        val resp = runCatching {
            request(0x01, 0x0E, tlv, encrypted = false, timeoutMs = 5_000)
        }.getOrNull()
        log(if (resp != null) "Bond dibalas jam" else "Bond terkirim (tanpa balasan, lanjut)")
    }

    // --------------------------------------------------------------- HiChain

    private class HiChainRejectedKeyException(message: String) : IOException(message)

    private suspend fun authenticateHiChain(dev: BluetoothDevice) {
        val stored = prefs.secretKey(dev.address)
        if (isGatedSession && usedTransport == WatchTransport.BLE && stored == null) {
            // Pertahanan berlapis: routing gerbang sudah mencegah ini,
            // tetapi op=1 tidak pernah boleh lewat BLE untuk model
            // gerbang (Android 14+ membuang notifikasi balasan >512B).
            throw GatedAuthFailureException(
                "Pairing pertama (HiChain op=1) model ini tidak lewat BLE" +
                    if (Build.VERSION.SDK_INT >= 34) {
                        " di Android 14+ karena balasan jam terpotong batas notifikasi"
                    } else {
                        ""
                    } +
                    "; gunakan Bluetooth Classic. " +
                    GatedConnectionPolicy.UNPAIR_INSTRUCTION_ID
            )
        }
        if (stored == null) {
            log("Pairing HiChain pertama: konfirmasi permintaan pairing di jam bila muncul")
            onState(WatchConnState.AUTHENTICATING, "Pairing pertama — konfirmasi di jam bila diminta")
            requestPinCode()
            hiChainOperation(dev, operationCode = 1)
            hiChainOperation(dev, operationCode = 2)
            return
        }
        try {
            hiChainOperation(dev, operationCode = 2)
        } catch (e: HiChainRejectedKeyException) {
            // Hanya hapus kunci tersimpan bila jam benar-benar menolak kunci
            // (mis. groupErrorMsg / token / returnCodeMac tidak cocok),
            // bukan saat timeout/putus sementara.
            prefs.forgetSecretKey(dev.address)
            if (isGatedSession) {
                throw GatedAuthFailureException(
                    "Kunci pairing lama ditolak jam/band dan sudah dihapus otomatis " +
                        "(${e.message}). " + GatedConnectionPolicy.UNPAIR_INSTRUCTION_ID +
                        " Pastikan Account ID (15–20 digit, mis. 17 atau 19 digit) sudah benar."
                )
            }
            throw IOException(
                "Kunci pairing lama ditolak jam/band dan sudah dihapus otomatis " +
                    "(${e.message}). Langkah pemulihan (terutama Band 9 / Band 11): " +
                    "1) Paksa Berhenti Huawei Health, 2) Putuskan lalu ketuk Hubungkan lagi, " +
                    "3) Konfirmasi permintaan pairing di layar jam/band, " +
                    "4) Pastikan Account ID (15–20 digit, mis. 17 atau 19 digit) sudah benar."
            )
        }
    }

    /**
     * Satu operasi HiChain (1=auth, 2=bind), 4 langkah JSON di command 0x28.
     * Langkah 3 hanya untuk operationCode 1.
     */
    private suspend fun hiChainOperation(dev: BluetoothDevice, operationCode: Int) {
        val requestId = System.currentTimeMillis()
        val authIdSelf = prefs.androidId.toByteArray(Charsets.UTF_8)
        val seed = randomBytes(32)
        val randSelf = randomBytes(16)

        // Langkah 1
        val step1 = hiChainRequest(
            operationCode, requestId, messageId = 1,
            payload = JSONObject()
                .put("isoSalt", randSelf.toHex())
                .put("peerAuthId", authIdSelf.toHex())
                .put("operationCode", operationCode)
                .put("seed", seed.toHex())
                .put("peerUserType", 0)
                .apply {
                    if (operationCode == 2) {
                        put("pkgName", "com.huawei.devicegroupmanage")
                        put("serviceType", GROUP_ID)
                        put("keyLength", 0x20)
                    }
                },
            isDeviceLevel = operationCode == 2
        )
        val p1 = hiChainPayload(step1)
        val randPeer = p1.getString("isoSalt").hexToBytes()
        val authIdPeer = p1.getString("peerAuthId").hexToBytes()
        val peerToken = p1.getString("token").hexToBytes()

        val pskKey = if (operationCode == 1) {
            val pin = session.pinCode ?: throw IOException("PinCode belum ada untuk HiChain auth")
            HuaweiCrypto.sha256(pin.toHex().toByteArray(Charsets.UTF_8))
        } else {
            prefs.secretKey(dev.address)
                ?: throw IOException("Auth token tersimpan hilang untuk HiChain bind")
        }
        val psk = HuaweiCrypto.hmacSha256(pskKey, seed)
        val tokenCheck = HuaweiCrypto.hmacSha256(
            psk, randPeer + randSelf + authIdSelf + authIdPeer
        )
        if (!tokenCheck.contentEquals(peerToken)) {
            val msg = "Token HiChain langkah 1 tidak cocok — jam mungkin terikat " +
                "akun lain. Periksa account ID / putuskan Huawei Health, " +
                "atau reset pairing."
            if (operationCode == 2) throw HiChainRejectedKeyException(msg)
            throw IOException(msg)
        }
        log("HiChain op=$operationCode langkah 1 OK")

        // Langkah 2
        val selfToken = HuaweiCrypto.hmacSha256(
            psk, randSelf + randPeer + authIdPeer + authIdSelf
        )
        val step2 = hiChainRequest(
            operationCode, requestId, messageId = 2,
            payload = JSONObject()
                .put("peerAuthId", authIdSelf.toHex())
                .put("token", selfToken.toHex()),
            isDeviceLevel = operationCode == 2
        )
        val p2 = hiChainPayload(step2)
        val returnCodeMac = p2.getString("returnCodeMac").hexToBytes()
        val returnCheck = HuaweiCrypto.hmacSha256(psk, byteArrayOf(0, 0, 0, 0))
        if (!returnCheck.contentEquals(returnCodeMac)) {
            val msg = "returnCodeMac HiChain langkah 2 tidak cocok"
            if (operationCode == 2) throw HiChainRejectedKeyException(msg)
            throw IOException(msg)
        }
        log("HiChain op=$operationCode langkah 2 OK")

        val salt = randSelf + randPeer
        val sessionKey = HuaweiCrypto.hkdfSha256(
            psk, salt, "hichain_iso_session_key".toByteArray(Charsets.UTF_8), 32
        )

        // Langkah 3 hanya auth: kirim challenge terenkripsi, terima authToken.
        if (operationCode == 1) {
            val nonce = randomBytes(12)
            val challenge = randomBytes(16)
            val encData = HuaweiCrypto.aesEncrypt(
                true, challenge, sessionKey, nonce,
                "hichain_iso_exchange".toByteArray(Charsets.UTF_8)
            )
            val step3 = hiChainRequest(
                operationCode, requestId, messageId = 3,
                payload = JSONObject()
                    .put("nonce", nonce.toHex())
                    .put("encData", encData.toHex()),
                isDeviceLevel = false
            )
            val p3 = hiChainPayload(step3)
            val authToken = HuaweiCrypto.aesDecrypt(
                true,
                p3.getString("encAuthToken").hexToBytes(),
                sessionKey,
                p3.getString("nonce").hexToBytes(),
                challenge
            )
            prefs.setSecretKey(dev.address, authToken)
            log("HiChain auth selesai, authToken disimpan (${authToken.size} byte)")
        }

        // Langkah 4: encResult. messageId mengikuti langkah asal:
        // auth=4, bind=3 (langkah 3 dilewati) sebelum flag 0x10 ditambah.
        val nonce4 = randomBytes(12)
        val encResult = HuaweiCrypto.aesEncrypt(
            true, byteArrayOf(0, 0, 0, 0), sessionKey, nonce4,
            "hichain_iso_result".toByteArray(Charsets.UTF_8)
        )
        val step4 = hiChainRequest(
            operationCode, requestId,
            messageId = if (operationCode == 1) 4 else 3,
            payload = JSONObject()
                .put("nonce", nonce4.toHex())
                .put("encResult", encResult.toHex())
                .put("operationCode", operationCode),
            isDeviceLevel = false,
            timeoutMs = 30_000
        )
        // Balasan langkah 4 bertipe bukan JSON (tag 0x04 != 0); cukup
        // pastikan tidak ada errorCode.
        step4.tlv.string(0x01)?.let { raw ->
            runCatching {
                val err = JSONObject(raw).optJSONObject("payload")?.optInt("errorCode", 0) ?: 0
                if (err != 0) throw IOException("HiChain langkah 4 errorCode=$err")
            }
        }
        log("HiChain op=$operationCode langkah 4 OK")

        if (operationCode == 2) {
            val returnKey = HuaweiCrypto.hkdfSha256(
                sessionKey, salt, "hichain_return_key".toByteArray(Charsets.UTF_8), 32
            )
            session.secretKey = returnKey
            log("Kunci sesi HiChain aktif (${returnKey.size} byte)")
        }
    }

    private suspend fun hiChainRequest(
        operationCode: Int,
        requestId: Long,
        messageId: Int,
        payload: JSONObject,
        isDeviceLevel: Boolean,
        timeoutMs: Long = 30_000
    ): HuaweiPacket {
        val version = JSONObject()
            .put("minVersion", "1.0.0")
            .put("currentVersion", "2.0.16")
        payload.put("version", version)
        val value = JSONObject()
            .put("authForm", 0)
            .put("payload", payload)
            .put("groupAndModuleVersion", "2.0.1")
            .put("message", if (operationCode == 2) messageId or 0x10 else messageId)
        if (isDeviceLevel) value.put("isDeviceLevel", false)
        if (operationCode == 1) {
            value
                .put("requestId", requestId.toString())
                .put("groupId", GROUP_ID)
                .put("groupName", "health_group_name")
                .put("groupOp", 2)
                .put("groupType", 256)
                .put("peerDeviceId", prefs.androidId)
                .put("connDeviceId", prefs.androidId)
                .put("appId", "com.huawei.health")
                .put("ownerName", "")
        }
        val tlv = Tlv()
            .putString(0x01, value.toString())
            .put(0x02, operationCode)
            .put(0x03, i64beBytes(requestId))
        val expectProofStep = when {
            !(operationCode == 1 && messageId == 4) && !(operationCode == 2 && messageId == 3) -> messageId
            else -> null
        }
        return request(
            0x01, 0x28, tlv,
            encrypted = false,
            timeoutMs = timeoutMs,
            accept = { pkt -> hiChainAcceptsPacket(pkt.tlv, expectProofStep) }
        )
    }

    private fun hiChainPayload(resp: HuaweiPacket): JSONObject {
        val raw = resp.tlv.string(0x01)
            ?: throw IOException("Balasan HiChain tanpa JSON tag 0x01")
        val obj = JSONObject(raw)
        val payload = obj.optJSONObject("payload") ?: obj
        for (source in listOf(obj, payload)) {
            if (source.has("groupErrorMsg")) {
                val groupCode = source.opt("groupErrorMsg")?.toString().orEmpty()
                if (groupCode.isNotEmpty() && groupCode != "0") {
                    throw HiChainRejectedKeyException("HiChain groupErrorMsg=$groupCode")
                }
            }
            val errCode = source.opt("errorCode")?.toString().orEmpty()
            if (errCode.isNotEmpty() && errCode != "0") {
                throw IOException("HiChain errorCode=$errCode")
            }
        }
        return payload
    }

    // ------------------------------------------------------------ inisialisasi

    private suspend fun initialize(dev: BluetoothDevice) {
        // ProductInfo
        val productTags = listOf(0x01, 0x02, 0x07, 0x09, 0x0A, 0x11, 0x12, 0x16, 0x1A, 0x1D, 0x1E, 0x1F, 0x20, 0x21, 0x22, 0x23)
        val productTlv = Tlv().apply { productTags.forEach { put(it) } }
        optionalRequest("ProductInfo", 0x01, 0x07, productTlv)?.let { resp ->
            val model = resp.tlv.string(0x0A)?.trim()
            val fw = resp.tlv.string(0x07)
            log("ProductInfo: model=$model firmware=$fw")
        }

        // SetTime: tag01 epoch detik, tag02 offset zona (jam+menit terkemas)
        optionalRequest("SetTime", 0x01, 0x05, setTimeTlv())

        // BatteryLevel
        optionalRequest("BatteryLevel", 0x01, 0x08, Tlv().put(0x01))?.let { resp ->
            resp.tlv.byte(0x01)?.let { log("Baterai jam: $it%") }
        }

        // SupportedServices -> SupportedCommands (capability). Seperti
        // setup HuaFace Studio, kegagalan di sini tidak fatal: bila bitmap
        // tidak terbaca, tetap coba ExtendedAccount + ENABLE_CAMERA.
        val capabilityOk = runCatching {
            requestSupportedServices()
            requestSupportedCommands()
        }.onFailure {
            log("Capability gagal dibaca (${it.message}); tetap mencoba akun + kamera")
        }.isSuccess
        log(
            "Capability: kamera 0x01/0x29=${supportsCommand(0x01, 0x29)}, " +
                "akun 0x1A/0x05=${supportsCommand(0x1A, 0x05)}/0x06=${supportsCommand(0x1A, 0x06)}"
        )

        if (supportsCommand(0x01, 0x37)) {
            optionalRequest("ExpandCapability", 0x01, 0x37, Tlv().put(0x01))?.let { resp ->
                expandCapabilities = resp.tlv.bytes(0x01) ?: ByteArray(0)
                log("ExpandCapability: ${expandCapabilities.size} byte")
            }
        }

        // ExtendedAccount (account ID) — syarat capability 0x1A/0x05 dan 0x06,
        // atau tetap dicoba bila capability tidak terbaca.
        if (!capabilityOk || (supportsCommand(0x1A, 0x05) && supportsCommand(0x1A, 0x06))) {
            val account = normalizeAccountId(prefs.accountId)
            val tlv = Tlv()
            if (account != null) tlv.putString(0x01, account) else tlv.put(0x01, 0)
            if (supportsExpand(0xAC)) tlv.put(0x03, 1)
            optionalRequest("ExtendedAccount", 0x1A, 0x05, tlv)
            log(
                if (account != null) "ExtendedAccount terkirim (account ID ${account.length} digit)"
                else "ExtendedAccount terkirim tanpa account ID (kosong 0x00)"
            )
        } else {
            log("Jam tidak mendukung ExtendedAccount (0x1A/0x05+0x06), dilewati")
        }

        if (supportsCommand(0x01, 0x31)) {
            val tlv = Tlv().apply { (1..6).forEach { put(it) } }
            optionalRequest("SettingRelated", 0x01, 0x31, tlv)
        }
        if (supportsCommand(0x01, 0x30)) {
            optionalRequest("AcceptAgreements", 0x01, 0x30, acceptAgreementsTlv())
        }
        if (supportsCommand(0x01, 0x35)) {
            optionalRequest("ConnectStatus", 0x01, 0x35, Tlv().put(0x01, 1))
        }
        if (supportsExpand(109)) {
            // Jam tidak membalas SetUpDeviceStatus; kirim tanpa menunggu lama.
            val tlv = Tlv()
                .put(0x01, 1)
                .putString(0x02, dev.name ?: "Huawei")
                .put(0x03, 0)
            runCatching { send(0x01, 0x3E, tlv) }
                .onFailure { log("SetUpDeviceStatus gagal kirim: ${it.message}") }
            delay(100)
            optionalRequest("WearStatus", 0x01, 0x3D, Tlv().put(0x01))
        }

        cameraSupported = supportsCommand(0x01, 0x29) || !capabilityOk
        if (cameraSupported) {
            sendCameraSetup(0) // ENABLE_CAMERA
            log("ENABLE_CAMERA terkirim — buka Remote Shutter di jam")
        }
    }

    private fun setTimeTlv(): Tlv {
        val now = Calendar.getInstance()
        val zoneOffsetSec = (now.get(Calendar.ZONE_OFFSET) + now.get(Calendar.DST_OFFSET)) / 1000
        val hourByte = if (zoneOffsetSec < 0) -zoneOffsetSec / 3600 + 128 else zoneOffsetSec / 3600
        val minuteByte = kotlin.math.abs(zoneOffsetSec) / 60 % 60
        val epoch = (now.timeInMillis / 1000).toInt()
        // tag02 = short big-endian dari dua byte offset di atas
        return Tlv()
            .putInt(0x01, epoch)
            .putShort(0x02, ((hourByte and 0xFF) shl 8) or (minuteByte and 0xFF))
    }

    private fun acceptAgreementsTlv(): Tlv {
        val timestamp = (System.currentTimeMillis() / 1000).toInt()
        fun agreement(name: String) = Tlv()
            .putString(0x03, name)
            .putInt(0x04, 1)
            .putString(0x05, "20230508-20230508-0-0")
            .putInt(0x06, timestamp)
        val list = Tlv()
            .putObject(0x82, agreement("software_update_service_statement"))
            .putObject(0x82, agreement("device_information_management"))
            .putObject(0x82, agreement("user_license_agreement"))
        return Tlv().putObject(0x81, list)
    }

    private suspend fun requestSupportedServices() {
        val resp = request(
            0x01, 0x02,
            Tlv().put(0x01, KNOWN_SERVICES.map { it.toByte() }.toByteArray())
        )
        val bitmap = resp.tlv.bytes(0x02)
            ?: throw IOException("SupportedServices tanpa bitmap tag 0x02")
        supportedServices = KNOWN_SERVICES.filterIndexed { i, _ ->
            i < bitmap.size && bitmap[i].toInt() == 1
        }.toSet()
        log("SupportedServices aktif: ${supportedServices.sorted().joinToString { "0x${it.toString(16)}" }}")
    }

    private suspend fun requestSupportedCommands() {
        val remaining = supportedServices
            .filter { COMMANDS_PER_SERVICE.containsKey(it) }
            .sorted()
            .toMutableList()
        val result = mutableMapOf<Int, Set<Int>>()
        // Batas ukuran satu request (command ini tidak mendukung slicing):
        // sliceSize dikurangi header/footer/enkripsi, disejajarkan 16 byte.
        var maxSize = session.sliceSize - 32
        maxSize = maxOf(16, maxSize - (maxSize % 16) - 4)
        while (remaining.isNotEmpty()) {
            val inner = Tlv()
            var used = 0
            val batch = mutableListOf<Int>()
            while (remaining.isNotEmpty()) {
                val service = remaining.first()
                val commands = COMMANDS_PER_SERVICE[service] ?: break
                // Entri: tag02 (3 byte) + tag03 (2 byte + daftar command)
                if (used + commands.size + 5 > maxSize && batch.isNotEmpty()) break
                remaining.removeAt(0)
                batch.add(service)
                inner.put(0x02, service)
                    .put(0x03, commands.map { it.toByte() }.toByteArray())
                used += commands.size + 5
            }
            val resp = request(0x01, 0x03, Tlv().putObject(0x81, inner))
            val container = resp.tlv.obj(0x81)
                ?: throw IOException("SupportedCommands tanpa kontainer 0x81")
            var currentService: Int? = null
            for (entry in container.entries) {
                when (entry.tag) {
                    0x02 -> currentService = entry.value.firstOrNull()?.let { it.toInt() and 0xFF }
                    0x04 -> {
                        val service = currentService ?: continue
                        val known = COMMANDS_PER_SERVICE[service] ?: continue
                        result[service] = known.filterIndexed { i, _ ->
                            i < entry.value.size && entry.value[i].toInt() == 1
                        }.toSet()
                    }
                }
            }
        }
        commandsPerService = result
    }

    // ---------------------------------------------------------------- kamera

    private fun handleCameraPacket(packet: HuaweiPacket) {
        val value = packet.tlv.byte(0x01)
        val event = when (value) {
            1 -> RemoteEvent.OPEN_CAMERA
            2 -> RemoteEvent.TAKE_PICTURE
            3 -> RemoteEvent.CLOSE_CAMERA
            else -> {
                log("Event kamera tidak dikenal: $value")
                return
            }
        }
        log("Event jam: $event")
        // ACK 0x01/0x29 tag 0x7F=0x186A0 (jam menunggu ACK ini).
        scope.launch {
            runCatching { send(0x01, 0x29, Tlv().putInt(0x7F, 0x186A0), encrypted = true) }
        }
        when (event) {
            RemoteEvent.OPEN_CAMERA -> {
                cameraStartedJob?.cancel()
                cameraStartedJob = scope.launch {
                    delay(3_000) // jeda yang dibutuhkan jam
                    runCatching { sendCameraSetup(1) } // CAMERA_STARTED
                        .onFailure { log("CAMERA_STARTED gagal: ${it.message}") }
                }
            }
            RemoteEvent.CLOSE_CAMERA -> {
                cameraStartedJob?.cancel()
                scope.launch {
                    runCatching { sendCameraSetup(2) } // CAMERA_STOPPED
                        .onFailure { log("CAMERA_STOPPED gagal: ${it.message}") }
                }
            }
            RemoteEvent.TAKE_PICTURE -> Unit
        }
        onCameraEvent(event)
    }

    /** Setup kamera 0x01/0x2A: 0=ENABLE, 1=STARTED, 2=STOPPED (terenkripsi). */
    private suspend fun sendCameraSetup(value: Int) {
        send(0x01, 0x2A, Tlv().put(0x01, value), encrypted = true)
    }

    companion object {
        private const val GROUP_ID =
            "7B0BC0CBCE474F6C238D9661C63400B797B166EA7849B3A370FC73A9A236E989"

        private val HICHAIN_PROOF_KEYS = listOf("isoSalt", "returnCodeMac", "encAuthToken")

        /**
         * Hanya tag 0x7F satu byte yang boleh menimpa authType;
         * result code multi-byte seperti 100000 (00 01 86 A0) bukan authType.
         */
        internal fun parseSecurityNegotiationAuthType(tlv: Tlv): Int {
            var authType = -1
            var pw = -1
            tlv.byte(0x01)?.let {
                if (it == 1) authType = 0x186A0
                if (it == 4) pw = 4
            }
            tlv.byte(0x02)?.let {
                authType = it
                if (pw != -1) authType = authType xor pw
            }
            val resultTag = tlv.bytes(0x7F)
            if (resultTag != null && resultTag.size == 1) {
                authType = resultTag[0].toInt() and 0xFF
            }
            return authType
        }

        /**
         * Filter balasan HiChain berdasarkan proof key (isoSalt=1,
         * returnCodeMac=2, encAuthToken=3), selaras dengan HuaFace.
         * Error eksplisit (groupErrorMsg / errorCode / 0x7F gagal)
         * selalu langsung diteruskan.
         */
        internal fun hiChainAcceptsPacket(tlv: Tlv, expectedStep: Int?): Boolean {
            val code = tlv.asInt(0x7F)
            if (code != null && code != 0 && code != 100000) return true
            val typeTag = tlv.byte(0x04)
            val raw = tlv.bytes(0x01)
            if (raw == null || raw.isEmpty()) {
                return expectedStep == null && typeTag != null && typeTag != 0
            }
            val text = String(raw, Charsets.UTF_8).trim { it <= ' ' || it == '\u0000' }
            val obj = runCatching { JSONObject(text) }.getOrNull() ?: return expectedStep == null && typeTag != null && typeTag != 0
            val payload = obj.optJSONObject("payload") ?: obj
            for (source in listOf(obj, payload)) {
                val groupCode = source.opt("groupErrorMsg")?.toString().orEmpty()
                if (groupCode.isNotEmpty() && groupCode != "0") return true
                val errCode = source.opt("errorCode")?.toString().orEmpty()
                if (errCode.isNotEmpty() && errCode != "0") return true
            }
            val proofSource = when {
                HICHAIN_PROOF_KEYS.any { payload.has(it) } -> payload
                HICHAIN_PROOF_KEYS.any { obj.has(it) } -> obj
                else -> payload
            }
            val proofStep = when {
                proofSource.has("isoSalt") -> 1
                proofSource.has("returnCodeMac") -> 2
                proofSource.has("encAuthToken") -> 3
                else -> null
            }
            return if (expectedStep != null) {
                proofStep == expectedStep
            } else {
                proofStep == null && typeTag != null && typeTag != 0
            }
        }

        private val KNOWN_SERVICES = listOf(
            0x01, 0x02, 0x03, 0x04, 0x05, 0x06, 0x07, 0x08, 0x09, 0x0A,
            0x0B, 0x0C, 0x0D, 0x0E, 0x0F, 0x10, 0x11, 0x12, 0x13, 0x14,
            0x15, 0x16, 0x17, 0x18, 0x19, 0x1A, 0x1B, 0x1D, 0x20,
            0x22, 0x23, 0x24, 0x25, 0x26, 0x27, 0x2A, 0x2B, 0x2D, 0x2E,
            0x30, 0x32, 0x33, 0x34, 0x35
        )

        /** Daftar command yang ditanyakan per service (fakta protokol). */
        private val COMMANDS_PER_SERVICE: Map<Int, List<Int>> = mapOf(
            0x01 to listOf(0x04, 0x07, 0x08, 0x09, 0x0A, 0x0D, 0x0E, 0x10, 0x11, 0x12, 0x13, 0x14, 0x1B, 0x1A, 0x1D, 0x21, 0x22, 0x23, 0x24, 0x29, 0x2A, 0x2B, 0x32, 0x2E, 0x31, 0x30, 0x35, 0x36, 0x37, 0x2F),
            0x02 to listOf(0x01, 0x04, 0x05, 0x06, 0x07, 0x08),
            0x03 to listOf(0x01, 0x03, 0x04),
            0x04 to listOf(0x01),
            0x05 to listOf(0x01),
            0x06 to listOf(0x01),
            0x07 to listOf(0x01, 0x03, 0x05, 0x07, 0x08, 0x09, 0x0A, 0x0E, 0x10, 0x13, 0x16, 0x15, 0x17, 0x18, 0x1B, 0x1C, 0x1D, 0x1E, 0x21, 0x22, 0x23, 0x24, 0x25, 0x28, 0x29, 0x06, 0x1F),
            0x08 to listOf(0x01, 0x02, 0x03),
            0x09 to listOf(0x01, 0x0B, 0x0C, 0x0D, 0x0E, 0x0F),
            0x0A to listOf(0x01, 0x09, 0x0A),
            0x0B to listOf(0x01, 0x03),
            0x0C to listOf(0x01),
            0x0D to listOf(0x01),
            0x0F to listOf(0x01, 0x03, 0x05, 0x06, 0x07, 0x08, 0x0A, 0x0B, 0x0C),
            0x10 to listOf(0x01),
            0x11 to listOf(0x01),
            0x12 to listOf(0x01),
            0x13 to listOf(0x01),
            0x14 to listOf(0x01),
            0x15 to listOf(0x01),
            0x16 to listOf(0x01, 0x03, 0x07),
            0x17 to listOf(0x01, 0x04, 0x06, 0x07, 0x0B, 0x0C, 0x10, 0x12, 0x15, 0x17),
            0x18 to listOf(0x01, 0x02, 0x04, 0x05, 0x06, 0x09),
            0x19 to listOf(0x01, 0x04),
            0x1A to listOf(0x01, 0x03, 0x07, 0x05, 0x06),
            0x1B to listOf(0x01, 0x0F, 0x19, 0x1A),
            0x1D to listOf(0x01, 0x02, 0x03, 0x04, 0x05, 0x06, 0x07, 0x08, 0x09, 0x0A),
            0x20 to listOf(0x01, 0x02, 0x03, 0x04, 0x09, 0x0A),
            0x22 to listOf(0x01),
            0x23 to listOf(0x02, 0x0B),
            0x24 to listOf(0x01, 0x02, 0x03, 0x04, 0x05, 0x06, 0x07, 0x08, 0x09, 0x0A, 0x0B, 0x0C),
            0x25 to listOf(0x02, 0x04, 0x0E),
            0x26 to listOf(0x02, 0x03),
            0x27 to listOf(0x01, 0x0E),
            0x2A to listOf(0x01, 0x06),
            0x2B to listOf(0x12),
            0x2D to listOf(0x01),
            0x2E to listOf(0x01, 0x02, 0x03),
            0x30 to listOf(0x01),
            0x32 to listOf(0x01),
            0x33 to listOf(0x01, 0x02),
            0x34 to listOf(0x01),
            0x35 to listOf(0x03, 0x04)
        )
    }
}
