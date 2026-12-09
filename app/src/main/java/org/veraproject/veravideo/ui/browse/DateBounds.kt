package org.veraproject.veravideo.ui.browse

import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.time.ZoneOffset

/**
 * Conversions between the Material date picker and the query's date bounds.
 *
 * The picker speaks in calendar dates encoded as UTC midnight. The user means
 * days in their own time zone, which is also how [org.veraproject.veravideo.util.formatDate]
 * shows the bounds back. Using the picker's UTC midnight as the bound directly
 * would put "From May 1" at 5 pm on Apr 30 in Seattle, and the chip would say
 * "Apr 30". So every conversion goes through a [LocalDate] and an explicit zone.
 */
internal object DateBounds {

    /** The first instant of the picked day in [zone]: an inclusive lower bound. */
    fun lowerBound(pickerMillis: Long, zone: ZoneId): Instant =
        pickerDate(pickerMillis).atStartOfDay(zone).toInstant()

    /** The last instant of the picked day in [zone]: an inclusive upper bound. */
    fun upperBound(pickerMillis: Long, zone: ZoneId): Instant =
        pickerDate(pickerMillis).plusDays(1).atStartOfDay(zone).toInstant().minusMillis(1)

    /** The day [bound] falls on in [zone], in the picker's encoding. */
    fun toPickerMillis(bound: Instant, zone: ZoneId): Long =
        pickerMillis(bound.atZone(zone).toLocalDate())

    /** Today in [zone], in the picker's encoding, for capping selection at today. */
    fun today(now: Instant, zone: ZoneId): Long = toPickerMillis(now, zone)

    private fun pickerDate(pickerMillis: Long): LocalDate =
        Instant.ofEpochMilli(pickerMillis).atZone(ZoneOffset.UTC).toLocalDate()

    private fun pickerMillis(date: LocalDate): Long =
        date.atStartOfDay(ZoneOffset.UTC).toInstant().toEpochMilli()
}
