package org.veraproject.veravideo.data

import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.edit
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.google.common.truth.Truth.assertThat
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.runTest
import mockwebserver3.MockResponse
import mockwebserver3.MockWebServer
import okhttp3.MediaType.Companion.toMediaType
import org.junit.After
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.veraproject.veravideo.data.local.PlaylistEntity
import org.veraproject.veravideo.data.local.VeraDatabase
import org.veraproject.veravideo.data.local.VideoDao
import org.veraproject.veravideo.data.local.VideoStatus
import org.veraproject.veravideo.data.prefs.SyncPrefs
import org.veraproject.veravideo.data.remote.CatalogApi
import org.veraproject.veravideo.di.AppModule
import org.veraproject.veravideo.domain.SearchQuery
import org.veraproject.veravideo.testing.searchAll
import retrofit2.Retrofit
import retrofit2.converter.kotlinx.serialization.asConverterFactory
import java.io.File
import java.time.Duration
import java.time.Instant

@RunWith(RobolectricTestRunner::class)
class CatalogRepositoryTest {

    private lateinit var server: MockWebServer
    private lateinit var database: VeraDatabase
    private lateinit var videoDao: VideoDao
    private lateinit var repository: CatalogRepository
    private lateinit var dataStoreFile: File
    private lateinit var dataStore: DataStore<Preferences>
    private lateinit var dataStoreScope: CoroutineScope

    @Before
    fun setUp() {
        server = MockWebServer()
        server.start()

        database = Room.inMemoryDatabaseBuilder(
            ApplicationProvider.getApplicationContext(),
            VeraDatabase::class.java,
        ).allowMainThreadQueries().build()
        videoDao = database.videoDao()

        dataStoreFile = File.createTempFile("sync_prefs", ".preferences_pb").apply { delete() }
        // A real scope, not TestScope: DataStore runs an internal actor, and a
        // TestScope's scheduler only advances inside runTest — so its first read
        // would block forever.
        dataStoreScope = CoroutineScope(Dispatchers.IO + SupervisorJob())
        // The production factory, so its corruption handling is tested too.
        dataStore = SyncPrefs.createDataStore(dataStoreScope) { dataStoreFile }

        // The production instance, so lenient-parsing settings are tested too.
        val json = AppModule.provideJson()
        val api = Retrofit.Builder()
            .baseUrl(server.url("/"))
            .addConverterFactory(json.asConverterFactory("application/json".toMediaType()))
            .build()
            .create(CatalogApi::class.java)

        repository = CatalogRepository(api, videoDao, SyncPrefs(dataStore))
    }

    @After
    fun tearDown() {
        server.close()
        database.close()
        dataStoreScope.cancel()
        dataStoreFile.delete()
    }

    private fun catalogJson(
        videos: String,
        cursor: String = "2026-07-01T00:00:00Z",
        delta: Boolean = false,
        hasMore: Boolean = false,
    ) = """
        {
          "generatedAt": "2026-07-01T00:00:00Z",
          "cursor": "$cursor",
          "delta": $delta,
          "hasMore": $hasMore,
          "count": 0,
          "videos": [$videos]
        }
    """.trimIndent()

    private fun videoJson(
        id: String,
        title: String = "Video $id",
        status: String = "active",
        updatedAt: String = "2026-07-01T00:00:00Z",
    ) = """
        {
          "videoId": "$id",
          "title": "$title",
          "description": "",
          "channelId": "UCvera",
          "channelTitle": "Vera",
          "publishedAt": "2026-05-01T00:00:00Z",
          "durationSeconds": 200,
          "thumbnailUrl": null,
          "tags": [],
          "status": "$status",
          "updatedAt": "$updatedAt"
        }
    """.trimIndent()

    private fun enqueue(body: String, code: Int = 200, etag: String? = null) {
        val builder = MockResponse.Builder().code(code).body(body)
        etag?.let { builder.addHeader("ETag", it) }
        server.enqueue(builder.build())
    }

    private suspend fun storedIds() = videoDao.searchAll(SearchQuery()).map { it.videoId }

    @Test
    fun `stores videos from a full sync`() = runTest {
        enqueue(catalogJson(listOf(videoJson("a"), videoJson("b")).joinToString(",")))

        val result = repository.sync()

        assertThat(result).isInstanceOf(SyncResult.Updated::class.java)
        assertThat(storedIds()).containsExactly("a", "b")
    }

    @Test
    fun `first sync requests the whole catalog with no cursor`() = runTest {
        enqueue(catalogJson(videoJson("a")))

        repository.sync()

        val request = server.takeRequest()
        assertThat(request.url.queryParameter("since")).isNull()
    }

    @Test
    fun `a later sync sends the stored cursor and etag`() = runTest {
        enqueue(catalogJson(videoJson("a"), cursor = "2026-07-05T00:00:00Z"), etag = "W/\"1\"")
        repository.sync()
        server.takeRequest()

        enqueue(catalogJson("", delta = true))
        repository.sync()

        val second = server.takeRequest()
        assertThat(second.url.queryParameter("since")).isEqualTo("2026-07-05T00:00:00Z")
        assertThat(second.headers["If-None-Match"]).isEqualTo("W/\"1\"")
    }

    @Test
    fun `a 304 reports not modified and keeps the catalog`() = runTest {
        enqueue(catalogJson(videoJson("a")), etag = "W/\"1\"")
        repository.sync()
        server.takeRequest()

        enqueue("", code = 304)
        val result = repository.sync()

        assertThat(result).isEqualTo(SyncResult.NotModified)
        assertThat(storedIds()).containsExactly("a")
    }

    // A full response lists only active videos, so anything active locally but
    // missing from it is gone. Reconciling this way (rather than wiping the
    // table) is what keeps playlist entries alive.
    @Test
    fun `a full sync retires videos the server no longer lists`() = runTest {
        enqueue(catalogJson(listOf(videoJson("a"), videoJson("b")).joinToString(",")))
        repository.sync()

        enqueue(catalogJson(videoJson("a")))
        val result = repository.sync()

        assertThat(storedIds()).containsExactly("a")
        assertThat(videoDao.observeVideo("b").first()!!.status).isEqualTo(VideoStatus.REMOVED)
        assertThat((result as SyncResult.Updated).removed).isEqualTo(1)
    }

    @Test
    fun `a full sync does not delete rows so playlists keep their entries`() = runTest {
        enqueue(catalogJson(videoJson("b")))
        repository.sync()

        enqueue(catalogJson(videoJson("a")))
        repository.sync()

        // Still present, just not active.
        assertThat(videoDao.observeVideo("b").first()).isNotNull()
    }

    @Test
    fun `a delta applies removals without touching untouched videos`() = runTest {
        enqueue(catalogJson(listOf(videoJson("a"), videoJson("b")).joinToString(",")))
        repository.sync()
        server.takeRequest()

        enqueue(catalogJson(videoJson("b", status = "removed"), delta = true))
        repository.sync()

        assertThat(storedIds()).containsExactly("a")
        assertThat(videoDao.observeVideo("b").first()!!.status).isEqualTo(VideoStatus.REMOVED)
    }

    @Test
    fun `a delta does not retire videos merely absent from it`() = runTest {
        enqueue(catalogJson(listOf(videoJson("a"), videoJson("b")).joinToString(",")))
        repository.sync()

        enqueue(catalogJson(videoJson("a", title = "Retitled"), delta = true))
        repository.sync()

        // "b" was not in the delta, which means unchanged — not removed.
        assertThat(storedIds()).containsExactly("a", "b")
    }

    @Test
    fun `a delta updates metadata in place`() = runTest {
        enqueue(catalogJson(videoJson("a", title = "Old")))
        repository.sync()

        enqueue(catalogJson(videoJson("a", title = "New"), delta = true))
        repository.sync()

        assertThat(videoDao.observeVideo("a").first()!!.title).isEqualTo("New")
    }

    @Test
    fun `a server error is reported and leaves the catalog intact`() = runTest {
        enqueue(catalogJson(videoJson("a")))
        repository.sync()

        enqueue("", code = 500)
        val result = repository.sync()

        assertThat(result).isInstanceOf(SyncResult.Failed::class.java)
        assertThat(storedIds()).containsExactly("a")
    }

    // Network failure must not throw: the local catalog is still usable and the
    // caller decides whether to surface it.
    @Test
    fun `a connection failure is reported rather than thrown`() = runTest {
        server.close()

        val result = repository.sync()

        assertThat(result).isInstanceOf(SyncResult.Failed::class.java)
    }

    @Test
    fun `malformed timestamps drop the video instead of dating it to the epoch`() = runTest {
        val bad = """
            {
              "videoId": "bad", "title": "Bad", "description": "",
              "channelId": "UCvera", "channelTitle": "Vera",
              "publishedAt": "not-a-date", "durationSeconds": 200,
              "thumbnailUrl": null, "tags": [], "status": "active",
              "updatedAt": "2026-07-01T00:00:00Z"
            }
        """.trimIndent()
        enqueue(catalogJson(listOf(videoJson("good"), bad).joinToString(",")))

        repository.sync()

        assertThat(storedIds()).containsExactly("good")
    }

    @Test
    fun `clearing the cache empties the catalog and forces a full resync`() = runTest {
        enqueue(catalogJson(videoJson("a"), cursor = "2026-07-05T00:00:00Z"))
        repository.sync()
        server.takeRequest()

        repository.clearCache()
        assertThat(storedIds()).isEmpty()

        enqueue(catalogJson(videoJson("a")))
        repository.sync()

        assertThat(server.takeRequest().url.queryParameter("since")).isNull()
    }

    // Deleting a video row a playlist points at would orphan the entry: the
    // detail screen's join would hide it while the list still counted it.
    @Test
    fun `clearing the cache keeps videos that a playlist references`() = runTest {
        enqueue(catalogJson(listOf(videoJson("a"), videoJson("b")).joinToString(",")))
        repository.sync()
        val playlists = database.playlistDao()
        val playlistId = playlists.insertPlaylist(PlaylistEntity(name = "Mine", createdAt = EPOCH, updatedAt = EPOCH))
        playlists.addVideo(playlistId, "b", EPOCH)

        repository.clearCache()

        assertThat(videoDao.observeVideo("a").first()).isNull()
        assertThat(videoDao.observeVideo("b").first()).isNotNull()
        assertThat(playlists.observePlaylistVideos(playlistId).first().map { it.videoId }).containsExactly("b")
    }

    // A captive portal answers every request with its own HTML login page and
    // a 200. That is not an IOException, and it must not crash the app.
    @Test
    fun `a body that is not the catalog is reported rather than thrown`() = runTest {
        enqueue("<html><body>Sign in to Wi-Fi</body></html>")

        val result = repository.sync()

        assertThat(result).isInstanceOf(SyncResult.Failed::class.java)
    }

    @Test
    fun `a response missing required fields is reported rather than thrown`() = runTest {
        enqueue("{}")

        val result = repository.sync()

        assertThat(result).isInstanceOf(SyncResult.Failed::class.java)
    }

    // A 304 should repeat the ETag but need not. If dropping it also dropped
    // ours, every other sync would be a full download instead of a 304.
    @Test
    fun `a 304 without an etag keeps the stored one`() = runTest {
        enqueue(catalogJson(videoJson("a")), etag = "W/\"1\"")
        repository.sync()
        server.takeRequest()

        enqueue("", code = 304)
        repository.sync()
        server.takeRequest()

        enqueue("", code = 304)
        repository.sync()

        assertThat(server.takeRequest().headers["If-None-Match"]).isEqualTo("W/\"1\"")
    }

    // Launch, pull-to-refresh and the worker can all sync at once. Run in
    // parallel, both would request without a cursor and race to record theirs.
    @Test
    fun `concurrent syncs run one after the other`() = runTest {
        enqueue(catalogJson(videoJson("a"), cursor = "2026-07-05T00:00:00Z"))
        enqueue(catalogJson("", delta = true))

        listOf(async { repository.sync() }, async { repository.sync() }).awaitAll()

        assertThat(server.takeRequest().url.queryParameter("since")).isNull()
        assertThat(server.takeRequest().url.queryParameter("since")).isEqualTo("2026-07-05T00:00:00Z")
    }

    @Test
    fun `an automatic refresh is skipped when the last sync is recent`() = runTest {
        enqueue(catalogJson(videoJson("a")))
        repository.sync()

        val result = repository.syncIfStale(Duration.ofHours(1))

        assertThat(result).isEqualTo(SyncResult.Skipped)
        assertThat(server.requestCount).isEqualTo(1)
    }

    @Test
    fun `an automatic refresh syncs when the last sync is old`() = runTest {
        enqueue(catalogJson(videoJson("a")))
        repository.sync()

        enqueue(catalogJson("", delta = true))
        val result = repository.syncIfStale(Duration.ZERO)

        assertThat(result).isInstanceOf(SyncResult.Updated::class.java)
        assertThat(server.requestCount).isEqualTo(2)
    }

    // Deltas never re-send a row the app missed, so a periodic full fetch is
    // the safety net that reconciles the local copy.
    @Test
    fun `a week after the last full sync the next sync fetches everything`() = runTest {
        enqueue(catalogJson(videoJson("a"), cursor = "2026-07-05T00:00:00Z"), etag = "W/\"1\"")
        repository.sync()
        server.takeRequest()
        dataStore.edit { prefs ->
            prefs[SyncPrefs.KEY_LAST_FULL_SYNC_AT] = Instant.now().minus(Duration.ofDays(8)).toEpochMilli()
        }

        enqueue(catalogJson(videoJson("a")))
        repository.sync()

        val request = server.takeRequest()
        assertThat(request.url.queryParameter("since")).isNull()
        assertThat(request.headers["If-None-Match"]).isNull()
    }

    // A full catalog lists every active video, so an empty one would retire
    // them all, with the next full sync that could undo it a week away.
    @Test
    fun `an empty full catalog is refused when the local one has videos`() = runTest {
        enqueue(catalogJson(listOf(videoJson("a"), videoJson("b")).joinToString(",")))
        repository.sync()
        server.takeRequest()
        dataStore.edit { it.remove(SyncPrefs.KEY_LAST_FULL_SYNC_AT) }

        enqueue(catalogJson(""))
        val result = repository.sync()

        assertThat(result).isInstanceOf(SyncResult.Failed::class.java)
        assertThat(storedIds()).containsExactly("a", "b")
        server.takeRequest()

        // Nothing was recorded, so the next sync tries a full fetch again.
        enqueue(catalogJson(videoJson("a")))
        repository.sync()
        assertThat(server.takeRequest().url.queryParameter("since")).isNull()
    }

    @Test
    fun `an empty full catalog is accepted on a first sync`() = runTest {
        enqueue(catalogJson(""))

        val result = repository.sync()

        assertThat(result).isInstanceOf(SyncResult.Updated::class.java)
    }

    // The backend pages deltas at about 2,000 rows. Taking one page per sync
    // would leave the app days behind after a large backend change.
    @Test
    fun `a paged delta is followed to the end in one sync`() = runTest {
        enqueue(catalogJson(videoJson("a"), cursor = "2026-07-05T00:00:00Z"))
        repository.sync()
        server.takeRequest()

        enqueue(catalogJson(videoJson("b"), cursor = "2026-07-06T00:00:00Z", delta = true, hasMore = true))
        enqueue(catalogJson(videoJson("c"), cursor = "2026-07-07T00:00:00Z", delta = true))
        val result = repository.sync()

        assertThat(server.takeRequest().url.queryParameter("since")).isEqualTo("2026-07-05T00:00:00Z")
        assertThat(server.takeRequest().url.queryParameter("since")).isEqualTo("2026-07-06T00:00:00Z")
        assertThat(storedIds()).containsExactly("a", "b", "c")
        assertThat((result as SyncResult.Updated).upserted).isEqualTo(2)
        assertThat(SyncPrefs(dataStore).current().cursor).isEqualTo("2026-07-07T00:00:00Z")
    }

    @Test
    fun `a failed later page keeps the progress of earlier ones`() = runTest {
        enqueue(catalogJson(videoJson("a"), cursor = "2026-07-05T00:00:00Z"))
        repository.sync()

        enqueue(catalogJson(videoJson("b"), cursor = "2026-07-06T00:00:00Z", delta = true, hasMore = true))
        enqueue("", code = 500)
        val result = repository.sync()

        assertThat(result).isInstanceOf(SyncResult.Failed::class.java)
        assertThat(storedIds()).containsExactly("a", "b")
        assertThat(SyncPrefs(dataStore).current().cursor).isEqualTo("2026-07-06T00:00:00Z")
    }

    // The server still lists a video whose fields did not parse, so it has not
    // gone anywhere: retiring it would hide it from Browse and its playlists.
    @Test
    fun `a full sync keeps a video the server listed but the app could not parse`() = runTest {
        enqueue(catalogJson(listOf(videoJson("a"), videoJson("b")).joinToString(",")))
        repository.sync()

        val malformedB = videoJson("b").replace("\"2026-05-01T00:00:00Z\"", "\"not-a-date\"")
        enqueue(catalogJson(listOf(videoJson("a"), malformedB).joinToString(",")))
        val result = repository.sync()

        assertThat(storedIds()).containsExactly("a", "b")
        assertThat((result as SyncResult.Updated).removed).isEqualTo(0)
    }

    // Without a corruption handler, every read and edit of a corrupt file
    // throws: every sync fails, and nothing ever rewrites the file.
    @Test
    fun `a corrupt sync prefs file is replaced rather than failing every sync`() = runTest {
        dataStoreFile.writeBytes(byteArrayOf(-1, -1, -1, -1, -1, -1))

        enqueue(catalogJson(videoJson("a"), cursor = "2026-07-05T00:00:00Z"))
        val result = repository.sync()

        assertThat(result).isInstanceOf(SyncResult.Updated::class.java)
        assertThat(server.takeRequest().url.queryParameter("since")).isNull()
        assertThat(SyncPrefs(dataStore).current().cursor).isEqualTo("2026-07-05T00:00:00Z")
    }

    private companion object {
        val EPOCH: Instant = Instant.EPOCH
    }

    // The Browse status line reads this, so it must move on success (a 304
    // included) and stay put when a sync fails.
    @Test
    fun `the last sync time advances on success and not on failure`() = runTest {
        assertThat(repository.lastSyncedAt.first()).isNull()

        enqueue(catalogJson(videoJson("a")), etag = "\"v1\"")
        repository.sync()
        val first = repository.lastSyncedAt.first()
        assertThat(first).isNotNull()

        enqueue("", code = 500)
        repository.sync()
        assertThat(repository.lastSyncedAt.first()).isEqualTo(first)

        // Backdate it, so the 304 visibly moves it forward.
        val longAgo = Instant.parse("2026-01-01T00:00:00Z")
        dataStore.edit { it[SyncPrefs.KEY_LAST_SYNCED_AT] = longAgo.toEpochMilli() }
        enqueue("", code = 304)
        repository.sync()
        assertThat(repository.lastSyncedAt.first()).isGreaterThan(longAgo)
    }
}
