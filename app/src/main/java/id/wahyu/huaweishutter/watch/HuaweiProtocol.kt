package id.wahyu.huaweishutter.watch

import java.nio.ByteBuffer
import java.security.MessageDigest
import java.security.SecureRandom
import javax.crypto.Cipher
import javax.crypto.Mac
import javax.crypto.SecretKeyFactory
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.IvParameterSpec
import javax.crypto.spec.PBEKeySpec
import javax.crypto.spec.SecretKeySpec

/**
 * Implementasi clean-room protokol jam Huawei (paket 0x5A + TLV + CRC16,
 * enkripsi AES, digest autentikasi) berdasarkan fakta protokol yang
 * terdokumentasi di laporan riset proyek ini. Gadgetbridge, yang menjadi
 * referensi fakta interoperabilitasnya, berlisensi AGPL-3.0-or-later;
 * kode di sini ditulis ulang sendiri, bukan salinan kode Gadgetbridge.
 */

// ---------------------------------------------------------------- util byte

private val HEX = "0123456789ABCDEF".toCharArray()

fun ByteArray.toHex(): String {
    val out = CharArray(size * 2)
    for (i in indices) {
        val v = this[i].toInt() and 0xFF
        out[i * 2] = HEX[v ushr 4]
        out[i * 2 + 1] = HEX[v and 0x0F]
    }
    return String(out)
}

fun String.hexToBytes(): ByteArray {
    val s = if (length % 2 == 1) "0$this" else this
    return ByteArray(s.length / 2) { i ->
        ((Character.digit(s[i * 2], 16) shl 4) + Character.digit(s[i * 2 + 1], 16)).toByte()
    }
}

fun randomBytes(n: Int): ByteArray = ByteArray(n).also { SecureRandom().nextBytes(it) }

fun ByteArray.u8(offset: Int): Int = this[offset].toInt() and 0xFF
fun ByteArray.u16be(offset: Int): Int = (u8(offset) shl 8) or u8(offset + 1)
fun ByteArray.i32be(offset: Int): Int = ByteBuffer.wrap(this, offset, 4).int

fun u16beBytes(v: Int): ByteArray = byteArrayOf((v ushr 8).toByte(), v.toByte())
fun i32beBytes(v: Int): ByteArray = ByteBuffer.allocate(4).putInt(v).array()
fun i64beBytes(v: Long): ByteArray = ByteBuffer.allocate(8).putLong(v).array()

// --------------------------------------------------------------------- TLV

/** Satu entri TLV: tag 1 byte, panjang varint 7-bit big-endian, value. */
class TlvEntry(val tag: Int, val value: ByteArray) {
    fun serialize(): ByteArray {
        val len = encodeVarInt(value.size)
        val out = ByteArray(1 + len.size + value.size)
        out[0] = tag.toByte()
        len.copyInto(out, 1)
        value.copyInto(out, 1 + len.size)
        return out
    }
}

fun encodeVarInt(value: Int): ByteArray {
    var size = 1
    var v = value
    while (v ushr 7 != 0) { size++; v = v ushr 7 }
    val out = ByteArray(size)
    out[size - 1] = (value and 0x7F).toByte()
    v = value
    for (i in size - 2 downTo 0) {
        v = v ushr 7
        out[i] = ((v and 0x7F) or 0x80).toByte()
    }
    return out
}

/** Kembalikan (nilai, jumlah byte varint) atau null bila data belum lengkap. */
fun decodeVarInt(data: ByteArray, offset: Int): Pair<Int, Int>? {
    var result = 0
    var i = offset
    while (true) {
        if (i >= data.size) return null
        val b = data[i].toInt() and 0xFF
        result += (b and 0x7F)
        i++
        if (b and 0x80 == 0) break
        result = result shl 7
        if (i - offset > 5) return null
    }
    return result to (i - offset)
}

class Tlv {
    val entries = mutableListOf<TlvEntry>()

    fun put(tag: Int): Tlv = apply { entries.add(TlvEntry(tag, ByteArray(0))) }
    fun put(tag: Int, value: ByteArray?): Tlv = apply {
        if (value != null) entries.add(TlvEntry(tag, value))
    }
    fun put(tag: Int, value: Int): Tlv = put(tag, byteArrayOf(value.toByte()))
    fun putBool(tag: Int, value: Boolean): Tlv = put(tag, if (value) 1 else 0)
    fun putShort(tag: Int, value: Int): Tlv = put(tag, u16beBytes(value))
    fun putInt(tag: Int, value: Int): Tlv = put(tag, i32beBytes(value))
    fun putLong(tag: Int, value: Long): Tlv = put(tag, i64beBytes(value))
    fun putString(tag: Int, value: String): Tlv = put(tag, value.toByteArray(Charsets.UTF_8))
    fun putObject(tag: Int, value: Tlv): Tlv = put(tag, value.serialize())

    fun serialize(): ByteArray {
        var total = 0
        val parts = entries.map { it.serialize().also { p -> total += p.size } }
        val out = ByteArray(total)
        var pos = 0
        for (p in parts) { p.copyInto(out, pos); pos += p.size }
        return out
    }

    fun contains(tag: Int): Boolean = entries.any { it.tag == tag }
    fun bytes(tag: Int): ByteArray? = entries.firstOrNull { it.tag == tag }?.value
    fun byte(tag: Int): Int? = bytes(tag)?.firstOrNull()?.let { it.toInt() and 0xFF }
    fun short(tag: Int): Int? = bytes(tag)?.takeIf { it.size >= 2 }?.u16be(0)
    fun int(tag: Int): Int? = bytes(tag)?.takeIf { it.size >= 4 }?.i32be(0)
    fun string(tag: Int): String? = bytes(tag)?.let { String(it, Charsets.UTF_8) }
    fun obj(tag: Int): Tlv? = bytes(tag)?.let { parse(it) }
    fun objects(tag: Int): List<Tlv> =
        entries.filter { it.tag == tag }.map { parse(it.value) }

    /** Nilai sebagai integer apa pun panjangnya (1/2/4 byte, big-endian). */
    fun asInt(tag: Int): Int? {
        val b = bytes(tag) ?: return null
        return when (b.size) {
            0 -> null
            1 -> b.u8(0)
            2 -> b.u16be(0)
            else -> b.i32be(0)
        }
    }

    override fun toString(): String =
        entries.joinToString(" ") { "${it.tag.toString(16)}=${it.value.toHex()}" }

    companion object {
        fun parse(data: ByteArray, offset: Int = 0, length: Int = data.size - offset): Tlv {
            val tlv = Tlv()
            var pos = offset
            val end = offset + length
            while (pos < end) {
                val tag = data[pos].toInt() and 0xFF
                pos++
                // Byte nol ekstra di akhir data terenkripsi: abaikan.
                if (pos == end && tag == 0) break
                val (size, varLen) = decodeVarInt(data, pos)
                    ?: throw IllegalArgumentException("TLV varint tidak lengkap")
                pos += varLen
                require(size >= 0 && pos + size <= end) { "TLV tag $tag melebihi paket" }
                tlv.entries.add(TlvEntry(tag, data.copyOfRange(pos, pos + size)))
                pos += size
            }
            return tlv
        }
    }
}

// ------------------------------------------------------------------- paket

/** CRC-16 varian yang dipakai protokol Huawei (init 0x0000). */
fun crc16Huawei(data: ByteArray, offset: Int = 0, length: Int = data.size - offset): Int {
    var crc = 0
    for (i in offset until offset + length) {
        crc = ((crc ushr 8) or (crc shl 8)) and 0xFFFF
        crc = crc xor (data[i].toInt() and 0xFF)
        crc = crc xor ((crc and 0xFF) ushr 4)
        crc = crc xor ((crc shl 12) and 0xFFFF)
        crc = crc xor ((crc and 0xFF) shl 5) and 0xFFFF
    }
    return crc and 0xFFFF
}

class HuaweiPacket(val serviceId: Int, val commandId: Int, val tlv: Tlv) {
    override fun toString(): String =
        "svc=0x${serviceId.toString(16)} cmd=0x${commandId.toString(16)} [$tlv]"
}

/**
 * Keadaan sesi protokol: parameter dari LinkParams + kunci enkripsi.
 * Dipakai bersama oleh pembangun paket dan dekripsi paket masuk.
 */
class HuaweiSession {
    var protocolVersion: Int = 0
    var sliceSize: Int = 0xF4
    var mtu: Int = 0x14
    var interval: Int = 0
    var authVersion: Int = 0
    var serverNonce: ByteArray = ByteArray(16)
    var deviceSupportType: Int = 0
    var authAlgo: Int = 0
    var bondState: Int = 0
    var encryptMethod: Int = 0

    /** Batas atas ukuran slice 0x5A (diatur transport BLE sesuai MTU; RFCOMM tanpa batas tambahan). */
    var maxSliceSize: Int = Int.MAX_VALUE

    /** 0 = normal, 2 = HiChain/HiChainLite, 4 = HiChain3. */
    var authMode: Int = 0

    /** Kunci enkripsi paket aktif (16 atau 32 byte). */
    var secretKey: ByteArray? = null

    /** Kunci pertama hasil digest Auth, untuk Bond pada HiChainLite. */
    var firstKey: ByteArray? = null

    var pinCode: ByteArray? = null
    var encryptionCounter: Long = 0

    val useGcm: Boolean get() = encryptMethod == 1 || deviceSupportType == 4

    /** IV 16 byte: acak penuh untuk type 4, selain itu 12 acak + counter u32be naik. */
    fun nextIv(): ByteArray {
        if (deviceSupportType == 4) return randomBytes(16)
        encryptionCounter = if (encryptionCounter >= 0xFFFFFFFFL) 1 else encryptionCounter + 1
        val iv = ByteArray(16)
        randomBytes(12).copyInto(iv, 0)
        i32beBytes(encryptionCounter.toInt()).copyInto(iv, 12)
        return iv
    }
}

object HuaweiPackets {
    const val MAGIC = 0x5A

    /**
     * Serialisasi satu paket menjadi satu atau beberapa frame siap kirim.
     * Bila [encrypted] dan kunci sesi ada, TLV dibungkus enkripsi
     * (tag 0x7C=1, 0x7D=IV, 0x7E=ciphertext). Bila [sliced] false atau
     * paket muat, satu frame tanpa slice.
     */
    fun build(
        session: HuaweiSession,
        serviceId: Int,
        commandId: Int,
        tlv: Tlv,
        encrypted: Boolean = true,
        sliced: Boolean = true
    ): List<ByteArray> {
        var body = tlv.serialize()
        val key = session.secretKey
        if (encrypted && key != null) {
            val iv = session.nextIv()
            val cipherText = HuaweiCrypto.aesEncrypt(session.useGcm, body, key, iv)
            body = Tlv()
                .put(0x7C, 1)
                .put(0x7D, iv)
                .put(0x7E, cipherText)
                .serialize()
        }
        if (!sliced) return listOf(frameUnsliced(serviceId, commandId, body))

        val headerLength = 5
        val footerLength = 2
        val effectiveSlice = minOf(session.sliceSize, session.maxSliceSize).coerceAtLeast(20)
        val maxBodySize = effectiveSlice - headerLength - footerLength
        require(maxBodySize > 2) { "sliceSize terlalu kecil: $effectiveSlice" }
        val totalBody = 2 + body.size
        val packetCount = (totalBody + maxBodySize - 1) / maxBodySize
        if (packetCount == 1) return listOf(frameUnsliced(serviceId, commandId, body))

        val frames = mutableListOf<ByteArray>()
        var offset = 0
        var sliceFlag = 1
        for (i in 0 until packetCount) {
            val remaining = body.size - offset
            val packetSize = minOf(effectiveSlice, remaining + headerLength + footerLength +
                if (i == 0) 2 else 0)
            var contentSize = packetSize - headerLength - footerLength
            val frame = ByteArray(packetSize)
            frame[0] = MAGIC.toByte()
            u16beBytes(packetSize - headerLength).copyInto(frame, 1)
            if (i == packetCount - 1) sliceFlag = 3
            frame[3] = sliceFlag.toByte()
            frame[4] = i.toByte() // indeks slice
            var pos = 5
            if (sliceFlag == 1) {
                frame[pos++] = serviceId.toByte()
                frame[pos++] = commandId.toByte()
                contentSize -= 2
                sliceFlag = 2
            }
            val take = minOf(contentSize, remaining)
            body.copyInto(frame, pos, offset, offset + take)
            pos += take
            offset += take
            val crc = crc16Huawei(frame, 0, pos)
            frame[pos] = (crc ushr 8).toByte()
            frame[pos + 1] = crc.toByte()
            frames.add(if (pos + 2 == frame.size) frame else frame.copyOf(pos + 2))
        }
        return frames
    }

    private fun frameUnsliced(serviceId: Int, commandId: Int, body: ByteArray): ByteArray {
        val bodyLength = 2 + body.size
        val frame = ByteArray(4 + bodyLength + 2)
        frame[0] = MAGIC.toByte()
        u16beBytes(bodyLength + 1).copyInto(frame, 1)
        frame[3] = 0
        frame[4] = serviceId.toByte()
        frame[5] = commandId.toByte()
        body.copyInto(frame, 6)
        val crc = crc16Huawei(frame, 0, frame.size - 2)
        frame[frame.size - 2] = (crc ushr 8).toByte()
        frame[frame.size - 1] = crc.toByte()
        return frame
    }
}

/**
 * Parser aliran byte masuk: menangani paket terpotong antar-chunk,
 * beberapa paket dalam satu chunk, dan reassembly slice.
 * Hasil paket yang sudah utuh dikembalikan dari [feed]; dekripsi TLV
 * dilakukan di sini bila terbungkus enkripsi dan kunci sesi tersedia.
 */
class HuaweiPacketParser(private val session: HuaweiSession) {
    private var buffer = ByteArray(0)
    private var slicePayload: ByteArray? = null

    /**
     * Mode stream v1.0.6, hanya diaktifkan untuk sesi model gerbang
     * (GT 6/GT 7/Band 11/11 Pro). Default false = perilaku v1.0.5
     * persis untuk model yang sudah kompatibel. Di mode stream:
     * rakitan slice tidak dibuang saat chunk tanpa magic lewat,
     * resync hanya menerima kandidat 0x5A yang panjangnya masuk
     * akal dan CRC-nya cocok bila frame lengkap, dan urutan slice
     * divalidasi.
     */
    var streamMode: Boolean = false
    private var expectedSliceSeq: Int? = null

    /** Callback opsional bila byte non-0x5A dilewati saat resync (diagnostik teredaksi). */
    var onBadMagic: ((actual: Int, detail: String) -> Unit)? = null

    fun reset() {
        buffer = ByteArray(0)
        slicePayload = null
        expectedSliceSeq = null
    }

    /** Indeks kandidat resync berikutnya, atau buffer.size bila tidak ada. */
    private fun findResyncCandidate(from: Int): Int {
        var i = from
        while (i < buffer.size) {
            if ((buffer[i].toInt() and 0xFF) != HuaweiPackets.MAGIC) { i++; continue }
            if (buffer.size - i < 3) return i // belum cukup byte: tunggu chunk berikut
            val len = buffer.u16be(i + 1)
            if (len < 1 || len > MAX_FRAME_SIZE) { i++; continue }
            val frameLen = len + 5
            if (buffer.size - i < frameLen) return i // frame belum lengkap: tunggu
            val expectedCrc = buffer.u16be(i + frameLen - 2)
            if (crc16Huawei(buffer, i, frameLen - 2) == expectedCrc) return i
            i++
        }
        return buffer.size
    }

    fun feed(chunk: ByteArray): List<HuaweiPacket> {
        buffer += chunk
        val out = mutableListOf<HuaweiPacket>()
        while (true) {
            val packet = tryParseOne() ?: break
            if (packet.serviceId >= 0) out.add(packet)
            // tryParseOne mengembalikan null (belum lengkap), sentinel
            // (slice diterima / byte sampah dibuang), atau paket utuh.
        }
        return out
    }

    /** null = butuh byte lagi; sentinel serviceId=-1 = slice diterima, lanjut. */
    private fun tryParseOne(): HuaweiPacket? {
        if (buffer.isEmpty()) return null
        if ((buffer[0].toInt() and 0xFF) != HuaweiPackets.MAGIC) {
            // Buang byte sampai magic berikutnya agar aliran bisa pulih.
            val actual = buffer[0].toInt() and 0xFF
            val foundIdx = if (streamMode) {
                findResyncCandidate(0)
            } else {
                buffer.indexOfFirst { (it.toInt() and 0xFF) == HuaweiPackets.MAGIC }
            }
            val idx = if (foundIdx >= buffer.size) -1 else foundIdx
            val skipped = if (idx < 0) buffer.size else idx
            val previewEnd = minOf(skipped, 32)
            val preview = buffer.copyOfRange(0, previewEnd)
            val hex = preview.toHex()
            val ascii = preview.map { b ->
                val c = b.toInt() and 0xFF
                if (c in 0x20..0x7E) c.toChar() else '.'
            }.joinToString("")
            val detail = "buf=${buffer.size}B skipped=${skipped}B sliceBuf=${slicePayload?.size ?: 0}B " +
                "resync=${if (idx >= 0) "0x5A@$idx" else "none"} hex=$hex ascii=\"$ascii\""
            onBadMagic?.invoke(actual, detail)
            // Mode stream: rakitan slice yang sedang berjalan tidak
            // dibuang hanya karena chunk tanpa magic lewat di tengah.
            if (!streamMode) {
                slicePayload = null
                expectedSliceSeq = null
            }
            buffer = if (idx < 0) ByteArray(0) else buffer.copyOfRange(idx, buffer.size)
            if (buffer.isEmpty()) return null
        }
        if (buffer.size < 3) return null
        val expectedSize = buffer.u16be(1)
        if (expectedSize < 1 || expectedSize > MAX_FRAME_SIZE) {
            buffer = buffer.copyOfRange(1, buffer.size)
            if (!streamMode) {
                slicePayload = null
                expectedSliceSeq = null
            }
            return SENTINEL
        }
        val frameSize = expectedSize + 5
        if (buffer.size < frameSize) return null

        if (streamMode) {
            // Kandidat 0x5A di kepala buffer bisa saja palsu (mis. ekor
            // frame yang kepalanya dibuang Android). Bila CRC-nya tidak
            // cocok, resync ke kandidat berikutnya yang CRC-nya valid
            // alih-alih membuang seluruh aliran; rakitan slice yang
            // sedang berjalan dipertahankan.
            val headCrc = buffer.u16be(frameSize - 2)
            if (crc16Huawei(buffer, 0, frameSize - 2) != headCrc) {
                val idx = findResyncCandidate(1)
                buffer = if (idx >= buffer.size) {
                    ByteArray(0)
                } else {
                    buffer.copyOfRange(idx, buffer.size)
                }
                return SENTINEL
            }
        }

        val frame = buffer.copyOfRange(0, frameSize)
        buffer = buffer.copyOfRange(frameSize, buffer.size)

        val expectedCrc = frame.u16be(frameSize - 2)
        val actualCrc = crc16Huawei(frame, 0, frameSize - 2)
        if (actualCrc != expectedCrc) {
            slicePayload = null
            expectedSliceSeq = null
            throw IllegalArgumentException(
                "CRC paket Huawei tidak cocok: $actualCrc != $expectedCrc"
            )
        }

        val sliceFlag = frame[3].toInt() and 0xFF
        val payload: ByteArray
        if (sliceFlag in 1..3) {
            // header 5 byte (termasuk indeks slice), payload sampai sebelum CRC
            val part = frame.copyOfRange(5, frameSize - 2)
            if (streamMode) {
                val seq = frame[4].toInt() and 0xFF
                when (sliceFlag) {
                    1 -> {
                        // Slice pertama selalu memulai rakitan baru.
                        slicePayload = null
                        expectedSliceSeq = (seq + 1) and 0xFF
                    }
                    else -> {
                        val expectedSeq = expectedSliceSeq
                        if (expectedSeq == null || seq != expectedSeq || slicePayload == null) {
                            slicePayload = null
                            expectedSliceSeq = null
                            throw IllegalArgumentException(
                                "Urutan slice tidak valid: flag=$sliceFlag seq=$seq " +
                                    "expected=${expectedSeq ?: -1}"
                            )
                        }
                        expectedSliceSeq = if (sliceFlag == 3) null else (seq + 1) and 0xFF
                    }
                }
            }
            val merged = (slicePayload ?: ByteArray(0)) + part
            if (sliceFlag != 3) {
                slicePayload = merged
                return SENTINEL
            }
            slicePayload = null
            payload = merged
        } else {
            payload = frame.copyOfRange(4, frameSize - 2)
        }
        require(payload.size >= 2) { "Payload paket Huawei terlalu pendek" }
        val serviceId = payload.u8(0)
        val commandId = payload.u8(1)
        var tlv = Tlv.parse(payload, 2, payload.size - 2)
        // Dekripsi bila terbungkus tag enkripsi (fail-closed bila kunci kosong).
        if (tlv.byte(0x7C) == 1) {
            val key = session.secretKey
                ?: throw IllegalArgumentException("Paket terenkripsi diterima tanpa kunci sesi")
            val iv = tlv.bytes(0x7D)
                ?: throw IllegalArgumentException("Paket terenkripsi tanpa IV")
            val cipherText = tlv.bytes(0x7E)
                ?: throw IllegalArgumentException("Paket terenkripsi tanpa ciphertext")
            val plain = HuaweiCrypto.aesDecrypt(session.useGcm, cipherText, key, iv)
            tlv = Tlv.parse(plain)
        }
        return HuaweiPacket(serviceId, commandId, tlv)
    }

    companion object {
        private const val MAX_FRAME_SIZE = 4096
        private val SENTINEL = HuaweiPacket(-1, -1, Tlv())
    }
}

// ------------------------------------------------------------------ kripto

object HuaweiCrypto {
    // Konstanta protokol (fakta interoperabilitas) per versi autentikasi.
    private val SECRET_KEY_1_V1 = byteArrayOf(
        0x6F, 0x75, 0x6A, 0x79, 0x6D, 0x77, 0x71, 0x34,
        0x63, 0x6C, 0x76, 0x39, 0x33, 0x37, 0x38, 0x79
    )
    private val SECRET_KEY_2_V1 = byteArrayOf(
        0x62, 0x31, 0x30, 0x6A, 0x67, 0x66, 0x64, 0x39,
        0x79, 0x37, 0x76, 0x73, 0x75, 0x64, 0x61, 0x39
    )
    private val SECRET_KEY_1_V23 = byteArrayOf(
        0x55, 0x53, 0x86.toByte(), 0xFC.toByte(), 0x63, 0x20, 0x07, 0xAA.toByte(),
        0x86.toByte(), 0x49, 0x35, 0x22, 0xB8.toByte(), 0x6A, 0xE2.toByte(), 0x5C
    )
    private val SECRET_KEY_2_V23 = byteArrayOf(
        0x33, 0x07, 0x9B.toByte(), 0xC5.toByte(), 0x7A, 0x88.toByte(), 0x6D, 0x3C,
        0xF5.toByte(), 0x61, 0x37, 0x09, 0x6F, 0x22, 0x80.toByte(), 0x00
    )
    private val DIGEST_SECRET_V1 = byteArrayOf(
        0x70, 0xFB.toByte(), 0x6C, 0x24, 0x03, 0x5F, 0xDB.toByte(), 0x55,
        0x2F, 0x38, 0x89.toByte(), 0x8A.toByte(), 0xEE.toByte(), 0xDE.toByte(), 0x3F, 0x69
    )
    private val DIGEST_SECRET_V2 = byteArrayOf(
        0x93.toByte(), 0xAC.toByte(), 0xDE.toByte(), 0xF7.toByte(), 0x6A, 0xCB.toByte(), 0x09, 0x85.toByte(),
        0x7D, 0xBF.toByte(), 0xE5.toByte(), 0x26, 0x1A, 0xAB.toByte(), 0xCD.toByte(), 0x78
    )
    private val DIGEST_SECRET_V3 = byteArrayOf(
        0x9C.toByte(), 0x27, 0x63, 0xA9.toByte(), 0xCC.toByte(), 0xE1.toByte(), 0x34, 0x76,
        0x6D, 0xE3.toByte(), 0xFF.toByte(), 0x61, 0x18, 0x20, 0x05, 0x53
    )

    val MESSAGE_CHALLENGE = byteArrayOf(0x01, 0x00)
    val MESSAGE_RESPONSE = byteArrayOf(0x01, 0x10)

    fun digestSecret(authVersion: Int): ByteArray = when (authVersion) {
        1, 4 -> DIGEST_SECRET_V1.copyOf()
        2 -> DIGEST_SECRET_V2.copyOf()
        else -> DIGEST_SECRET_V3.copyOf()
    }

    fun sha256(data: ByteArray): ByteArray =
        MessageDigest.getInstance("SHA-256").digest(data)

    fun hmacSha256(key: ByteArray, message: ByteArray): ByteArray {
        val mac = Mac.getInstance("HmacSHA256")
        mac.init(SecretKeySpec(key, "HmacSHA256"))
        return mac.doFinal(message)
    }

    fun hkdfSha256(secret: ByteArray, salt: ByteArray, info: ByteArray, length: Int): ByteArray {
        val prk = hmacSha256(salt, secret)
        val out = ByteArray(length)
        var previous = ByteArray(0)
        var pos = 0
        var round = 1
        while (pos < length) {
            previous = hmacSha256(prk, previous + info + byteArrayOf(round.toByte()))
            val take = minOf(previous.size, length - pos)
            previous.copyInto(out, pos, 0, take)
            pos += take
            round++
        }
        return out
    }

    fun pbkdf2Sha256(password: String, salt: String, iterations: Int, keyBits: Int): ByteArray {
        val spec = PBEKeySpec(password.toCharArray(), salt.toByteArray(Charsets.UTF_8), iterations, keyBits)
        return SecretKeyFactory.getInstance("PBKDF2WithHmacSHA256").generateSecret(spec).encoded
    }

    fun aesEncrypt(useGcm: Boolean, data: ByteArray, key: ByteArray, iv: ByteArray, aad: ByteArray? = null): ByteArray {
        val cipher = if (useGcm) Cipher.getInstance("AES/GCM/NoPadding")
        else Cipher.getInstance("AES/CBC/PKCS5Padding")
        val keySpec = SecretKeySpec(key, "AES")
        if (useGcm) cipher.init(Cipher.ENCRYPT_MODE, keySpec, GCMParameterSpec(128, iv))
        else cipher.init(Cipher.ENCRYPT_MODE, keySpec, IvParameterSpec(iv))
        if (aad != null) cipher.updateAAD(aad)
        return cipher.doFinal(data)
    }

    fun aesDecrypt(useGcm: Boolean, data: ByteArray, key: ByteArray, iv: ByteArray, aad: ByteArray? = null): ByteArray {
        val cipher = if (useGcm) Cipher.getInstance("AES/GCM/NoPadding")
        else Cipher.getInstance("AES/CBC/PKCS5Padding")
        val keySpec = SecretKeySpec(key, "AES")
        if (useGcm) cipher.init(Cipher.DECRYPT_MODE, keySpec, GCMParameterSpec(128, iv))
        else cipher.init(Cipher.DECRYPT_MODE, keySpec, IvParameterSpec(iv))
        if (aad != null) cipher.updateAAD(aad)
        return cipher.doFinal(data)
    }

    /**
     * Digest autentikasi mode normal: hasil 64 byte =
     * HMAC(step1, nonce) || step1, step1 = HMAC(digestSecret||message, nonce).
     * 32 byte pertama = challenge/response, 16 byte berikutnya = firstKey.
     */
    fun computeDigest(authVersion: Int, message: ByteArray, nonce: ByteArray): ByteArray {
        val step1 = hmacSha256(digestSecret(authVersion) + message, nonce)
        return hmacSha256(step1, nonce) + step1
    }

    /** Digest HiChainLite: digestSecret di-XOR SHA256(hex uppercase kunci). */
    fun computeDigestHiChainLite(
        authVersion: Int,
        authAlgo: Int,
        message: ByteArray,
        key: ByteArray,
        nonce: ByteArray
    ): ByteArray {
        val hashKey = sha256(key.toHex().toByteArray(Charsets.UTF_8))
        val secret = digestSecret(authVersion)
        for (i in secret.indices) {
            secret[i] = ((hashKey[i].toInt() and 0xFF) xor (secret[i].toInt() and 0xFF)).toByte()
        }
        val msgToDigest = secret + message
        val step1 = if (authAlgo == 1) {
            pbkdf2Sha256(msgToDigest.toHex(), nonce.toHex(), 1000, 256)
        } else {
            hmacSha256(msgToDigest, nonce)
        }
        return hmacSha256(step1, nonce) + step1
    }

    /**
     * Digest challenge/response sesuai mode: authMode 2 memakai kunci
     * (pinCode, atau secretKey bila authVersion 2); selain itu mode normal.
     */
    fun digestAuth(
        session: HuaweiSession,
        message: ByteArray,
        key: ByteArray?,
        nonce: ByteArray
    ): ByteArray {
        if (session.authMode == 2) {
            requireNotNull(key) { "Kunci digest HiChainLite kosong" }
            if (session.authVersion == 2) {
                val k = key + message
                return hmacSha256(k, nonce) + k
            }
            return computeDigestHiChainLite(session.authVersion, session.authAlgo, message, key, nonce)
        }
        return computeDigest(session.authVersion, message, nonce)
    }

    /** Kunci turunan MAC asli jam untuk mengenkripsi secretKey pada Bond normal. */
    fun createBondingKeyFromMac(authVersion: Int, macAddress: String): ByteArray {
        val key1 = if (authVersion == 1) SECRET_KEY_1_V1 else SECRET_KEY_1_V23
        val key2 = if (authVersion == 1) SECRET_KEY_2_V1 else SECRET_KEY_2_V23
        val macKey = (macAddress.replace(":", "") + "0000").toByteArray(Charsets.UTF_8)
        val mixed = ByteArray(16) { i ->
            ((((key1[i].toInt() and 0xFF) shl 4) xor (key2[i].toInt() and 0xFF)) and 0xFF).toByte()
        }
        val mixedHash = sha256(mixed)
        val finalMixed = ByteArray(16) { i ->
            ((((mixedHash[i].toInt() and 0xFF) ushr 6) xor (macKey[i].toInt() and 0xFF)) and 0xFF).toByte()
        }
        return sha256(finalMixed).copyOfRange(0, 16)
    }

    fun encryptBondingKey(encryptMethod: Int, data: ByteArray, key: ByteArray, iv: ByteArray): ByteArray =
        aesEncrypt(encryptMethod == 1, data, key, iv)

    fun decryptPinCode(session: HuaweiSession, message: ByteArray, iv: ByteArray): ByteArray =
        aesDecrypt(session.encryptMethod == 1, message, digestSecret(session.authVersion), iv)
}
