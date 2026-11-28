package com.lumalink.g100d.transport.transfer

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class JpegTailTest {
    @Test fun acceptsEndMarkerWithOrWithoutTrailingData() {
        assertEquals(0, jpegEndOffsetFromEnd(byteArrayOf(1, 0xff.toByte(), 0xd9.toByte())))
        assertEquals(2, jpegEndOffsetFromEnd(byteArrayOf(0xff.toByte(), 0xd9.toByte(), 1, 2)))
    }

    @Test fun rejectsMissingEndMarker() {
        assertNull(jpegEndOffsetFromEnd(byteArrayOf(1, 2, 0xff.toByte())))
    }
}
