package org.veraproject.veravideo.ui.player

import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import org.veraproject.veravideo.data.CatalogRepository
import org.veraproject.veravideo.data.PlaylistRepository
import org.veraproject.veravideo.domain.Video
import org.veraproject.veravideo.ui.navigation.Routes
import javax.inject.Inject

data class PlayerUiState(
    val queue: List<Video> = emptyList(),
    val currentIndex: Int = 0,
    val isPlaylist: Boolean = false,
    val isLoading: Boolean = true,
) {
    val currentVideo: Video? get() = queue.getOrNull(currentIndex)
    val hasNext: Boolean get() = currentIndex < queue.lastIndex
    val hasPrevious: Boolean get() = currentIndex > 0

    /** Nothing to play: the video is not in the catalog, or the playlist has nothing playable. */
    val notFound: Boolean get() = !isLoading && queue.isEmpty()

    /** The videos after the current one; a view onto [queue], not a copy. */
    val upNext: List<Video> get() = queue.subList((currentIndex + 1).coerceAtMost(queue.size), queue.size)
}

@HiltViewModel
class PlayerViewModel @Inject constructor(
    private val catalogRepository: CatalogRepository,
    private val playlistRepository: PlaylistRepository,
    private val savedStateHandle: SavedStateHandle,
) : ViewModel() {

    private val videoId: String = checkNotNull(savedStateHandle[Routes.ARG_VIDEO_ID])
    private val playlistId: Long = savedStateHandle[Routes.ARG_PLAYLIST_ID] ?: Routes.NO_PLAYLIST

    private val _uiState = MutableStateFlow(PlayerUiState())
    val uiState: StateFlow<PlayerUiState> = _uiState.asStateFlow()

    init {
        viewModelScope.launch { buildQueue() }
    }

    /**
     * The queue is captured once rather than observed.
     *
     * A live queue would be hostile during playback: editing the playlist in
     * another tab, or a background sync marking a video removed, would reorder
     * or yank what is currently on screen. A snapshot keeps the session stable.
     */
    private suspend fun buildQueue() {
        val videos = if (playlistId != Routes.NO_PLAYLIST) {
            playlistRepository.observePlaylistVideos(playlistId).first().filter { it.isAvailable }
        } else {
            listOfNotNull(catalogRepository.observeVideo(videoId).first())
        }

        // Resume the video that was playing before process death, if any;
        // otherwise start from the tapped one. If it is not in the playlist
        // (or is unavailable), fall back to the top rather than showing nothing.
        val startId = savedStateHandle.get<String>(KEY_CURRENT_VIDEO) ?: videoId
        val startIndex = videos.indexOfFirst { it.videoId == startId }.takeIf { it >= 0 } ?: 0

        // Persist before publishing: once the state is out, the user can move
        // through the queue, and a write after that would record the start
        // video over where they moved to.
        savedStateHandle[KEY_CURRENT_VIDEO] = videos.getOrNull(startIndex)?.videoId
        _uiState.value = PlayerUiState(
            queue = videos,
            currentIndex = startIndex,
            isPlaylist = playlistId != Routes.NO_PLAYLIST && videos.size > 1,
            isLoading = false,
        )
    }

    fun next() = moveTo { if (it.hasNext) it.currentIndex + 1 else null }

    fun previous() = moveTo { if (it.hasPrevious) it.currentIndex - 1 else null }

    fun playAt(index: Int) = moveTo { if (index in it.queue.indices) index else null }

    /** Called when the player reports a video finished; advances within a playlist only. */
    fun onVideoEnded() {
        clearPosition()
        moveTo { if (it.isPlaylist && it.hasNext) it.currentIndex + 1 else null }
    }

    /**
     * Records how far into [videoId] playback has got, so that recreating the
     * player (rotation, dark mode, locale, process death) resumes there
     * instead of restarting the video from zero.
     */
    fun onPlaybackProgress(videoId: String, seconds: Float) {
        savedStateHandle[KEY_POSITION_VIDEO] = videoId
        savedStateHandle[KEY_POSITION_SECONDS] = seconds
    }

    /** Where to start [videoId]: the recorded position if it was the one playing, else the beginning. */
    fun startPositionFor(videoId: String): Float =
        if (savedStateHandle.get<String>(KEY_POSITION_VIDEO) == videoId) {
            savedStateHandle[KEY_POSITION_SECONDS] ?: 0f
        } else {
            0f
        }

    private fun moveTo(target: (PlayerUiState) -> Int?) {
        _uiState.update { state -> target(state)?.let { state.copy(currentIndex = it) } ?: state }
        rememberCurrent()
    }

    private fun rememberCurrent() {
        savedStateHandle[KEY_CURRENT_VIDEO] = _uiState.value.currentVideo?.videoId
    }

    private fun clearPosition() {
        savedStateHandle[KEY_POSITION_VIDEO] = null
        savedStateHandle[KEY_POSITION_SECONDS] = null
    }

    private companion object {
        const val KEY_CURRENT_VIDEO = "player.currentVideoId"
        const val KEY_POSITION_VIDEO = "player.positionVideoId"
        const val KEY_POSITION_SECONDS = "player.positionSeconds"
    }
}
