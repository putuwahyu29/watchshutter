package id.wahyu.huaweishutter.watch

import android.annotation.SuppressLint
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothGatt
import android.bluetooth.BluetoothGattCallback
import android.bluetooth.BluetoothGattCharacteristic
import android.bluetooth.BluetoothGattDescriptor
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothProfile
import android.bluetooth.BluetoothSocket
import android.bluetooth.BluetoothStatusCodes
import android.content.Context
import android.os.Build
import android.os.Handler
import android.os.Looper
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
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.io.IOException
import java.util.UUID
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Transport byte mentah ke jam Huawei. Protokol paket di atasnya sama
 * untuk Bluetooth Classic (RFCOMM/SPP, jam GT/Watch/Fit generasi baru)
 * dan BLE (service FE86, band dan jam generasi awal).
 */
interface HuaweiTransport {
    val name: String
    val negotiatedMtu: Int get() = 517
    var onData: ((ByteArray) -> Unit)?
    var onDisconnected: ((String) -> Unit)?

    suspend fun connect()
    suspend fun write(data: ByteArray)
    fun close()
}

object HuaweiUuids {
    val SDP: UUID = UUID.fromString("82FF3820-8411-400C-B85A-55BDB32CF060")
    val BLE_SERVICE: UUID = UUID.fromString("0000FE86-0000-1000-8000-00805F9B34FB")
    val BLE_WRITE: UUID = UUID.fromString("0000FE01-0000-1000-8000-00805F9B34FB")
    val BLE_READ: UUID = UUID.fromString("0000FE02-0000-1000-8000-00805F9B34FB")
    // Honor memakai UUID sendiri (terbukti di aplikasi HuaFace Studio).
    val HONOR_SDP: UUID = UUID.fromString("C9770A18-4C3D-453A-8AAF-D7EC7BBD2785")
    val HONOR_SERVICE: UUID = UUID.fromString("c5f0ad48-cc27-48fd-9f67-8dc8e8f4a9cb")
    val HONOR_WRITE: UUID = UUID.fromString("2a5fc8bd-3de4-43cb-9449-354bcdeccc70")
    val HONOR_READ: UUID = UUID.fromString("a563d757-b216-48bc-8a0f-e8dde1f916aa")
    val CCCD: UUID = UUID.fromString("00002902-0000-1000-8000-00805F9B34FB")

    fun isHonor(device: BluetoothDevice): Boolean = try {
        (device.name ?: "").contains("HONOR", ignoreCase = true)
    } catch (_: SecurityException) {
        false
    }
}

/** Bluetooth Classic RFCOMM ke SDP UUID Huawei. Perlu bonding Android. */
@SuppressLint("MissingPermission")
class RfcommTransport(
    private val device: BluetoothDevice,
    /** Model gerbang v1.0.6: secure saja, satu stage 20 detik. */
    private val gated: Boolean = false,
    private val cancelDiscovery: () -> Unit
) : HuaweiTransport {
    override val name = "Bluetooth Classic (RFCOMM)"
    override var onData: ((ByteArray) -> Unit)? = null
    override var onDisconnected: ((String) -> Unit)? = null

    private var socket: BluetoothSocket? = null
    @Volatile private var closed = false
    private val writeMutex = Mutex()

    override suspend fun connect() {
        cancelDiscovery()
        val sdp = if (HuaweiUuids.isHonor(device)) HuaweiUuids.HONOR_SDP else HuaweiUuids.SDP
        // Jalur lama (model kompatibel): socket secure lalu insecure,
        // masing-masing timeout 7 detik. Model gerbang: secure saja,
        // satu stage 20 detik, tanpa insecure.
        val timeoutMs = if (gated) 20_000L else 7_000L
        val modes: List<Pair<String, () -> BluetoothSocket>> = if (gated) {
            listOf("secure" to { device.createRfcommSocketToServiceRecord(sdp) })
        } else {
            listOf(
                "secure" to { device.createRfcommSocketToServiceRecord(sdp) },
                "insecure" to { device.createInsecureRfcommSocketToServiceRecord(sdp) }
            )
        }
        var lastError: Exception? = null
        for ((label, factory) in modes) {
            val s = factory()
            socket = s
            try {
                val connected = CompletableDeferred<Unit>()
                Thread({
                    try {
                        s.connect()
                        connected.complete(Unit)
                    } catch (t: Throwable) {
                        connected.completeExceptionally(t)
                    }
                }, "huawei-rfcomm-connect-$label").apply { isDaemon = true }.start()
                withTimeoutOrNull(timeoutMs) { connected.await() }
                    ?: throw IOException("Timeout RFCOMM $label (${timeoutMs / 1000} detik)")
                if (!s.isConnected) throw IOException("RFCOMM $label tidak terhubung")
                Thread({ readLoop(s) }, "huawei-rfcomm-read").apply { isDaemon = true }.start()
                return
            } catch (e: Exception) {
                lastError = e
                runCatching { s.close() }
                socket = null
            }
        }
        if (gated) {
            throw IOException(
                "RFCOMM secure gagal: ${lastError?.message}. " +
                    GatedConnectionPolicy.UNPAIR_INSTRUCTION_ID
            )
        }
        throw IOException(
            "RFCOMM gagal (secure+insecure): ${lastError?.message}. " +
                "Pastikan Huawei Health di-Paksa Berhenti (jangan unpair), " +
                "lalu matikan-nyalakan Bluetooth."
        )
    }

    private fun readLoop(s: BluetoothSocket) {
        val buffer = ByteArray(1032)
        try {
            val input = s.inputStream
            while (!closed) {
                val read = input.read(buffer)
                if (read < 0) break
                if (read > 0) runCatching { onData?.invoke(buffer.copyOf(read)) }
            }
            if (!closed) onDisconnected?.invoke("Koneksi RFCOMM ditutup jam")
        } catch (e: Exception) {
            // Termasuk InterruptedException: thread baca tidak boleh
            // membunuh proses, cukup laporkan koneksi putus.
            if (!closed) runCatching {
                onDisconnected?.invoke("RFCOMM putus: ${e.message}")
            }
        }
    }

    override suspend fun write(data: ByteArray) {
        writeMutex.withLock {
            val s = socket ?: throw IOException("Socket RFCOMM belum terhubung")
            withContext(Dispatchers.IO) {
                s.outputStream.write(data)
                s.outputStream.flush()
            }
        }
    }

    override fun close() {
        closed = true
        runCatching { socket?.close() }
        socket = null
    }
}

/** BLE GATT service FE86: tulis ke FE01, notify dari FE02. */
@SuppressLint("MissingPermission")
class BleTransport(
    private val context: Context,
    private val device: BluetoothDevice,
    private val onLog: ((String) -> Unit)? = null,
    /** Model gerbang v1.0.6: direct connect dipotong, lalu autoConnect. */
    private val gated: Boolean = false,
    private val autoConnect: Boolean = false,
    /** Batas menunggu STATE_CONNECTED khusus gerbang (8 dtk direct, 20 dtk autoConnect). */
    private val gatedConnectTimeoutMs: Long? = null
) : HuaweiTransport {

    /** Batas payload write sesi gerbang: min(mtuLinkParams, mtuGatt-3, 512). */
    @Volatile var payloadLimitOverride: Int? = null
    override val name = "BLE (FE86)"
    override var onData: ((ByteArray) -> Unit)? = null
    override var onDisconnected: ((String) -> Unit)? = null

    private val transportScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val mainHandler = Handler(Looper.getMainLooper())
    private val discoveryStarted = AtomicBoolean(false)
    private val serviceRefreshTried = AtomicBoolean(false)

    private var gatt: BluetoothGatt? = null
    private var writeChar: BluetoothGattCharacteristic? = null
    private var notifyChar: BluetoothGattCharacteristic? = null
    @Volatile private var closed = false
    @Volatile private var channelReady = false
    @Volatile private var gattConnected = false
    @Volatile override var negotiatedMtu: Int = 23
        private set
    private var connectStartedAtMs: Long = 0L
    private val writeMutex = Mutex()

    private var connectDeferred: CompletableDeferred<Unit>? = null
    private var writeDeferred: CompletableDeferred<Unit>? = null
    private var mtuFallbackJob: Job? = null
    private var discoveryJob: Job? = null
    private var discoveryTimeoutJob: Job? = null
    private var cccdJob: Job? = null
    private var cccdTimeoutJob: Job? = null
    private var gatedConnectTimeoutJob: Job? = null

    private fun cancelStageJobs() {
        gatedConnectTimeoutJob?.cancel(); gatedConnectTimeoutJob = null
        mtuFallbackJob?.cancel(); mtuFallbackJob = null
        discoveryJob?.cancel(); discoveryJob = null
        discoveryTimeoutJob?.cancel(); discoveryTimeoutJob = null
        cccdJob?.cancel(); cccdJob = null
        cccdTimeoutJob?.cancel(); cccdTimeoutJob = null
    }

    private fun refreshGattCache(g: BluetoothGatt): Boolean = runCatching {
        g.javaClass.getMethod("refresh").invoke(g) as? Boolean ?: false
    }.getOrDefault(false)

    private fun startServiceDiscovery(g: BluetoothGatt, reason: String) {
        if (g !== this@BleTransport.gatt || closed || channelReady) return
        if (!discoveryStarted.compareAndSet(false, true)) {
            onLog?.invoke("Pencarian layanan sudah berjalan — abaikan pemicu ganda ($reason)")
            return
        }
        discoveryJob?.cancel()
        discoveryJob = transportScope.launch {
            delay(350L)
            if (g !== this@BleTransport.gatt || closed || channelReady) return@launch
            var started = runCatching { g.discoverServices() }.getOrElse {
                onLog?.invoke("discoverServices exception ($reason): ${it.message}")
                false
            }
            if (!started) {
                onLog?.invoke("discoverServices() false ($reason) — coba lagi dalam 600 ms")
                delay(600L)
                if (g !== this@BleTransport.gatt || closed || channelReady) return@launch
                started = runCatching { g.discoverServices() }.getOrDefault(false)
            }
            if (!started) {
                connectDeferred?.completeExceptionally(
                    IOException(
                        "discoverServices gagal 2x ($reason). Paksa Berhenti Huawei Health, " +
                            "matikan-nyalakan Bluetooth, lalu coba lagi. Tidak perlu Reset Kunci Pairing."
                    )
                )
                return@launch
            }
            onLog?.invoke("Mencari layanan GATT FE86 ($reason)…")
            discoveryTimeoutJob?.cancel()
            discoveryTimeoutJob = transportScope.launch {
                delay(12_000L)
                if (g === this@BleTransport.gatt && !closed && !channelReady && writeChar == null) {
                    connectDeferred?.completeExceptionally(
                        IOException(
                            "Timeout 12 dtk mencari layanan FE86 ($reason). Paksa Berhenti Huawei Health, " +
                                "matikan-nyalakan Bluetooth, lalu coba lagi. Tidak perlu Reset Kunci Pairing."
                        )
                    )
                }
            }
        }
    }

    private fun writeCccdDescriptor(
        g: BluetoothGatt,
        cccd: BluetoothGattDescriptor,
        isRetry: Boolean = false
    ) {
        if (g !== this@BleTransport.gatt || closed || channelReady) return
        val started = runCatching {
            if (Build.VERSION.SDK_INT >= 33) {
                g.writeDescriptor(
                    cccd, BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE
                ) == BluetoothStatusCodes.SUCCESS
            } else {
                @Suppress("DEPRECATION")
                cccd.value = BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE
                @Suppress("DEPRECATION")
                g.writeDescriptor(cccd)
            }
        }.getOrElse {
            onLog?.invoke("writeDescriptor(CCCD) exception: ${it.message}")
            false
        }
        if (!started) {
            if (!isRetry) {
                onLog?.invoke("writeDescriptor(CCCD) false — coba lagi dalam 300 ms")
                cccdJob?.cancel()
                cccdJob = transportScope.launch {
                    delay(300L)
                    writeCccdDescriptor(g, cccd, isRetry = true)
                }
            } else {
                connectDeferred?.completeExceptionally(
                    IOException(
                        "Gagal mengaktifkan notifikasi FE02 (writeDescriptor ditolak 2x). " +
                            "Paksa Berhenti Huawei Health, matikan-nyalakan Bluetooth. Tidak perlu Reset Kunci Pairing."
                    )
                )
            }
            return
        }
        cccdTimeoutJob?.cancel()
        cccdTimeoutJob = transportScope.launch {
            delay(8_000L)
            if (g === this@BleTransport.gatt && !closed && !channelReady) {
                connectDeferred?.completeExceptionally(
                    IOException(
                        "Timeout 8 dtk mengaktifkan notifikasi FE02 (CCCD). " +
                            "Pastikan Huawei Health di-Paksa Berhenti lalu coba lagi. Tidak perlu Reset Kunci Pairing."
                    )
                )
            }
        }
    }

    private val callback = object : BluetoothGattCallback() {
        override fun onConnectionStateChange(g: BluetoothGatt, status: Int, newState: Int) {
            if (g !== this@BleTransport.gatt) {
                if (newState == BluetoothProfile.STATE_DISCONNECTED) {
                    runCatching { g.close() }
                }
                return
            }
            val elapsed = if (connectStartedAtMs > 0L) System.currentTimeMillis() - connectStartedAtMs else -1L
            when (newState) {
                BluetoothProfile.STATE_CONNECTED -> {
                    gattConnected = true
                    cancelStageJobs()
                    discoveryStarted.set(false)
                    serviceRefreshTried.set(false)
                    onLog?.invoke("GATT terhubung (status=$status, ${elapsed}ms), meminta MTU 517…")
                    // Pola HuaFace: minta MTU 517 SEBELUM discoverServices;
                    // fallback 8 dtk bila callback onMtuChanged tidak datang.
                    val mtuOk = runCatching { g.requestMtu(517) }.getOrDefault(false)
                    if (!mtuOk) {
                        onLog?.invoke("requestMtu(517) ditolak — langsung discoverServices")
                        startServiceDiscovery(g, "mtu-rejected")
                    } else {
                        mtuFallbackJob = transportScope.launch {
                            delay(8_000L)
                            if (g === this@BleTransport.gatt && !closed && !discoveryStarted.get()) {
                                onLog?.invoke("Callback MTU tidak datang dalam 8 dtk — lanjut discoverServices")
                                startServiceDiscovery(g, "mtu-timeout")
                            }
                        }
                    }
                }
                BluetoothProfile.STATE_DISCONNECTED -> {
                    gattConnected = false
                    cancelStageJobs()
                    channelReady = false
                    val friendlyBase = when (status) {
                        147 -> "Timeout koneksi BLE (147, ${elapsed}ms). Tidak perlu Reset Kunci Pairing. " +
                            "Putus koneksi sementara di Bluetooth HP (tanpa unpair), Paksa Berhenti Huawei Health, " +
                            "matikan-nyalakan Bluetooth, dekatkan jam & nyalakan layarnya."
                        133 -> "Gagal terhubung BLE (133, ${elapsed}ms). Tidak perlu Reset Kunci Pairing. " +
                            "Paksa Berhenti Huawei Health, matikan-nyalakan Bluetooth, lalu coba lagi."
                        8 -> "Koneksi BLE timeout (8, ${elapsed}ms). Tidak perlu Reset Kunci Pairing. " +
                            "Dekatkan jam ke HP lalu coba lagi."
                        19 -> "Jam menolak/memutus koneksi BLE (19, ${elapsed}ms). Pastikan Huawei Health " +
                            "sudah di-Paksa Berhenti dan tidak terhubung ke HP lain."
                        else -> "BLE putus (status $status, ${elapsed}ms)"
                    }
                    val friendly = if (gated) {
                        "BLE putus (status $status, ${elapsed}ms). " +
                            GatedConnectionPolicy.UNPAIR_INSTRUCTION_ID
                    } else {
                        friendlyBase
                    }
                    val d = connectDeferred
                    if (d != null && !d.isCompleted) {
                        d.completeExceptionally(IOException(friendly))
                    } else if (!closed) {
                        onDisconnected?.invoke(friendly)
                    }
                }
            }
        }

        override fun onServicesDiscovered(g: BluetoothGatt, status: Int) {
            if (g !== this@BleTransport.gatt || closed || channelReady) return
            discoveryTimeoutJob?.cancel()
            discoveryTimeoutJob = null
            if (status != BluetoothGatt.GATT_SUCCESS) {
                connectDeferred?.completeExceptionally(
                    IOException(
                        "Pencarian layanan GATT gagal (status $status). Tidak perlu Reset Kunci Pairing. " +
                            "Paksa Berhenti Huawei Health, matikan-nyalakan Bluetooth."
                    )
                )
                return
            }
            val huaweiService = g.getService(HuaweiUuids.BLE_SERVICE)
            val service = huaweiService ?: g.getService(HuaweiUuids.HONOR_SERVICE)
            if (service == null) {
                val svcList = runCatching {
                    g.services.joinToString(",") { it.uuid.toString().take(8) }
                }.getOrDefault("?")
                if (serviceRefreshTried.compareAndSet(false, true)) {
                    val refreshed = refreshGattCache(g)
                    onLog?.invoke("FE86 tidak ada ([$svcList]). Refresh cache=$refreshed, coba ulang discoverServices")
                    discoveryStarted.set(false)
                    startServiceDiscovery(g, "missing-fe86-refresh")
                    return
                }
                connectDeferred?.completeExceptionally(
                    IOException(
                        "Service FE86 tidak ditemukan setelah refresh (ada: [$svcList]). " +
                            "Pastikan Huawei Health di-Paksa Berhenti. Tidak perlu Reset Kunci Pairing."
                    )
                )
                return
            }
            val isHonor = huaweiService == null
            val write = service.getCharacteristic(
                if (isHonor) HuaweiUuids.HONOR_WRITE else HuaweiUuids.BLE_WRITE
            )
            val read = service.getCharacteristic(
                if (isHonor) HuaweiUuids.HONOR_READ else HuaweiUuids.BLE_READ
            )
            if (write == null || read == null) {
                connectDeferred?.completeExceptionally(
                    IOException("Karakteristik FE01/FE02 tidak lengkap (status $status)")
                )
                return
            }
            writeChar = write
            notifyChar = read
            val notifyOk = runCatching { g.setCharacteristicNotification(read, true) }.getOrDefault(false)
            if (!notifyOk) {
                onLog?.invoke("Peringatan: setCharacteristicNotification(FE02) mengembalikan false")
            }
            val cccd = read.getDescriptor(HuaweiUuids.CCCD)
            if (cccd == null) {
                finishConnect()
                return
            }
            cccdJob?.cancel()
            cccdJob = transportScope.launch {
                // Jeda 200 ms agar stack OEM (Honor/EMUI/MIUI) stabil sebelum tulis CCCD.
                delay(200L)
                writeCccdDescriptor(g, cccd)
            }
        }

        override fun onDescriptorWrite(
            g: BluetoothGatt,
            descriptor: BluetoothGattDescriptor,
            status: Int
        ) {
            if (g !== this@BleTransport.gatt || closed) return
            cccdTimeoutJob?.cancel()
            cccdTimeoutJob = null
            if (descriptor.uuid == HuaweiUuids.CCCD && status == BluetoothGatt.GATT_SUCCESS) {
                finishConnect()
            } else {
                val hint = when (status) {
                    5, 15 -> " (izin/enkripsi GATT kurang)"
                    133 -> " (stack Bluetooth sibuk/error 133)"
                    else -> ""
                }
                connectDeferred?.completeExceptionally(
                    IOException(
                        "Aktivasi notifikasi FE02 gagal (status $status$hint). " +
                            "Paksa Berhenti Huawei Health, matikan-nyalakan Bluetooth. Tidak perlu Reset Kunci Pairing."
                    )
                )
            }
        }

        private fun finishConnect() {
            channelReady = true
            onLog?.invoke("Kanal BLE GATT siap (MTU=$negotiatedMtu)")
            connectDeferred?.complete(Unit)
        }

        override fun onMtuChanged(g: BluetoothGatt, mtu: Int, status: Int) {
            if (g !== this@BleTransport.gatt || closed) return
            mtuFallbackJob?.cancel()
            mtuFallbackJob = null
            negotiatedMtu = if (status == BluetoothGatt.GATT_SUCCESS && mtu >= 23) mtu else 23
            if (gated && (status != BluetoothGatt.GATT_SUCCESS || mtu < 23)) {
                onLog?.invoke(
                    "MTU gerbang tidak valid (status=$status, mtu=$mtu) — dipakai 23 byte, " +
                        "payload write dibatasi min(mtuLinkParams, mtuGatt-3, 512)"
                )
            }
            onLog?.invoke("MTU dinegosiasikan: $mtu byte (status=$status, dipakai=$negotiatedMtu)")
            startServiceDiscovery(g, "onMtuChanged")
        }

        override fun onCharacteristicWrite(
            g: BluetoothGatt,
            characteristic: BluetoothGattCharacteristic,
            status: Int
        ) {
            if (g !== this@BleTransport.gatt) return
            val d = writeDeferred
            if (status == BluetoothGatt.GATT_SUCCESS) d?.complete(Unit)
            else d?.completeExceptionally(IOException("Tulis BLE gagal (status $status)"))
        }

        @Deprecated("Deprecated in Java")
        override fun onCharacteristicChanged(
            g: BluetoothGatt,
            characteristic: BluetoothGattCharacteristic
        ) {
            if (g !== this@BleTransport.gatt) return
            @Suppress("DEPRECATION")
            characteristic.value?.let { onData?.invoke(it.copyOf()) }
        }

        override fun onCharacteristicChanged(
            g: BluetoothGatt,
            characteristic: BluetoothGattCharacteristic,
            value: ByteArray
        ) {
            if (g !== this@BleTransport.gatt) return
            onData?.invoke(value.copyOf())
        }
    }

    override suspend fun connect() {
        val deferred = CompletableDeferred<Unit>()
        connectDeferred = deferred
        connectStartedAtMs = System.currentTimeMillis()
        discoveryStarted.set(false)
        serviceRefreshTried.set(false)
        channelReady = false
        gattConnected = false
        // Selalu TRANSPORT_LE, tidak pernah TRANSPORT_AUTO.
        gatt = device.connectGatt(
            context, if (gated) autoConnect else false, callback,
            BluetoothDevice.TRANSPORT_LE, BluetoothDevice.PHY_LE_1M_MASK, mainHandler
        ) ?: throw IOException(
            "connectGatt mengembalikan null. Pastikan Bluetooth aktif lalu coba lagi. Tidak perlu Reset Kunci Pairing."
        )
        if (gated && gatedConnectTimeoutMs != null) {
            // Direct connect gerbang dipotong bila GATT belum tersambung
            // dalam batasnya; sesudah tersambung, timeout tahap
            // discovery/CCCD yang berlaku.
            gatedConnectTimeoutJob?.cancel()
            gatedConnectTimeoutJob = transportScope.launch {
                delay(gatedConnectTimeoutMs)
                if (!closed && !gattConnected && !deferred.isCompleted) {
                    onLog?.invoke(
                        "BLE gerbang tidak tersambung dalam ${gatedConnectTimeoutMs / 1000} dtk — memotong percobaan ini."
                    )
                    deferred.completeExceptionally(
                        IOException(
                            "Timeout connect BLE gerbang (${gatedConnectTimeoutMs / 1000} dtk). " +
                                GatedConnectionPolicy.UNPAIR_INSTRUCTION_ID
                        )
                    )
                    runCatching { gatt?.disconnect() }
                    runCatching { gatt?.close() }
                }
            }
        }
        val overallTimeoutMs = if (gated) 60_000L else 35_000L
        val connected = withTimeoutOrNull(overallTimeoutMs) {
            deferred.await()
        }
        gatedConnectTimeoutJob?.cancel()
        gatedConnectTimeoutJob = null
        if (connected == null && gated) {
            throw IOException(
                "Timeout connect BLE gerbang / aktifkan notify FE02. " +
                    GatedConnectionPolicy.UNPAIR_INSTRUCTION_ID
            )
        }
        connected ?: throw IOException(
            "Timeout connect BLE / aktifkan notify FE02 (35 dtk). " +
                "Paksa Berhenti Huawei Health, matikan-nyalakan Bluetooth, lalu coba lagi. Tidak perlu Reset Kunci Pairing."
        )
    }

    override suspend fun write(data: ByteArray) {
        writeMutex.withLock {
            val g = gatt ?: throw IOException("GATT belum terhubung")
            val ch = writeChar ?: throw IOException("Karakteristik FE01 tidak ada")
            val maxChunk = minOf(
                maxOf(20, negotiatedMtu - 3), 512,
                payloadLimitOverride ?: 512
            ).coerceAtLeast(20)
            var offset = 0
            while (offset < data.size) {
                val end = minOf(offset + maxChunk, data.size)
                val chunk = if (offset == 0 && end == data.size) data else data.copyOfRange(offset, end)
                val deferred = CompletableDeferred<Unit>()
                writeDeferred = deferred
                val started = try {
                    if (Build.VERSION.SDK_INT >= 33) {
                        g.writeCharacteristic(
                            ch, chunk, BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT
                        ) == BluetoothStatusCodes.SUCCESS
                    } else {
                        @Suppress("DEPRECATION")
                        ch.value = chunk
                        ch.writeType = BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT
                        @Suppress("DEPRECATION")
                        g.writeCharacteristic(ch)
                    }
                } catch (e: IllegalArgumentException) {
                    throw IOException(
                        "Frame BLE ditolak stack Android (${chunk.size}B, MTU=$negotiatedMtu): ${e.message}",
                        e
                    )
                }
                if (!started) throw IOException("writeCharacteristic ditolak Android")
                withTimeoutOrNull(10_000) { deferred.await() }
                    ?: throw IOException("Timeout tulis BLE")
                offset = end
            }
        }
    }

    override fun close() {
        closed = true
        channelReady = false
        gattConnected = false
        cancelStageJobs()
        transportScope.cancel()
        val err = IOException("Koneksi BLE ditutup")
        connectDeferred?.completeExceptionally(err)
        writeDeferred?.completeExceptionally(err)
        connectDeferred = null
        writeDeferred = null
        val oldGatt = gatt
        val oldNotify = notifyChar
        gatt = null
        writeChar = null
        notifyChar = null
        if (oldGatt != null && oldNotify != null) {
            runCatching { oldGatt.setCharacteristicNotification(oldNotify, false) }
        }
        runCatching { oldGatt?.disconnect() }
        runCatching { oldGatt?.close() }
    }
}

fun bluetoothAdapter(context: Context) =
    (context.getSystemService(Context.BLUETOOTH_SERVICE) as? BluetoothManager)?.adapter
