package com.lumalink.g100d.transport.lut

import java.io.InputStream

internal enum class CubeLutIssue {
    NOT_33_POINT,
    MALFORMED,
    TOO_LARGE
}

internal object CubeLutValidator {
    const val MAX_BYTES = 8 * 1024 * 1024
    private const val MAX_LINE_BYTES = 16 * 1024
    private const val NUMBER = "[+-]?(?:[0-9]+(?:\\.[0-9]*)?|\\.[0-9]+)(?:[eE][+-]?[0-9]+)?"
    private val pair = Regex("($NUMBER)[ \\t]+($NUMBER)")
    private val triple = Regex("($NUMBER)[ \\t]+($NUMBER)[ \\t]+($NUMBER)")
    private val title = Regex("\"[^\"\u0000]*\"[ \\t]*(?:#.*)?")

    // The caller owns the stream. Read bounded chunks without rewriting the original LUT.
    fun validate(input: InputStream, acceptedGrid: IntRange = 33..33): CubeLutIssue? {
        val contents = CubeContents(acceptedGrid)
        val chunk = ByteArray(8192)
        val line = ByteArray(MAX_LINE_BYTES)
        var lineLength = 0
        var bytesRead = 0
        var firstLine = true
        while (true) {
            val count = input.read(chunk, 0, minOf(chunk.size, MAX_BYTES - bytesRead + 1))
            if (count == -1) break
            if (count == 0) return CubeLutIssue.MALFORMED
            bytesRead += count
            if (bytesRead > MAX_BYTES) return CubeLutIssue.TOO_LARGE
            for (index in 0 until count) {
                val byte = chunk[index]
                if (byte == '\n'.code.toByte() || byte == '\r'.code.toByte()) {
                    val raw = String(line, 0, lineLength, Charsets.UTF_8)
                    val issue = contents.accept(if (firstLine) raw.removePrefix("\uFEFF") else raw)
                    if (issue != null) return issue
                    firstLine = false
                    lineLength = 0
                } else {
                    if (lineLength == line.size) return CubeLutIssue.TOO_LARGE
                    line[lineLength++] = byte
                }
            }
        }

        if (lineLength > 0) {
            val raw = String(line, 0, lineLength, Charsets.UTF_8)
            val issue = contents.accept(if (firstLine) raw.removePrefix("\uFEFF") else raw)
            if (issue != null) return issue
        }
        return contents.finish()
    }

    private class CubeContents(private val acceptedGrid: IntRange) {
        private val headers = mutableSetOf<String>()
        private var expectedEntries = 0
        private var entries = 0

        fun accept(raw: String): CubeLutIssue? {
            val line = raw.trim()
            if (line.isEmpty() || line.startsWith('#')) return null
            if (entries == 0 && line.first().isLetter()) return acceptHeader(line)

            if (entries >= expectedEntries || !hasFiniteNumbers(line.beforeComment(), triple)) {
                return CubeLutIssue.MALFORMED
            }
            entries++
            return null
        }

        fun finish(): CubeLutIssue? =
            if (expectedEntries > 0 && entries == expectedEntries) null else CubeLutIssue.MALFORMED

        private fun acceptHeader(line: String): CubeLutIssue? {
            val separator = line.indexOfFirst { it.isWhitespace() }
            if (separator < 0) return CubeLutIssue.MALFORMED
            val key = line.substring(0, separator)
            val payload = line.substring(separator + 1).trimStart()
            if (!headers.add(key)) return CubeLutIssue.MALFORMED

            val valid = when (key) {
                "TITLE" -> title.matches(payload)
                "DOMAIN_MIN", "DOMAIN_MAX" -> hasFiniteNumbers(payload.beforeComment(), triple)
                "LUT_3D_INPUT_RANGE" -> hasFiniteNumbers(payload.beforeComment(), pair)
                "LUT_3D_SIZE", "LUT_1D_SIZE" -> {
                    val size = payload.beforeComment().toIntOrNull() ?: return CubeLutIssue.MALFORMED
                    if (size <= 1) return CubeLutIssue.MALFORMED
                    if (key == "LUT_1D_SIZE" || size !in acceptedGrid || size > 33) return CubeLutIssue.NOT_33_POINT
                    expectedEntries = size * size * size
                    true
                }
                else -> false
            }
            return if (valid) null else CubeLutIssue.MALFORMED
        }
    }

    private fun String.beforeComment(): String = substringBefore('#').trimEnd()

    private fun hasFiniteNumbers(value: String, pattern: Regex): Boolean {
        val numbers = pattern.matchEntire(value)?.groupValues ?: return false
        return (1 until numbers.size).all { numbers[it].toDouble().isFinite() }
    }
}
