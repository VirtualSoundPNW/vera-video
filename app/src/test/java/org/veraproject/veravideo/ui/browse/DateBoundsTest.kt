package org.veraproject.veravideo.ui.browse

import com.google.common.truth.Truth.assertThat
import org.junit.Test
import org.veraproject.veravideo.util.formatDate
import java.time.Instant
import java.time.ZoneId
import java.time.ZoneOffset
import java.util.Locale

/**
 * The picker hands back UTC midnight; the user means a day where they are.
 * Seattle is the app's home audience and sits west of UTC, which is where
 * treating the picker value as an instant goes wrong.
 */
class DateBoundsTest {

    private val seattle = ZoneId.of("America/Los_Angeles")
    private val tokyo = ZoneId.of("Asia/Tokyo")

    /** How the picker encodes a calendar date. */
    private fun picked(date: String) = Instant.parse("${date}T00:00:00Z").toEpochMilli()

    @Test
    fun `a lower bound starts at local midnight of the picked day`() {
        assertThat(DateBounds.lowerBound(picked("2026-05-01"), seattle))
            .isEqualTo(Instant.parse("2026-05-01T07:00:00Z"))
    }

    @Test
    fun `an upper bound covers the whole local day`() {
        assertThat(DateBounds.upperBound(picked("2026-05-31"), seattle))
            .isEqualTo(Instant.parse("2026-06-01T06:59:59.999Z"))
    }

    @Test
    fun `a picked day is displayed as that same day`() {
        val after = DateBounds.lowerBound(picked("2026-05-01"), seattle)
        val before = DateBounds.upperBound(picked("2026-05-31"), seattle)

        assertThat(formatDate(after, seattle, Locale.US)).isEqualTo("May 1, 2026")
        assertThat(formatDate(before, seattle, Locale.US)).isEqualTo("May 31, 2026")
    }

    @Test
    fun `bounds convert back to the day that was picked`() {
        for (zone in listOf(seattle, tokyo, ZoneOffset.UTC)) {
            val day = picked("2026-05-01")
            assertThat(DateBounds.toPickerMillis(DateBounds.lowerBound(day, zone), zone)).isEqualTo(day)
            assertThat(DateBounds.toPickerMillis(DateBounds.upperBound(day, zone), zone)).isEqualTo(day)
        }
    }

    @Test
    fun `a day that starts daylight saving time is still a whole day`() {
        // Clocks jump from 2:00 to 3:00 on 8 March 2026 in Seattle: a 23-hour day.
        val start = DateBounds.lowerBound(picked("2026-03-08"), seattle)
        val end = DateBounds.upperBound(picked("2026-03-08"), seattle)

        assertThat(start).isEqualTo(Instant.parse("2026-03-08T08:00:00Z"))
        assertThat(end).isEqualTo(Instant.parse("2026-03-09T06:59:59.999Z"))
    }

    @Test
    fun `today is the local date, not the UTC one`() {
        // 6 pm on 1 May in Seattle is already 2 May in UTC.
        val evening = Instant.parse("2026-05-02T01:00:00Z")
        assertThat(DateBounds.today(evening, seattle)).isEqualTo(picked("2026-05-01"))

        // 8 am on 2 May in Tokyo is still 1 May in UTC.
        val morning = Instant.parse("2026-05-01T23:00:00Z")
        assertThat(DateBounds.today(morning, tokyo)).isEqualTo(picked("2026-05-02"))
    }
}
