package com.lumalink.g100d.transport.lut

import com.lumalink.g100d.protocol.parseCameraDate
import java.time.ZoneId

private val labDatePrefix = Regex("^([0-9]{4})[-/:.]([0-9]{1,2})[-/:.]([0-9]{1,2})(?![0-9])")
private val compactLabDate = Regex("^([0-9]{4})([0-9]{2})([0-9]{2})(?:[ T]?([0-9]{2})([0-9]{2})([0-9]{2})(?:[.,]?([0-9]{1,9}))?)?$")
private val compactClock = Regex("^([0-9]{2})([0-9]{2})([0-9]{2})(?:[.,]?([0-9]{1,9}))?$")

internal fun labCaptureDate(
    dateWithMs: String?,
    date: String?,
    time: String?,
    zone: ZoneId = ZoneId.systemDefault(),
): Long? {
    fun normalize(value: String): String {
        compactLabDate.matchEntire(value)?.let { match ->
            val (year, month, day, hour, minute, second, fraction) = match.destructured
            val clock = if (hour.isEmpty()) "" else "T$hour:$minute:$second" +
                fraction.takeIf(String::isNotEmpty)?.let { ".$it" }.orEmpty()
            return "$year-$month-$day$clock"
        }
        val prefix = labDatePrefix.find(value) ?: return value
        val (year, month, day) = prefix.destructured
        val suffix = value.substring(prefix.value.length).trimStart().replace(',', '.')
        val separator = if (suffix.firstOrNull()?.isDigit() == true) "T" else ""
        return "$year-${month.padStart(2, '0')}-${day.padStart(2, '0')}$separator$suffix"
    }

    fun timestamp(value: String): Long? {
        if (value.isNotEmpty() && value.all(Char::isDigit) && value.length != 10 && value.length != 13) return null
        return parseCameraDate(value, zone)
    }

    fun isDateOnly(value: String) = value.length == 10 && value[4] == '-' && value[7] == '-'

    val precise = normalize(dateWithMs?.trim().orEmpty())
    if (!isDateOnly(precise)) timestamp(precise)?.let { return it }
    val normalized = normalize(date?.trim().orEmpty()).ifEmpty { precise }
    if (!isDateOnly(normalized)) return timestamp(normalized) ?: timestamp(precise)
    val rawClock = time?.trim().orEmpty()
    val clock = compactClock.matchEntire(rawClock)?.let { match ->
        val (hour, minute, second, fraction) = match.destructured
        "$hour:$minute:$second" + fraction.takeIf(String::isNotEmpty)?.let { ".$it" }.orEmpty()
    } ?: rawClock.replace(',', '.')
    if (clock.isNotEmpty()) parseCameraDate("${normalized}T$clock", zone)?.let { return it }
    return timestamp(normalized)
}
