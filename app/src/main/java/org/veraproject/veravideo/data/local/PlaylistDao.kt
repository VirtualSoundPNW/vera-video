package org.veraproject.veravideo.data.local

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import androidx.room.Transaction
import kotlinx.coroutines.flow.Flow
import java.time.Instant

/** A playlist row plus the derived fields the list UI needs. */
data class PlaylistSummary(
    val id: Long,
    val name: String,
    val createdAt: Instant,
    val updatedAt: Instant,
    val videoCount: Int,
    val thumbnailUrl: String?,
)

@Dao
interface PlaylistDao {

    /**
     * Playlists with their size and cover image. The cover is the thumbnail of
     * the lowest-positioned item, resolved in SQL so the list does not have to
     * load every playlist's videos.
     *
     * The count joins `videos` exactly as [observePlaylistVideos] does, so the
     * list and the detail screen always agree on how many entries there are.
     */
    @Query(
        """
        SELECT p.id, p.name, p.createdAt, p.updatedAt,
               (SELECT COUNT(*)
                  FROM playlist_items i
                  JOIN videos v ON v.videoId = i.videoId
                 WHERE i.playlistId = p.id) AS videoCount,
               (SELECT v.thumbnailUrl
                  FROM playlist_items i
                  JOIN videos v ON v.videoId = i.videoId
                 WHERE i.playlistId = p.id
                 ORDER BY i.position ASC
                 LIMIT 1) AS thumbnailUrl
        FROM playlists p
        ORDER BY p.updatedAt DESC
        """,
    )
    fun observePlaylists(): Flow<List<PlaylistSummary>>

    @Query("SELECT * FROM playlists WHERE id = :playlistId")
    fun observePlaylist(playlistId: Long): Flow<PlaylistEntity?>

    @Query("SELECT name FROM playlists WHERE id = :playlistId")
    suspend fun getName(playlistId: Long): String?

    /**
     * The playlist's videos in order, with their status.
     *
     * This is an INNER JOIN: an entry whose video row is missing has nothing to
     * render. That cannot normally happen, because video rows are never deleted
     * while a playlist references them; videos that YouTube removed stay with
     * status 'removed', so their entries survive and the UI marks them
     * unavailable.
     */
    @Query(
        """
        SELECT v.videoId, v.title, v.channelId, v.channelTitle, v.publishedAt,
               v.durationSeconds, v.thumbnailUrl, v.status
        FROM playlist_items i
        JOIN videos v ON v.videoId = i.videoId
        WHERE i.playlistId = :playlistId
        ORDER BY i.position ASC
        """,
    )
    fun observePlaylistVideos(playlistId: Long): Flow<List<VideoListItem>>

    @Insert
    suspend fun insertPlaylist(playlist: PlaylistEntity): Long

    @Query("UPDATE playlists SET name = :name, updatedAt = :now WHERE id = :playlistId")
    suspend fun rename(playlistId: Long, name: String, now: Instant)

    @Query("DELETE FROM playlists WHERE id = :playlistId")
    suspend fun deletePlaylist(playlistId: Long)

    @Query("UPDATE playlists SET updatedAt = :now WHERE id = :playlistId")
    suspend fun touch(playlistId: Long, now: Instant)

    @Query("SELECT COALESCE(MAX(position), -1) FROM playlist_items WHERE playlistId = :playlistId")
    suspend fun maxPosition(playlistId: Long): Int

    /** Returns the new rowid, or -1 when the video was already in the playlist. */
    @Insert(onConflict = OnConflictStrategy.IGNORE)
    suspend fun insertItem(item: PlaylistItemEntity): Long

    @Query("DELETE FROM playlist_items WHERE playlistId = :playlistId AND videoId = :videoId")
    suspend fun deleteItem(playlistId: Long, videoId: String)

    @Query("SELECT videoId FROM playlist_items WHERE playlistId = :playlistId ORDER BY position ASC")
    suspend fun orderedVideoIds(playlistId: Long): List<String>

    @Query("UPDATE playlist_items SET position = :position WHERE playlistId = :playlistId AND videoId = :videoId")
    suspend fun setPosition(playlistId: Long, videoId: String, position: Int)

    /**
     * Append a video, ignoring a video already present so that adding twice is
     * harmless rather than a constraint crash. Returns false when it was
     * already there.
     */
    @Transaction
    suspend fun addVideo(playlistId: Long, videoId: String, now: Instant): Boolean {
        val inserted = insertItem(PlaylistItemEntity(playlistId, videoId, maxPosition(playlistId) + 1)) != -1L
        if (inserted) touch(playlistId, now)
        return inserted
    }

    /**
     * Remove a video and close the gap so positions stay dense. Returns the
     * index it was at, for [insertVideoAt] to undo the removal, or -1 if it
     * was not in the playlist.
     */
    @Transaction
    suspend fun removeVideo(playlistId: Long, videoId: String, now: Instant): Int {
        val index = orderedVideoIds(playlistId).indexOf(videoId)
        if (index < 0) return -1
        deleteItem(playlistId, videoId)
        renumber(playlistId)
        touch(playlistId, now)
        return index
    }

    /**
     * Put [videoId] back at [index] (clamped to the playlist's length),
     * shifting later entries down. Returns false if it is already there.
     */
    @Transaction
    suspend fun insertVideoAt(playlistId: Long, videoId: String, index: Int, now: Instant): Boolean {
        val ids = orderedVideoIds(playlistId).toMutableList()
        if (videoId in ids) return false

        val at = index.coerceIn(0, ids.size)
        insertItem(PlaylistItemEntity(playlistId, videoId, at))
        ids.add(at, videoId)
        ids.forEachIndexed { position, id -> setPosition(playlistId, id, position) }
        touch(playlistId, now)
        return true
    }

    /**
     * Move [videoId] by [offset] places (negative is up), shifting the rest.
     *
     * The item is named by id and moved relative to where it is *now*, not by
     * a UI index: two quick taps both act on the current order, rather than the
     * second one moving whatever happens to sit at a stale index.
     *
     * Reordering rewrites the whole playlist's positions inside one
     * transaction. That is O(n) writes, but n is a hand-curated playlist, and
     * it cannot leave positions duplicated or sparse the way pairwise swaps can.
     */
    @Transaction
    suspend fun moveVideoBy(playlistId: Long, videoId: String, offset: Int, now: Instant) {
        val ids = orderedVideoIds(playlistId).toMutableList()
        val fromIndex = ids.indexOf(videoId)
        val toIndex = fromIndex + offset
        if (fromIndex < 0 || toIndex !in ids.indices || offset == 0) return

        ids.add(toIndex, ids.removeAt(fromIndex))
        ids.forEachIndexed { index, videoId -> setPosition(playlistId, videoId, index) }
        touch(playlistId, now)
    }

    @Transaction
    suspend fun renumber(playlistId: Long) {
        orderedVideoIds(playlistId).forEachIndexed { index, videoId ->
            setPosition(playlistId, videoId, index)
        }
    }
}
