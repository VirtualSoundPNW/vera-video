package org.veraproject.veravideo.data

import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import org.veraproject.veravideo.data.local.PlaylistDao
import org.veraproject.veravideo.data.local.PlaylistEntity
import org.veraproject.veravideo.domain.Playlist
import org.veraproject.veravideo.domain.PlaylistWithVideos
import org.veraproject.veravideo.domain.Video
import java.time.Instant
import javax.inject.Inject
import javax.inject.Singleton

@Singleton
class PlaylistRepository @Inject constructor(
    private val playlistDao: PlaylistDao,
) {

    fun observePlaylists(): Flow<List<Playlist>> =
        playlistDao.observePlaylists()
            .distinctUntilChanged()
            .map { summaries -> summaries.map { it.toDomain() } }

    /** The playlist's videos in order, unavailable ones included and flagged. */
    fun observePlaylistVideos(playlistId: Long): Flow<List<Video>> =
        playlistDao.observePlaylistVideos(playlistId)
            .distinctUntilChanged()
            .map { items -> items.map { it.toDomain() } }

    fun observePlaylistWithVideos(playlistId: Long): Flow<PlaylistWithVideos?> =
        combine(
            playlistDao.observePlaylist(playlistId),
            observePlaylistVideos(playlistId),
        ) { entity, videos ->
            entity?.let {
                PlaylistWithVideos(
                    playlist = Playlist(
                        id = it.id,
                        name = it.name,
                        createdAt = it.createdAt,
                        updatedAt = it.updatedAt,
                        videoCount = videos.size,
                        thumbnailUrl = videos.firstOrNull()?.thumbnailUrl,
                    ),
                    videos = videos,
                )
            }
        }

    suspend fun create(name: String): Long {
        val now = Instant.now()
        return playlistDao.insertPlaylist(PlaylistEntity(name = name.trim(), createdAt = now, updatedAt = now))
    }

    suspend fun rename(playlistId: Long, name: String) =
        playlistDao.rename(playlistId, name.trim(), Instant.now())

    suspend fun delete(playlistId: Long) = playlistDao.deletePlaylist(playlistId)

    /** Appends [videoId]; false if the playlist already had it. */
    suspend fun addVideo(playlistId: Long, videoId: String): Boolean =
        playlistDao.addVideo(playlistId, videoId, Instant.now())

    suspend fun getName(playlistId: Long): String? = playlistDao.getName(playlistId)

    /** Removes [videoId]; returns the index it was at, or -1 if absent. */
    suspend fun removeVideo(playlistId: Long, videoId: String): Int =
        playlistDao.removeVideo(playlistId, videoId, Instant.now())

    /** Puts a removed video back at [index]; the undo for [removeVideo]. */
    suspend fun restoreVideo(playlistId: Long, videoId: String, index: Int): Boolean =
        playlistDao.insertVideoAt(playlistId, videoId, index, Instant.now())

    /** Moves [videoId] by [offset] places from where it currently is (negative is up). */
    suspend fun moveVideo(playlistId: Long, videoId: String, offset: Int) =
        playlistDao.moveVideoBy(playlistId, videoId, offset, Instant.now())
}
