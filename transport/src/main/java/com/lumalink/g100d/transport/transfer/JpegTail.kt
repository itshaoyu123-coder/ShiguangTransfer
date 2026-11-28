package com.lumalink.g100d.transport.transfer

internal const val JPEG_TAIL_BYTES = 64 * 1024

/** The camera may append metadata after the JPEG end marker. */
internal fun jpegEndOffsetFromEnd(tail: ByteArray): Int? {
    for (index in tail.size - 2 downTo 0) {
        if (tail[index] == 0xff.toByte() && tail[index + 1] == 0xd9.toByte()) {
            return tail.size - index - 2
        }
    }
    return null
}
