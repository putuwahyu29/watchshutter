package id.wahyu.huaweishutter.watch

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class HuaweiProtocolTest {

    @Test
    fun varIntRoundTrip() {
        for (value in listOf(0, 1, 63, 127, 128, 300, 16_384, 1_000_000)) {
            val encoded = encodeVarInt(value)
            val (decoded, length) = decodeVarInt(encoded, 0)!!
            assertEquals(value, decoded)
            assertEquals(encoded.size, length)
        }
    }

    @Test
    fun tlvRoundTrip() {
        val tlv = Tlv()
            .put(0x01, 1)
            .putShort(0x02, 0x1234)
            .putInt(0x7F, 0x186A0)
            .putString(0x03, "GT 5")
            .putObject(0x81, Tlv().put(0x01, 7))
        val parsed = Tlv.parse(tlv.serialize())
        assertEquals(1, parsed.byte(0x01))
        assertEquals(0x1234, parsed.short(0x02))
        assertEquals(0x186A0, parsed.int(0x7F))
        assertEquals("GT 5", parsed.string(0x03))
        assertEquals(7, parsed.obj(0x81)?.byte(0x01))
    }

    @Test
    fun crcIsDeterministicAndSensitive() {
        val data = "WatchShutter".toByteArray()
        assertEquals(crc16Huawei(data), crc16Huawei(data.copyOf()))
        val changed = data.copyOf().also { it[0] = (it[0] + 1).toByte() }
        assertTrue(crc16Huawei(data) != crc16Huawei(changed))
        assertEquals(0, crc16Huawei(ByteArray(0)))
    }

    @Test
    fun packetRoundTripUnsliced() {
        val session = HuaweiSession()
        val frames = HuaweiPackets.build(
            session, 0x01, 0x29, Tlv().put(0x01, 2), encrypted = false
        )
        assertEquals(1, frames.size)
        val packets = HuaweiPacketParser(session).feed(frames[0])
        assertEquals(1, packets.size)
        assertEquals(0x01, packets[0].serviceId)
        assertEquals(0x29, packets[0].commandId)
        assertEquals(2, packets[0].tlv.byte(0x01))
    }

    @Test
    fun packetRoundTripSlicedAndSplitChunks() {
        val session = HuaweiSession().apply { sliceSize = 32 }
        val payload = ByteArray(200) { (it % 251).toByte() }
        val frames = HuaweiPackets.build(
            session, 0x1A, 0x05, Tlv().put(0x01, payload), encrypted = false
        )
        assertTrue("payload besar harus ter-slice", frames.size > 1)
        val parser = HuaweiPacketParser(session)
        val packets = mutableListOf<HuaweiPacket>()
        // Umpankan per 7 byte: parser harus tahan chunk terpotong.
        frames.forEach { frame ->
            var offset = 0
            while (offset < frame.size) {
                val end = minOf(offset + 7, frame.size)
                packets += parser.feed(frame.copyOfRange(offset, end))
                offset = end
            }
        }
        assertEquals(1, packets.size)
        assertArrayEquals(payload, packets[0].tlv.bytes(0x01))
    }

    @Test
    fun packetRoundTripEncryptedGcmAndCbc() {
        for (gcm in listOf(true, false)) {
            val session = HuaweiSession().apply {
                secretKey = ByteArray(16) { it.toByte() }
                encryptMethod = if (gcm) 1 else 0
                deviceSupportType = if (gcm) 4 else 0
            }
            val frames = HuaweiPackets.build(
                session, 0x01, 0x2A, Tlv().put(0x01, 0), encrypted = true
            )
            val packets = HuaweiPacketParser(session).feed(frames[0])
            assertEquals(1, packets.size)
            assertEquals(0, packets[0].tlv.byte(0x01))
        }
    }

    @Test(expected = IllegalArgumentException::class)
    fun corruptedPacketRejectedByCrc() {
        val session = HuaweiSession()
        val frame = HuaweiPackets.build(
            session, 0x01, 0x29, Tlv().put(0x01, 2), encrypted = false
        )[0].copyOf()
        frame[6] = (frame[6] + 1).toByte()
        HuaweiPacketParser(session).feed(frame)
    }

    @Test
    fun hexRoundTrip() {
        val bytes = byteArrayOf(0x00, 0x5A, 0xFF.toByte(), 0x10)
        assertEquals("005AFF10", bytes.toHex())
        assertArrayEquals(bytes, "005AFF10".hexToBytes())
    }

    @Test
    fun oversizedGarbageFrameDoesNotStallParser() {
        val session = HuaweiSession()
        val parser = HuaweiPacketParser(session)
        // Header 0x5A 0xFF 0xFF (65535 byte) diikuti paket valid.
        val garbage = byteArrayOf(0x5A, 0xFF.toByte(), 0xFF.toByte())
        val valid = HuaweiPackets.build(
            session, 0x01, 0x29, Tlv().put(0x01, 2), encrypted = false
        )[0]
        val packets = parser.feed(garbage + valid)
        assertEquals(1, packets.size)
        assertEquals(0x29, packets[0].commandId)
    }

    @Test(expected = IllegalArgumentException::class)
    fun encryptedPacketWithoutSecretKeyIsRejected() {
        val sender = HuaweiSession().apply {
            secretKey = ByteArray(16) { it.toByte() }
            encryptMethod = 1
            deviceSupportType = 4
        }
        val frame = HuaweiPackets.build(
            sender, 0x01, 0x2A, Tlv().put(0x01, 0), encrypted = true
        )[0]
        val receiver = HuaweiSession() // secretKey == null
        HuaweiPacketParser(receiver).feed(frame)
    }

    @Test
    fun securityNegotiationIgnoresMultiByteResultCodeInTag7F() {
        val tlv = Tlv()
            .put(0x01, 4)
            .put(0x02, 1)
            .putInt(0x7F, 100_000) // 00 01 86 A0: success code, NOT authType=0
        assertEquals(5, HuaweiWatchClient.parseSecurityNegotiationAuthType(tlv))

        val singleByte = Tlv().put(0x01, 4).put(0x02, 1).put(0x7F, 6)
        assertEquals(6, HuaweiWatchClient.parseSecurityNegotiationAuthType(singleByte))
    }

    @Test
    fun hiChainAcceptsPacketFiltersByProofKey() {
        val step1 = Tlv().putString(0x01, """{"payload":{"isoSalt":"AA"}}""")
        val step2 = Tlv().putString(0x01, """{"payload":{"returnCodeMac":"BB"}}""")
        val intermediate = Tlv().put(0x04, 0).putString(0x01, """{"payload":{"foo":"bar"}}""")
        val finishedNonJson = Tlv().put(0x04, 1).put(0x01, ByteArray(17) { 1 })
        val groupError = Tlv().putString(0x01, """{"groupErrorMsg":32896}""")

        assertTrue(HuaweiWatchClient.hiChainAcceptsPacket(step1, expectedStep = 1))
        assertTrue(!HuaweiWatchClient.hiChainAcceptsPacket(step2, expectedStep = 1))
        assertTrue(!HuaweiWatchClient.hiChainAcceptsPacket(intermediate, expectedStep = 1))
        assertTrue(!HuaweiWatchClient.hiChainAcceptsPacket(finishedNonJson, expectedStep = 1))
        assertTrue(HuaweiWatchClient.hiChainAcceptsPacket(finishedNonJson, expectedStep = null))
        assertTrue(HuaweiWatchClient.hiChainAcceptsPacket(groupError, expectedStep = 1))
    }

    @Test
    fun packetsBuildRespectsMaxSliceSize() {
        val session = HuaweiSession().apply {
            sliceSize = 1022
            maxSliceSize = 504
        }
        val payload = ByteArray(680) { (it % 251).toByte() }
        val frames = HuaweiPackets.build(
            session, 0x01, 0x28, Tlv().put(0x01, payload), encrypted = false, sliced = true
        )
        assertTrue(frames.size >= 2)
        assertTrue(frames.all { it.size <= 504 })
    }

    @Test
    fun badMagicCallbackReportsDiagnosticsAndResyncs() {
        val session = HuaweiSession()
        var loggedActual = -1
        var loggedDetail = ""
        val parser = HuaweiPacketParser(session).apply {
            onBadMagic = { actual, detail ->
                loggedActual = actual
                loggedDetail = detail
            }
        }
        val valid = HuaweiPackets.build(
            session, 0x01, 0x29, Tlv().put(0x01, 2), encrypted = false
        )[0]
        val junk = "8{\"x\":1}".toByteArray(Charsets.US_ASCII)
        val packets = parser.feed(junk + valid)
        assertEquals(0x38, loggedActual)
        assertTrue(loggedDetail.contains("hex=38"))
        assertTrue(loggedDetail.contains("resync=0x5A@${junk.size}"))
        assertEquals(1, packets.size)
        assertEquals(0x29, packets[0].commandId)
    }

    @Test
    fun digestSecretMapsAuthVersion4ToV1() {
        assertArrayEquals(HuaweiCrypto.digestSecret(1), HuaweiCrypto.digestSecret(4))
    }
}
