package org.veraproject.veravideo.data

import android.database.SQLException
import android.util.Log
import androidx.paging.Pager
import androidx.paging.PagingConfig
import androidx.paging.PagingData
import androidx.paging.map
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.SerializationException
import org.veraproject.veravideo.data.local.ChannelSummary
import org.veraproject.veravideo.data.local.VideoDao
import org.veraproject.veravideo.data.prefs.SyncPrefs
import org.veraproject.veravideo.data.remote.CatalogApi
import org.veraproject.veravideo.domain.SearchQuery
import org.veraproject.veravideo.domain.Video
import java.io.IOException
import java.time.Duration
import java.time.Instant
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Paging for the Browse list. Only pages near what is on screen are held: 40
 * rows per load, and at most 200 in memory, with pages far from the scroll
 * position dropped and reloaded on return. maxSize must be at least
 * pageSize + 2 × prefetchDistance (which defaults to pageSize).
 */
internal val CATALOG_PAGING_CONFIG = PagingConfig(pageSize = 40, enablePlaceholders = false, maxSize = 200)

sealed interface SyncResult {
    data class Updated(val upserted: Int, val removed: Int) : SyncResult
    data object NotModified : SyncResult

    /** [CatalogRepository.syncIfStale] found the last sync recent enough. */
    data object Skipped : SyncResult
    data class Failed(val cause: Throwable) : SyncResult
}

/**
 * Owns the local catalog and its synchronization with vera-video-backend.
 *
 * Reads always come from Room, so the app works offline and search is instant;
 * the network only ever refreshes that local copy.
 */
@Singleton
class CatalogRepository @Inject constructor(
    private val api: CatalogApi,
    private val videoDao: VideoDao,
    private val syncPrefs: SyncPrefs,
) {
    /**
     * Serializes syncs. The Browse screen, pull-to-refresh and the periodic
     * worker can all ask at once; run concurrently, they would read the same
     * cursor and race to record theirs, and a full sync finishing after a
     * delta could rewind it.
     */
    private val syncMutex = Mutex()

    /** Search results a page at a time; see [CATALOG_PAGING_CONFIG]. */
    fun pagedVideos(query: SearchQuery): Flow<PagingData<Video>> =
        Pager(
            config = CATALOG_PAGING_CONFIG,
            pagingSourceFactory = { videoDao.searchPaged(query) },
        ).flow.map { page -> page.map { it.toDomain() } }

    /** How many videos [query] matches, counted in SQL. */
    fun observeMatchCount(query: SearchQuery): Flow<Int> =
        videoDao.count(query).distinctUntilChanged()

    fun observeVideo(videoId: String): Flow<Video?> =
        videoDao.observeVideo(videoId).map { it?.toDomain() }

    fun observeChannels(): Flow<List<ChannelSummary>> = videoDao.observeChannels().distinctUntilChanged()

    /** When the catalog was last confirmed current; null if it never has been. */
    val lastSyncedAt: Flow<Instant?> get() = syncPrefs.lastSyncedAt

    /**
     * Pull changes from the backend.
     *
     * Uses the stored cursor for a delta and the stored ETag to short-circuit
     * on 304, except every [FULL_SYNC_INTERVAL], when it fetches the whole
     * catalog: deltas never re-send a row the app missed (one dropped for a
     * malformed date, say), and a full response reconciles that.
     *
     * A delta that the backend paged (`hasMore`) is followed to the end, up to
     * [MAX_DELTA_PAGES] requests, recording progress after each page.
     *
     * Failure is reported, not thrown: the local catalog is still perfectly
     * usable and callers decide whether to surface it. That includes a body
     * that is not the catalog at all, such as a captive portal's login page,
     * and a full catalog that came back empty (see [syncLocked]).
     */
    suspend fun sync(): SyncResult = syncMutex.withLock { syncLocked() }

    /**
     * [sync], unless the last successful one finished within [maxAge]. For
     * automatic refreshes, so that opening a screen does not hit the network
     * every time.
     */
    suspend fun syncIfStale(maxAge: Duration): SyncResult = syncMutex.withLock {
        val last = syncPrefs.current().lastSyncedAt
        if (last != null && Duration.between(last, Instant.now()) < maxAge) {
            SyncResult.Skipped
        } else {
            syncLocked()
        }
    }

    private suspend fun syncLocked(): SyncResult = try {
        val state = syncPrefs.current()
        val now = Instant.now()
        val forceFull = state.lastFullSyncAt == null ||
            Duration.between(state.lastFullSyncAt, now) >= FULL_SYNC_INTERVAL
        var cursor = if (forceFull) null else state.cursor
        var etag = if (forceFull) null else state.etag
        var upserted = 0
        var removed = 0
        var pages = 0

        while (true) {
            val response = api.getCatalog(since = cursor, ifNoneMatch = etag)

            if (response.code() == HTTP_NOT_MODIFIED) {
                // A 304 should repeat the ETag but need not; one that omits it
                // still means our copy is current, so keep the one we sent.
                syncPrefs.recordSync(cursor, response.headers()[HEADER_ETAG] ?: etag, now, full = false)
                return if (pages == 0) SyncResult.NotModified else SyncResult.Updated(upserted, removed)
            }
            if (!response.isSuccessful) {
                return SyncResult.Failed(IOException("catalog sync failed: HTTP ${response.code()}"))
            }
            val body = response.body() ?: return SyncResult.Failed(IOException("catalog sync returned no body"))

            // A full catalog lists every active video, so an empty one would
            // retire the whole local catalog, and the next full sync that could
            // undo it is a week away. An empty catalog is far likelier to be a
            // backend fault (a redeploy onto an empty database) than the truth.
            if (!body.delta && body.videos.isEmpty() && videoDao.activeCount() > 0) {
                return SyncResult.Failed(IOException("full catalog came back empty; keeping the local copy"))
            }

            val videos = body.videos.mapNotNull { it.toEntity() }
            if (videos.size < body.videos.size) {
                val dropped = body.videos.map { it.videoId } - videos.map { it.videoId }.toSet()
                Log.w(TAG, "dropped ${dropped.size} video(s) with malformed timestamps: $dropped")
            }
            val listedIds = body.videos.mapTo(HashSet()) { it.videoId }
            removed += videoDao.applyCatalog(videos, listedIds, isDelta = body.delta)
            upserted += videos.size
            pages++

            cursor = body.cursor ?: cursor
            etag = response.headers()[HEADER_ETAG]
            syncPrefs.recordSync(cursor, etag, now, full = !body.delta)

            if (!body.delta || !body.hasMore) break
            if (pages >= MAX_DELTA_PAGES) {
                Log.w(TAG, "delta still has more after $pages pages; the next sync continues from the cursor")
                break
            }
        }
        SyncResult.Updated(upserted = upserted, removed = removed)
    } catch (e: IOException) {
        SyncResult.Failed(e)
    } catch (e: retrofit2.HttpException) {
        SyncResult.Failed(e)
    } catch (e: SerializationException) {
        SyncResult.Failed(e)
    } catch (e: SQLException) {
        // The parent of android.database.sqlite.SQLiteException: on Android,
        // the SQLiteException Room raises itself is a typealias for this class.
        SyncResult.Failed(e)
    }

    /**
     * Drops the cached catalog and forces the next sync to fetch everything.
     * Videos that a playlist points at are kept, so no entry is orphaned.
     */
    suspend fun clearCache() = syncMutex.withLock {
        videoDao.clearUnreferenced()
        syncPrefs.reset()
    }

    private companion object {
        const val TAG = "CatalogRepository"
        const val HTTP_NOT_MODIFIED = 304
        const val HEADER_ETAG = "ETag"

        /**
         * Pages one sync follows. The backend pages deltas at about 2,000
         * rows, so this covers a change to the whole catalog several times over.
         */
        const val MAX_DELTA_PAGES = 10

        /** How often a full catalog replaces deltas, as a reconciliation safety net. */
        val FULL_SYNC_INTERVAL: Duration = Duration.ofDays(7)
    }
}
