package org.veraproject.veravideo.util

import java.time.Duration
import java.time.Instant

/**
 * How long ago the catalog was last refreshed, in the unit a person would say
 * it in. Kept separate from the wording, which lives in string resources, so
 * the thresholds can be tested without Android resources.
 */
sealed interface SyncAge {
    data object JustNow : SyncAge
    data class Minutes(val count: Int) : SyncAge
    data class Hours(val count: Int) : SyncAge
    data class Days(val count: Int) : SyncAge

    /** Long enough ago that a date reads better than a count of days. */
    data class OnDate(val at: Instant) : SyncAge

    companion object {
        /**
         * A time in the future (the clock was set back since the sync) reads as
         * just now rather than as a negative age.
         */
        fun between(syncedAt: Instant, now: Instant): SyncAge {
            val age = Duration.between(syncedAt, now)
            return when {
                age < Duration.ofMinutes(1) -> JustNow
                age < Duration.ofHours(1) -> Minutes(age.toMinutes().toInt())
                age < Duration.ofDays(1) -> Hours(age.toHours().toInt())
                age < Duration.ofDays(7) -> Days(age.toDays().toInt())
                else -> OnDate(syncedAt)
            }
        }
    }
}
