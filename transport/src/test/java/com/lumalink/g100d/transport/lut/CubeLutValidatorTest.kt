package com.lumalink.g100d.transport.lut

import com.google.common.truth.Truth.assertThat
import org.junit.Test

class CubeLutValidatorTest {
    @Test fun acceptsCameraCubeOfAnotherSupportedGridWithoutChangingDefaultImportRules() {
        val file = "LUT_3D_SIZE 17\n" + "0 0 0\n".repeat(4913)
        assertThat(CubeLutValidator.validate(file.byteInputStream(), 2..33)).isNull()
        assertThat(validate(file)).isEqualTo(CubeLutIssue.NOT_33_POINT)
        assertThat(CubeLutValidator.validate(file.trimEnd().substringBeforeLast('\n').byteInputStream(), 2..33))
            .isEqualTo(CubeLutIssue.MALFORMED)
    }

    @Test fun onlyExplicitlyEmptyCustomSlotsCanBeWritten() {
        assertThat(WirelessLutSession.Slot(2, 3, "", true).writable).isTrue()
        assertThat(WirelessLutSession.Slot(2, 3, "", false).writable).isFalse()
        assertThat(WirelessLutSession.Slot(2, 3, "Existing", true).writable).isFalse()
        assertThat(WirelessLutSession.Slot(1, 2, "", true).writable).isFalse()
    }
    @Test fun onlyNamedCustomCameraSlotsCanBeDeleted() {
        assertThat(WirelessLutSession.Slot(2, 3, "Custom", true).deletable).isTrue()
        assertThat(WirelessLutSession.Slot(1, 2, "Built-in", true).deletable).isFalse()
        assertThat(WirelessLutSession.Slot(41, 3, "Unknown", true).deletable).isFalse()
        assertThat(WirelessLutSession.Slot(2, 3, "   ", true).deletable).isFalse()
        assertThat(WirelessLutSession.Slot(2, 3, "Unknown", false).deletable).isFalse()
    }

    @Test fun acceptsPanasonicHeaderBomCrLfAndInlineComments() {
        val cube = buildString {
            append("\uFEFFTITLE \"Day # for Night\" # name\r\n")
            append("#LUMIXPHOTOSTYLE VLOG\r\nLUT_3D_SIZE 33\r\n")
            repeat(35936) { append("0.10\t+5.0e-1 1.\r\n") }
            append(".1 -2E-3 1.125 # final entry")
        }
        assertThat(validate(cube)).isNull()
    }

    @Test fun acceptsOptionalDomainAndInputRangeHeaders() {
        val cube = """
            # Generated LUT
            DOMAIN_MIN -0.01 0 0
            DOMAIN_MAX 1 1 1.04
            LUT_3D_INPUT_RANGE -1 2 # optional
            LUT_3D_SIZE 33
        """.trimIndent() + "\n" + "0 0 0\n".repeat(35937)
        assertThat(validate(cube)).isNull()
    }

    @Test fun rejectsUnsupportedGridSizesAndOneDimensionalCubes() {
        assertThat(validate("LUT_3D_SIZE 17\n")).isEqualTo(CubeLutIssue.NOT_33_POINT)
        assertThat(validate("LUT_3D_SIZE 65\n")).isEqualTo(CubeLutIssue.NOT_33_POINT)
        assertThat(validate("LUT_1D_SIZE 33\n")).isEqualTo(CubeLutIssue.NOT_33_POINT)
    }

    @Test fun rejectsMissingExtraOrNonFiniteEntries() {
        val header = "LUT_3D_SIZE 33\n"
        val almostComplete = header + "0 0 0\n".repeat(35936)
        assertThat(validate(almostComplete)).isEqualTo(CubeLutIssue.MALFORMED)
        assertThat(validate(almostComplete + "0 0 0\n0 0 0")).isEqualTo(CubeLutIssue.MALFORMED)
        for (invalid in listOf("0 0", "0 0 0 0", "0 NaN 1", "0 Infinity 1", "0 -1e400 1", "0 0x1.0p0 1")) {
            assertThat(validate(header + invalid)).isEqualTo(CubeLutIssue.MALFORMED)
        }
    }

    @Test fun rejectsMalformedMetadata() {
        for (invalid in listOf(
            "TITLE \"Unclosed\nLUT_3D_SIZE 33\n",
            "LUT_3D_SIZE nonsense\n",
            "LUT_3D_SIZE 33\nLUT_3D_SIZE 33\n",
            "DOMAIN_MAX 1 1\nLUT_3D_SIZE 33\n",
            "0 0 0\nLUT_3D_SIZE 33\n"
        )) {
            assertThat(validate(invalid)).isEqualTo(CubeLutIssue.MALFORMED)
        }
    }

    @Test fun rejectsOversizedLineOrStream() {
        assertThat(validate("#" + " ".repeat(16 * 1024))).isEqualTo(CubeLutIssue.TOO_LARGE)
        val file = ByteArray(CubeLutValidator.MAX_BYTES + 1) { index ->
            when (index % 1024) {
                0 -> '#'.code.toByte()
                1023 -> '\n'.code.toByte()
                else -> ' '.code.toByte()
            }
        }
        assertThat(CubeLutValidator.validate(file.inputStream())).isEqualTo(CubeLutIssue.TOO_LARGE)
    }

    private fun validate(lut: String): CubeLutIssue? = CubeLutValidator.validate(lut.byteInputStream())
}
