package com.lumalink.g100d.transport.lut

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class LutCameraRegistrationTest {
    @Test
    fun recognizesTheSameCameraWhenTheAdvertisingAddressChanges() {
        val first = LutCameraBluetooth.pairingAdvertisementIdentity(byteArrayOf(1, 2, 3, 4, 5, 6))
        val second = LutCameraBluetooth.pairingAdvertisementIdentity(byteArrayOf(7, 8, 3, 4, 5, 6))
        assertEquals("03040506", first)
        assertEquals(first, second)
        assertNull(LutCameraBluetooth.pairingAdvertisementIdentity(byteArrayOf(1, 2, 0, 0, 0, 0)))
    }
    @Test
    fun identifiesAnS5iiFromTheBinaryModelEvenWithARenamedCamera() {
        val advertised = byteArrayOf(6, 9, 'M'.code.toByte(), 'y'.code.toByte(), '!'.code.toByte(), 10, 3, 0)
        assertEquals(3, LutCameraBluetooth.advertisedModel(advertised))
        assertNull(LutCameraBluetooth.advertisedModel(advertised.copyOf(6)))
    }
    @Test
    fun hotspotDetectionChecksS5iiWithoutMistakingS5iixForIt() {
        assertTrue(LutCameraBluetooth.isS5iiHotspot("S5M2A0EAA4BD"))
        assertTrue(LutCameraBluetooth.isS5iiHotspot("DC-S5M2-0001"))
        assertFalse(LutCameraBluetooth.isS5iiHotspot("S5M2X-0001"))
        assertFalse(LutCameraBluetooth.isS5iiHotspot("HOME-S5M2-0001"))
    }

    @Test
    fun decodesCameraHotspotPassphraseWithReversedChallenge() {
        val key = byteArrayOf(17, 34, 51, 68)
        val cipher = byteArrayOf(124, 71, 85, 76, 123, 75, 91, 35, 17, 34, 51, 47)
        assertEquals("femghijk", LutCameraBluetooth.wifiPassphrase(cipher, key))
        assertNull(LutCameraBluetooth.wifiPassphrase(cipher.copyOf(11), key))
    }
    @Test
    fun registrationReversesAndMasksEachBlock() {
        val actual = LutCameraBluetooth.registrationValue(
            value = byteArrayOf(0x11, 0x22, 0x33),
            challenge = byteArrayOf(0x11, 0x22, 0x33, 0x44),
        )
        assertArrayEquals(
            byteArrayOf(0x22, 0x00, 0x22, 0x47, 0xee.toByte(), 0xdd.toByte(), 0xcc.toByte(), 0x44),
            actual,
        )
    }

    @Test
    fun uuidUsesTwentyByteRegistrationField() {
        val actual = LutCameraBluetooth.registrationValue(ByteArray(16) { it.toByte() }, ByteArray(4))
        assertArrayEquals(
            byteArrayOf(2, 1, 0, 16, 6, 5, 4, 3, 10, 9, 8, 7, 14, 13, 12, 11, -1, -1, -1, 15),
            actual,
        )
    }
}
