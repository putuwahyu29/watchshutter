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
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.io.IOException
import java.util.UUID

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
        // Pola HuaFace Studio yang terbukti: coba socket secure dulu, lalu
        // insecure, masing-masing timeout 7 detik (connect RFCOMM bisa
        // menggantung lama bila Huawei Health masih memegang jam).
        val modes: List<Pair<String, () -> BluetoothSocket>> = listOf(
            "secure" to { device.createRfcommSocketToServiceRecord(sdp) },
            "insecure" to { device.createInsecureRfcommSocketToServiceRecord(sdp) }
        )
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
                withTimeoutOrNull(7_000) { connected.await() }
                    ?: throw IOException("Timeout RFCOMM $label (7 detik)")
                if (!s.isConnected) throw IOException("RFCOMM $label tidak terhubung")
                Thread({ readLoop(s) }, "huawei-rfcomm-read").apply { isDaemon = true }.start()
                return
            } catch (e: Exception) {
                lastError = e
                runCatching { s.close() }
                socket = null
            }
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
    private val device: BluetoothDevice
) : HuaweiTransport {
    override val name = "BLE (FE86)"
    override var onData: ((ByteArray) -> Unit)? = null
    override var onDisconnected: ((String) -> Unit)? = null

    private var gatt: BluetoothGatt? = null
    private var writeChar: BluetoothGattCharacteristic? = null
    @Volatile private var closed = false
    @Volatile override var negotiatedMtu: Int = 23
        private set
    private val writeMutex = Mutex()

    private var connectDeferred: CompletableDeferred<Unit>? = null
    private var mtuDeferred: CompletableDeferred<Unit>? = null
    private var writeDeferred: CompletableDeferred<Unit>? = null

    private val callback = object : BluetoothGattCallback() {
        override fun onConnectionStateChange(g: BluetoothGatt, status: Int, newState: Int) {
            if (g !== this@BleTransport.gatt) {
                if (newState == BluetoothProfile.STATE_DISCONNECTED) {
                    runCatching { g.close() }
                }
                return
            }
            when (newState) {
                BluetoothProfile.STATE_CONNECTED -> {
                    // Pola HuaFace: minta MTU 517 SEBELUM discoverServices.
                    if (mtuDeferred == null || mtuDeferred?.isCompleted == true) {
                        mtuDeferred = CompletableDeferred()
                    }
                    if (!g.requestMtu(517)) {
                        mtuDeferred?.complete(Unit)
                        if (!g.discoverServices()) {
                            connectDeferred?.completeExceptionally(
                                IOException("discoverServices gagal (status $status)")
                            )
                        }
                    }
                }
                BluetoothProfile.STATE_DISCONNECTED -> {
                    val friendly = when (status) {
                        147 -> "Timeout koneksi BLE (147). Paksa Berhenti Huawei Health, " +
                            "matikan-nyalakan Bluetooth, dekatkan jam & nyalakan layarnya."
                        133 -> "Gagal terhubung BLE (133). Paksa Berhenti Huawei Health, " +
                            "matikan-nyalakan Bluetooth, lalu coba lagi."
                        8 -> "Koneksi BLE timeout (8). Dekatkan jam ke HP lalu coba lagi."
                        19 -> "Jam menolak/memutus koneksi BLE (19). Pastikan Huawei " +
                            "Health sudah di-Paksa Berhenti."
                        else -> "BLE putus (status $status)"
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
            if (g !== this@BleTransport.gatt) return
            val huaweiService = g.getService(HuaweiUuids.BLE_SERVICE)
            val service = huaweiService ?: g.getService(HuaweiUuids.HONOR_SERVICE)
            val isHonor = service != null && huaweiService == null
            val write = service?.getCharacteristic(
                if (isHonor) HuaweiUuids.HONOR_WRITE else HuaweiUuids.BLE_WRITE
            )
            val read = service?.getCharacteristic(
                if (isHonor) HuaweiUuids.HONOR_READ else HuaweiUuids.BLE_READ
            )
            if (status != BluetoothGatt.GATT_SUCCESS || write == null || read == null) {
                connectDeferred?.completeExceptionally(
                    IOException("Service FE86 tidak ditemukan (status $status)")
                )
                return
            }
            writeChar = write
            g.setCharacteristicNotification(read, true)
            val cccd = read.getDescriptor(HuaweiUuids.CCCD)
            if (cccd == null) {
                finishConnect(g)
                return
            }
            val started = if (Build.VERSION.SDK_INT >= 33) {
                g.writeDescriptor(
                    cccd, BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE
                ) == BluetoothStatusCodes.SUCCESS
            } else {
                @Suppress("DEPRECATION")
                cccd.value = BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE
                @Suppress("DEPRECATION")
                g.writeDescriptor(cccd)
            }
            if (!started) {
                connectDeferred?.completeExceptionally(
                    IOException("Gagal mengaktifkan notifikasi FE02")
                )
            }
        }

        override fun onDescriptorWrite(
            g: BluetoothGatt,
            descriptor: BluetoothGattDescriptor,
            status: Int
        ) {
            if (g !== this@BleTransport.gatt) return
            if (status == BluetoothGatt.GATT_SUCCESS) {
                finishConnect(g)
            } else {
                connectDeferred?.completeExceptionally(
                    IOException("Aktivasi notifikasi FE02 gagal (status $status)")
                )
            }
        }

        private fun finishConnect(g: BluetoothGatt) {
            connectDeferred?.complete(Unit)
        }

        override fun onMtuChanged(g: BluetoothGatt, mtu: Int, status: Int) {
            if (g !== this@BleTransport.gatt) return
            if (status == BluetoothGatt.GATT_SUCCESS && mtu >= 23) {
                negotiatedMtu = mtu
            } else {
                negotiatedMtu = 23
            }
            mtuDeferred?.complete(Unit)
            // MTU sudah dinegosiasikan; baru discover service (pola HuaFace).
            if (connectDeferred?.isCompleted == false && writeChar == null) {
                if (!g.discoverServices()) {
                    connectDeferred?.completeExceptionally(
                        IOException("discoverServices gagal setelah MTU $mtu")
                    )
                }
            }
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
        val mtuWaiter = CompletableDeferred<Unit>()
        connectDeferred = deferred
        mtuDeferred = mtuWaiter
        gatt = device.connectGatt(
            context, false, callback,
            BluetoothDevice.TRANSPORT_LE, BluetoothDevice.PHY_LE_1M_MASK
        ) ?: throw IOException("connectGatt mengembalikan null")
        val connected = withTimeoutOrNull(30_000) {
            // Tunggu MTU maksimal 10 detik (termasuk waktu connect GATT);
            // bila callback onMtuChanged tidak datang, panggil discoverServices.
            withTimeoutOrNull(10_000) { mtuWaiter.await() }
            if (!deferred.isCompleted && writeChar == null) {
                gatt?.let { g ->
                    if (!g.discoverServices()) {
                        deferred.completeExceptionally(IOException("discoverServices gagal"))
                    }
                }
            }
            deferred.await()
        }
        connected ?: throw IOException("Timeout connect BLE / aktifkan notify FE02")
    }

    override suspend fun write(data: ByteArray) {
        writeMutex.withLock {
            val g = gatt ?: throw IOException("GATT belum terhubung")
            val ch = writeChar ?: throw IOException("Karakteristik FE01 tidak ada")
            val maxChunk = minOf(maxOf(20, negotiatedMtu - 3), 512)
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
        val err = IOException("Koneksi BLE ditutup")
        connectDeferred?.completeExceptionally(err)
        mtuDeferred?.complete(Unit)
        writeDeferred?.completeExceptionally(err)
        connectDeferred = null
        mtuDeferred = null
        writeDeferred = null
        runCatching { gatt?.disconnect() }
        runCatching { gatt?.close() }
        gatt = null
        writeChar = null
    }
}

fun bluetoothAdapter(context: Context) =
    (context.getSystemService(Context.BLUETOOTH_SERVICE) as? BluetoothManager)?.adapter
