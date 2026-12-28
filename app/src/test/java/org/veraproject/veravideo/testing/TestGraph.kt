package org.veraproject.veravideo.testing

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.job
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.veraproject.veravideo.data.CatalogRepository
import org.veraproject.veravideo.data.PlaylistRepository
import org.veraproject.veravideo.data.SavedSearchRepository
import org.veraproject.veravideo.data.local.VeraDatabase
import org.veraproject.veravideo.data.local.VideoEntity
import org.veraproject.veravideo.data.local.VideoStatus
import org.veraproject.veravideo.data.prefs.SyncPrefs
import org.veraproject.veravideo.data.remote.CatalogApi
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.ResponseBody.Companion.toResponseBody
import org.veraproject.veravideo.data.remote.CatalogResponseDto
import retrofit2.Response
import java.io.File
import java.io.IOException
import java.time.Instant

/**
 * The real repositories over an in-memory database, for ViewModel tests.
 *
 * The network stub always answers 304 Not Modified, so a sync triggered by a
 * ViewModel leaves the seeded catalog exactly as the test wrote it. (An empty
 * *full* catalog would correctly retire every seeded video.) Set
 * [networkDown] to make it fail like a dropped connection instead.
 */
class TestGraph {
    @Volatile
    var networkDown = false

    /**
     * When set, each catalog request waits for a permit from this channel, so
     * a test can hold a sync in flight. [requests] gets one element as each
     * request arrives.
     */
    @Volatile
    var permits: Channel<Unit>? = null
    val requests = Channel<Unit>(Channel.UNLIMITED)

    val database: VeraDatabase = Room.inMemoryDatabaseBuilder(
        ApplicationProvider.getApplicationContext(),
        VeraDatabase::class.java,
    ).allowMainThreadQueries().build()

    private val dataStoreFile = File.createTempFile("sync_prefs", ".preferences_pb").apply { delete() }

    // A real scope, not a TestScope: DataStore runs an internal actor that
    // must make progress outside runTest's virtual time.
    private val dataStoreScope = CoroutineScope(Dispatchers.IO + SupervisorJob())

    private val api = object : CatalogApi {
        override suspend fun getCatalog(since: String?, ifNoneMatch: String?): Response<CatalogResponseDto> {
            requests.send(Unit)
            permits?.receive()
            if (networkDown) throw IOException("network down")
            return Response.error(
                "".toResponseBody(),
                okhttp3.Response.Builder()
                    .request(Request.Builder().url("http://localhost/catalog").build())
                    .protocol(Protocol.HTTP_1_1)
                    .code(304)
                    .message("Not Modified")
                    .build(),
            )
        }
    }

    val syncPrefs = SyncPrefs(SyncPrefs.createDataStore(dataStoreScope) { dataStoreFile })

    val catalogRepository = CatalogRepository(api, database.videoDao(), syncPrefs)
    val playlistRepository = PlaylistRepository(database.playlistDao())
    val savedSearchRepository = SavedSearchRepository(database.savedSearchDao())

    suspend fun seedVideos(vararg videos: VideoEntity) = database.videoDao().upsertAll(videos.toList())

    private val viewModels = mutableListOf<ViewModel>()

    /** Registers [viewModel] so [close] can stop its coroutines; returns it. */
    fun <T : ViewModel> track(viewModel: T): T = viewModel.also { viewModels += it }

    /**
     * Stops every tracked ViewModel's coroutines and waits for them first.
     * Tests never clear their ViewModels, and one left running can resume on
     * Dispatchers.Main from a DataStore thread while the test resets Main,
     * which fails the next test's setUp ("used concurrently with setting it").
     */
    fun close() {
        runBlocking {
            withTimeout(CLOSE_TIMEOUT_MS) {
                viewModels.forEach { it.viewModelScope.coroutineContext.job.cancelAndJoin() }
            }
        }
        database.close()
        dataStoreScope.cancel()
        dataStoreFile.delete()
    }

    companion object {
        private const val CLOSE_TIMEOUT_MS = 5_000L

        fun video(id: String, title: String = "Video $id", status: String = VideoStatus.ACTIVE) = VideoEntity(
            videoId = id,
            title = title,
            description = "",
            channelId = "UCvera",
            channelTitle = "Vera",
            publishedAt = Instant.parse("2026-01-01T00:00:00Z"),
            durationSeconds = 300,
            thumbnailUrl = null,
            tags = emptyList(),
            status = status,
            updatedAt = Instant.parse("2026-07-01T00:00:00Z"),
        )
    }
}
