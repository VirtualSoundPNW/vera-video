package org.veraproject.veravideo.data.local

import androidx.paging.PagingSource
import androidx.room.Dao
import androidx.room.Query
import androidx.room.RawQuery
import androidx.room.Transaction
import androidx.room.Upsert
import androidx.sqlite.db.SimpleSQLiteQuery
import androidx.sqlite.db.SupportSQLiteQuery
import kotlinx.coroutines.flow.Flow
import org.veraproject.veravideo.domain.SearchQuery
import org.veraproject.veravideo.domain.SortOrder
import java.time.Instant

@Dao
interface VideoDao {

    @Upsert
    suspend fun upsertAll(videos: List<VideoEntity>)

    @Query("SELECT * FROM videos WHERE videoId = :videoId")
    fun observeVideo(videoId: String): Flow<VideoEntity?>

    /**
     * Distinct channels present in the catalog, for the channel filter.
     *
     * One row per channel id, titled as its newest video is. Grouping by the
     * title as well would list a renamed channel twice, with its count split,
     * whenever older rows still carry the old name.
     */
    @Query(
        """
        SELECT v.channelId,
               (SELECT t.channelTitle FROM videos t
                 WHERE t.channelId = v.channelId AND t.status = '${VideoStatus.ACTIVE}'
                 ORDER BY t.publishedAt DESC, t.videoId ASC
                 LIMIT 1) AS channelTitle,
               COUNT(*) AS videoCount
        FROM videos v
        WHERE v.status = '${VideoStatus.ACTIVE}'
        GROUP BY v.channelId
        ORDER BY channelTitle COLLATE NOCASE ASC
        """,
    )
    fun observeChannels(): Flow<List<ChannelSummary>>

    /** What a sync compares against: every local row's id, version and status. */
    @Query("SELECT videoId, updatedAt, status FROM videos")
    suspend fun syncStates(): List<VideoSyncState>

    @Query("SELECT COUNT(*) FROM videos WHERE status = '${VideoStatus.ACTIVE}'")
    suspend fun activeCount(): Int

    @Query("UPDATE videos SET status = :status WHERE videoId IN (:videoIds)")
    suspend fun updateStatus(videoIds: List<String>, status: String)

    /**
     * Drops cached videos that no playlist points at. Referenced rows stay, so
     * clearing the cache can never orphan a playlist entry; the next full sync
     * reconciles their status.
     */
    @Query("DELETE FROM videos WHERE videoId NOT IN (SELECT videoId FROM playlist_items)")
    suspend fun clearUnreferenced()

    /**
     * Search is a raw query because the filters and sort are chosen at runtime;
     * expressing every combination as a static @Query is not practical.
     * [observedEntities] keeps the Flow reactive to writes on both tables.
     */
    @RawQuery(observedEntities = [VideoEntity::class, VideoFtsEntity::class])
    fun searchRaw(query: SupportSQLiteQuery): Flow<List<VideoListItem>>

    @RawQuery(observedEntities = [VideoEntity::class, VideoFtsEntity::class])
    fun searchPagedRaw(query: SupportSQLiteQuery): PagingSource<Int, VideoListItem>

    @RawQuery(observedEntities = [VideoEntity::class, VideoFtsEntity::class])
    fun countRaw(query: SupportSQLiteQuery): Flow<Int>

    /**
     * Every match at once. For small result sets and tests; it runs exactly
     * the SQL [searchPaged] pages through, so tests of one cover the other.
     */
    fun search(query: SearchQuery): Flow<List<VideoListItem>> = searchRaw(buildSearchQuery(query))

    /**
     * Matches a page at a time, for the Browse list: memory stays bounded by
     * the pages near the scroll position however large the catalog grows.
     * The source invalidates itself when either table changes.
     */
    fun searchPaged(query: SearchQuery): PagingSource<Int, VideoListItem> = searchPagedRaw(buildSearchQuery(query))

    /** How many videos [query] matches, without loading them. */
    fun count(query: SearchQuery): Flow<Int> = countRaw(buildSearchQuery(query, countOnly = true))

    /**
     * Writes one catalog response and returns how many videos it retired.
     *
     * One transaction, so a crash cannot leave rows upserted but stale ones
     * still active, and observers re-query once rather than once per step.
     *
     * A full response writes only rows that are new or whose `updatedAt` or
     * `status` differ. The backend advances `updatedAt` only on a real change,
     * and writing everything would rewrite the whole catalog weekly: `@Upsert`
     * runs an INSERT that fails and an UPDATE for every existing row, and each
     * UPDATE makes the FTS triggers delete and reindex the row's text. A delta
     * holds only rows that changed, so all of it is written.
     *
     * A full response lists only what is currently active, so anything active
     * locally that it does not list is gone. [listedIds] is every id the
     * response named, including any dropped for malformed fields: the server
     * still lists those, so they are not retired. Reconciling this way, rather
     * than wiping the table, keeps rows that playlists point at. Deltas carry
     * their own 'removed' rows, so they need no reconciliation.
     */
    @Transaction
    suspend fun applyCatalog(videos: List<VideoEntity>, listedIds: Set<String>, isDelta: Boolean): Int {
        if (isDelta && videos.isEmpty()) return 0

        val local = syncStates().associateBy { it.videoId }
        val changed = if (isDelta) videos else videos.filter { video ->
            val current = local[video.videoId]
            // Compared in millis, the precision Room stores instants at.
            current == null ||
                current.updatedAt.toEpochMilli() != video.updatedAt.toEpochMilli() ||
                current.status != video.status
        }
        upsertAll(changed)
        val newlyRemoved = changed.count { video ->
            video.status == VideoStatus.REMOVED && local[video.videoId]?.status != VideoStatus.REMOVED
        }
        if (isDelta) return newlyRemoved

        val stale = local.values
            .filter { it.status == VideoStatus.ACTIVE && it.videoId !in listedIds }
            .map { it.videoId }
        stale.chunked(SQLITE_VARIABLE_CHUNK).forEach { chunk ->
            updateStatus(chunk, VideoStatus.REMOVED)
        }
        return newlyRemoved + stale.size
    }

    companion object {
        /**
         * SQLite caps host parameters per statement (999 on many Android
         * versions), so `IN (...)` lists are chunked well below it.
         */
        const val SQLITE_VARIABLE_CHUNK = 500

        /** The [VideoListItem] projection, so lists never load descriptions or tags. */
        private const val LIST_COLUMNS =
            "videoId, title, channelId, channelTitle, publishedAt, durationSeconds, thumbnailUrl, status"

        /**
         * Builds the search SQL. Values are always bound, never interpolated.
         *
         * The FTS table is joined only when there is search text: an
         * external-content FTS table cannot be scanned without a MATCH, and
         * browsing with no query must still list everything. The join is on
         * rowid, which the FTS table shares with `videos`.
         */
        internal fun buildSearchQuery(query: SearchQuery, countOnly: Boolean = false): SimpleSQLiteQuery {
            val args = mutableListOf<Any>()
            val where = mutableListOf<String>()

            where += "status = ?"
            args += VideoStatus.ACTIVE

            FtsQuery.sanitize(query.text)?.let { match ->
                where += "rowid IN (SELECT rowid FROM videos_fts WHERE videos_fts MATCH ?)"
                args += match
            }

            query.channelId?.let {
                where += "channelId = ?"
                args += it
            }
            query.minDurationSeconds?.let {
                where += "durationSeconds >= ?"
                args += it
            }
            query.maxDurationSeconds?.let {
                where += "durationSeconds <= ?"
                args += it
            }
            query.publishedAfter?.let {
                where += "publishedAt >= ?"
                args += it.toEpochMilli()
            }
            query.publishedBefore?.let {
                where += "publishedAt <= ?"
                args += it.toEpochMilli()
            }

            val whereSql = where.joinToString(" AND ")
            if (countOnly) {
                return SimpleSQLiteQuery("SELECT COUNT(*) FROM videos WHERE $whereSql", args.toTypedArray())
            }

            // Sort is a fixed expression chosen by enum, never user input. The
            // videoId tiebreaker keeps rows with equal keys (many videos have
            // no duration) from swapping places between emissions.
            val orderBy = when (query.sortOrder) {
                SortOrder.NEWEST -> "publishedAt DESC"
                SortOrder.OLDEST -> "publishedAt ASC"
                SortOrder.LONGEST -> "durationSeconds DESC"
                SortOrder.TITLE -> "title COLLATE NOCASE ASC"
            }

            val sql = "SELECT $LIST_COLUMNS FROM videos WHERE $whereSql ORDER BY $orderBy, videoId ASC"
            return SimpleSQLiteQuery(sql, args.toTypedArray())
        }
    }
}

data class ChannelSummary(
    val channelId: String,
    val channelTitle: String,
    val videoCount: Int,
)

/** A local row's identity and version, for deciding what a sync must write. */
data class VideoSyncState(
    val videoId: String,
    val updatedAt: Instant,
    val status: String,
)
