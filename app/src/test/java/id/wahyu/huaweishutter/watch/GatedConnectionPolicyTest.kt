package id.wahyu.huaweishutter.watch

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

class GatedConnectionPolicyTest {

    @Test
    fun gatedModelsClassified() {
        assertEquals(
            GatedConnectionPolicy.GatedModel.GT_6,
            GatedConnectionPolicy.classify("HUAWEI WATCH GT 6-A2D")
        )
        assertEquals(
            GatedConnectionPolicy.GatedModel.GT_6,
            GatedConnectionPolicy.classify("Watch GT 6 Pro")
        )
        assertEquals(
            GatedConnectionPolicy.GatedModel.GT_7,
            GatedConnectionPolicy.classify("HUAWEI WATCH GT 7")
        )
        assertEquals(
            GatedConnectionPolicy.GatedModel.GT_7,
            GatedConnectionPolicy.classify("GT7 Pro")
        )
        assertEquals(
            GatedConnectionPolicy.GatedModel.BAND_11,
            GatedConnectionPolicy.classify("HUAWEI Band 11-ABC")
        )
        assertEquals(
            GatedConnectionPolicy.GatedModel.BAND_11_PRO,
            GatedConnectionPolicy.classify("HUAWEI Band 11 Pro-512")
        )
    }

    @Test
    fun compatibleAndUnknownModelsNotGated() {
        // Jalur yang sudah terbukti jalan tidak boleh masuk gerbang.
        for (name in listOf(
            "HUAWEI WATCH GT 5", "HUAWEI WATCH GT 5 Pro", "HUAWEI Band 10",
            "HUAWEI Band 9", "HUAWEI WATCH FIT 4", "HUAWEI WATCH GT 4",
            "HUAWEI WATCH GT 60", "HUAWEI Band 110", "HUAWEI Band 11X",
            "HONOR Watch 5", "", null
        )) {
            assertNull("tidak boleh gerbang: $name", GatedConnectionPolicy.classify(name))
            assertFalse(GatedConnectionPolicy.isGated(name))
        }
    }

    @Test
    fun bleOnlySavedKeyReconnectFromVisibleAdvertisement() {
        assertFalse(GatedConnectionPolicy.bleReconnectAllowed(false, true))
        assertFalse(GatedConnectionPolicy.bleReconnectAllowed(true, false))
        assertFalse(GatedConnectionPolicy.bleReconnectAllowed(false, false))
        assertTrue(GatedConnectionPolicy.bleReconnectAllowed(true, true))
    }

    @Test
    fun transportOrderRfcommPrimaryRememberedBleFirst() {
        // Tanpa kunci/iklan: RFCOMM saja, tidak ada fallback GATT diam.
        assertEquals(
            listOf(WatchTransport.CLASSIC),
            GatedConnectionPolicy.transportOrder(null, hasSavedKey = false, advertisementSeen = true)
        )
        assertEquals(
            listOf(WatchTransport.CLASSIC),
            GatedConnectionPolicy.transportOrder(
                WatchTransport.BLE, hasSavedKey = true, advertisementSeen = false
            )
        )
        // Kunci + iklan terlihat: RFCOMM dulu, BLE fallback.
        assertEquals(
            listOf(WatchTransport.CLASSIC, WatchTransport.BLE),
            GatedConnectionPolicy.transportOrder(null, hasSavedKey = true, advertisementSeen = true)
        )
        // Transport sukses terakhir BLE: BLE dulu, RFCOMM fallback auth.
        assertEquals(
            listOf(WatchTransport.BLE, WatchTransport.CLASSIC),
            GatedConnectionPolicy.transportOrder(
                WatchTransport.BLE, hasSavedKey = true, advertisementSeen = true
            )
        )
    }

    @Test
    fun blePayloadLimitFollowsLinkParamsAndGattMtu() {
        assertEquals(512, GatedConnectionPolicy.blePayloadLimit(514, 517))
        assertEquals(244, GatedConnectionPolicy.blePayloadLimit(244, 517))
        assertEquals(20, GatedConnectionPolicy.blePayloadLimit(514, 23))
        assertEquals(512, GatedConnectionPolicy.blePayloadLimit(null, 517))
        assertEquals(20, GatedConnectionPolicy.blePayloadLimit(0, 23))
    }

    @Test
    fun healthGroupTailDetected() {
        val tail = "89\",\"groupName\":\"health_group_na".toByteArray(Charsets.US_ASCII)
        assertTrue(GatedConnectionPolicy.isHealthGroupTail(tail))
        assertFalse(GatedConnectionPolicy.isHealthGroupTail(ByteArray(0)))
        assertFalse(
            GatedConnectionPolicy.isHealthGroupTail(
                byteArrayOf(0x5A, 0x00, 0x01) +
                    "\"groupName\":\"health_group_name\"".toByteArray(Charsets.US_ASCII)
            )
        )
        assertFalse(
            GatedConnectionPolicy.isHealthGroupTail("hello".toByteArray(Charsets.US_ASCII))
        )
    }

    @Test
    fun advertisementMatchingUsesBaseName() {
        assertTrue(
            GatedConnectionPolicy.advertisementMatches(
                "HUAWEI Band 11 Pro-512", "HUAWEI Band 11 Pro"
            )
        )
        assertFalse(
            GatedConnectionPolicy.advertisementMatches(
                "HUAWEI Band 11-512", "HUAWEI Band 11 Pro"
            )
        )
        assertFalse(GatedConnectionPolicy.advertisementMatches(null, "HUAWEI Band 11 Pro"))
    }

    @Test
    fun authCycleLimiterCapsRepeatedFailures() {
        val limiter = GatedAuthCycleLimiter(maxConsecutiveAuthFailures = 3)
        assertFalse(limiter.recordAuthFailure())
        assertFalse(limiter.recordAuthFailure())
        assertTrue(limiter.recordAuthFailure())
        limiter.recordSuccess()
        assertEquals(0, limiter.consecutiveAuthFailures)
        assertFalse(limiter.recordAuthFailure())
        limiter.reset()
        assertEquals(0, limiter.consecutiveAuthFailures)
    }

    @Test
    fun streamParserKeepsSliceAssemblyAcrossJunkChunk() {
        val session = HuaweiSession().apply { sliceSize = 32 }
        val payload = ByteArray(200) { (it % 251).toByte() }
        val frames = HuaweiPackets.build(
            session, 0x1A, 0x05, Tlv().put(0x01, payload), encrypted = false
        )
        assertTrue(frames.size > 2)
        val parser = HuaweiPacketParser(session).apply { streamMode = true }
        val packets = mutableListOf<HuaweiPacket>()
        packets += parser.feed(frames[0])
        // Chunk sampah tanpa magic di tengah rakitan slice tidak boleh
        // membuang slice yang sudah diterima di mode stream.
        packets += parser.feed("junk-no-magic".toByteArray(Charsets.US_ASCII))
        for (frame in frames.drop(1)) packets += parser.feed(frame)
        assertEquals(1, packets.size)
        assertTrue(payload.contentEquals(packets[0].tlv.bytes(0x01)))
    }

    @Test
    fun streamParserResyncOnlyAcceptsCrcValidCandidate() {
        val session = HuaweiSession()
        val valid = HuaweiPackets.build(
            session, 0x01, 0x29, Tlv().put(0x01, 2), encrypted = false
        )[0]
        // Kandidat 0x5A palsu dengan CRC salah sebelum frame valid.
        val fake = byteArrayOf(0x5A, 0x00, 0x03, 0x00, 0x01, 0x29, 0x00, 0x00)
        val parser = HuaweiPacketParser(session).apply { streamMode = true }
        val packets = parser.feed(fake + valid)
        assertEquals(1, packets.size)
        assertEquals(0x29, packets[0].commandId)
        assertEquals(2, packets[0].tlv.byte(0x01))
    }

    @Test
    fun streamParserRejectsOutOfSequenceSlice() {
        val session = HuaweiSession().apply { sliceSize = 32 }
        val payload = ByteArray(200) { (it % 251).toByte() }
        val frames = HuaweiPackets.build(
            session, 0x1A, 0x05, Tlv().put(0x01, payload), encrypted = false
        )
        val parser = HuaweiPacketParser(session).apply { streamMode = true }
        parser.feed(frames[0])
        try {
            // Lewati slice kedua: urutan harus ditolak, bukan dirakit diam.
            parser.feed(frames[2])
            fail("slice di luar urutan harus ditolak di mode stream")
        } catch (expected: IllegalArgumentException) {
            assertTrue(expected.message!!.contains("Urutan slice"))
        }
    }

    @Test
    fun legacyParserBehaviorUnchangedWhenStreamModeOff() {
        val session = HuaweiSession()
        val valid = HuaweiPackets.build(
            session, 0x01, 0x29, Tlv().put(0x01, 2), encrypted = false
        )[0]
        val parser = HuaweiPacketParser(session) // streamMode default mati
        assertFalse(parser.streamMode)
        val packets = parser.feed("junk".toByteArray(Charsets.US_ASCII) + valid)
        assertEquals(1, packets.size)
        assertEquals(2, packets[0].tlv.byte(0x01))
    }
}
