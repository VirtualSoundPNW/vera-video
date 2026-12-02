package org.veraproject.veravideo.domain

import java.time.Instant

/**
 * A video in the catalog, as the UI sees it.
 *
 * Deliberately only what a screen shows: descriptions and tags exist for
 * search and stay in the database, so lists never hold them in memory.
 */
data class Video(
    val videoId: String,
    val title: String,
    val channelId: String,
    val channelTitle: String,
    val publishedAt: Instant,
    val durationSeconds: Int?,
    val thumbnailUrl: String?,
    /** False once YouTube removed it; kept so playlists can say so. */
    val isAvailable: Boolean = true,
)
