package org.veraproject.veravideo.util

import com.google.common.truth.Truth.assertThat
import org.junit.Test
import java.time.Duration
import java.time.Instant

class SyncAgeTest {

    private val now = Instant.parse("2026-12-02T18:00:00Z")

    private fun ageAfter(elapsed: Duration) = SyncAge.between(now.minus(elapsed), now)

    @Test
    fun `under a minute is just now`() {
        assertThat(ageAfter(Duration.ofSeconds(59))).isEqualTo(SyncAge.JustNow)
    }

    @Test
    fun `minutes are whole and rounded down`() {
        assertThat(ageAfter(Duration.ofMinutes(1))).isEqualTo(SyncAge.Minutes(1))
        assertThat(ageAfter(Duration.ofSeconds(59 * 60 + 59))).isEqualTo(SyncAge.Minutes(59))
    }

    @Test
    fun `an hour or more counts hours`() {
        assertThat(ageAfter(Duration.ofHours(1))).isEqualTo(SyncAge.Hours(1))
        assertThat(ageAfter(Duration.ofMinutes(23 * 60 + 59))).isEqualTo(SyncAge.Hours(23))
    }

    @Test
    fun `a day or more counts days`() {
        assertThat(ageAfter(Duration.ofDays(1))).isEqualTo(SyncAge.Days(1))
        assertThat(ageAfter(Duration.ofHours(7 * 24 - 1))).isEqualTo(SyncAge.Days(6))
    }

    @Test
    fun `a week or more shows the date`() {
        val syncedAt = now.minus(Duration.ofDays(7))

        assertThat(SyncAge.between(syncedAt, now)).isEqualTo(SyncAge.OnDate(syncedAt))
    }

    // The clock can be set back after a sync; a negative age must not render
    // as "-5 minutes ago".
    @Test
    fun `a sync time in the future reads as just now`() {
        assertThat(SyncAge.between(now.plus(Duration.ofMinutes(5)), now)).isEqualTo(SyncAge.JustNow)
    }
}
