package com.lumalink.g100d.transport.lut

import java.time.Instant
import java.time.ZoneOffset
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class LabCaptureDateTest {
    @Test fun usesDetailedDateBeforeDateFallback() {
        assertEquals(Instant.parse("2026-11-24T11:12:13Z").epochSecond,
            labCaptureDate("2026/11/24 11:12:13.895", "2026-11-23", "08:00:00", ZoneOffset.UTC))
    }

    @Test fun combinesDateAndTimeWhenPreciseValueIsMissing() {
        assertEquals(Instant.parse("2026-11-24T11:12:13Z").epochSecond,
            labCaptureDate(null, "2026:11:24", "11:12:13", ZoneOffset.UTC))
    }

    @Test fun acceptsCompactCameraCalendarFieldsAndUnixMilliseconds() {
        val expected = Instant.parse("2026-11-24T11:12:13Z").epochSecond
        assertEquals(expected, labCaptureDate("20261124111213895", null, null, ZoneOffset.UTC))
        assertEquals(expected, labCaptureDate(null, "20261124", "111213895", ZoneOffset.UTC))
        assertEquals(expected, labCaptureDate("${expected}895", null, null, ZoneOffset.UTC))
    }

    @Test fun rejectsInvalidDates() {
        assertNull(labCaptureDate("unknown", "2026-02-30", null, ZoneOffset.UTC))
    }
}
