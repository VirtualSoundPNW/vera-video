package org.veraproject.veravideo.util

import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.time.format.FormatStyle
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap

/** "3:42", or "1:02:03" once there is an hour. Null duration renders as an em dash. */
fun formatDuration(seconds: Int?): String {
    if (seconds == null || seconds < 0) return "—"

    val hours = seconds / 3600
    val minutes = (seconds % 3600) / 60
    val secs = seconds % 60

    // Locale.US, not the default: these are clock-style numerals, and a locale
    // with non-Latin digits would render a duration the player cannot echo.
    return if (hours > 0) {
        String.format(Locale.US, "%d:%02d:%02d", hours, minutes, secs)
    } else {
        String.format(Locale.US, "%d:%02d", minutes, secs)
    }
}

/**
 * The date as the user's locale writes it ("May 1, 2026", "1 May 2026",
 * "1 mai 2026"), rather than one fixed pattern for every locale.
 *
 * Formatters are cached per (locale, zone) rather than held in one static
 * field: the user can change locale while the app is running, and a captured
 * `Locale.getDefault()` would keep formatting dates in the old one. The cache
 * matters because list rows call this on every composition.
 */
fun formatDate(
    instant: Instant,
    zone: ZoneId = ZoneId.systemDefault(),
    locale: Locale = Locale.getDefault(),
): String = dateFormatters
    .getOrPut(locale to zone) {
        DateTimeFormatter.ofLocalizedDate(FormatStyle.MEDIUM).withLocale(locale).withZone(zone)
    }
    .format(instant)

private val dateFormatters = ConcurrentHashMap<Pair<Locale, ZoneId>, DateTimeFormatter>()
