package org.veraproject.veravideo.testing

import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.Channel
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

    val syncPrefs = SyncPrefs(PreferenceDataStoreFactory.create(scope = dataStoreScope) { dataStoreFile })

    val catalogRepository = CatalogRepository(api, database.videoDao(), syncPrefs)
    val playlistRepository = PlaylistRepository(database.playlistDao())
    val savedSearchRepository = SavedSearchRepository(database.savedSearchDao())

    suspend fun seedVideos(vararg videos: VideoEntity) = database.videoDao().upsertAll(videos.toList())

    fun close() {
        database.close()
        dataStoreScope.cancel()
        dataStoreFile.delete()
    }

    companion object {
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
