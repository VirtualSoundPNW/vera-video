package org.veraproject.veravideo.ui.playlists

import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import org.veraproject.veravideo.data.PlaylistRepository
import org.veraproject.veravideo.domain.Video
import org.veraproject.veravideo.ui.navigation.Routes
import org.veraproject.veravideo.util.ShareLinks
import javax.inject.Inject

data class PlaylistDetailUiState(
    val name: String = "",
    /** Every entry in order, unavailable ones included (and flagged). */
    val videos: List<Video> = emptyList(),
    /** Videos that can actually be played, in order. */
    val playableVideos: List<Video> = emptyList(),
    val isLoading: Boolean = true,
    /** The playlist does not exist (deleted elsewhere, or a stale link). */
    val notFound: Boolean = false,
) {
    val canPlay: Boolean get() = playableVideos.isNotEmpty()

    /** True when the playlist is longer than a single share link can carry. */
    val shareTruncated: Boolean get() = ShareLinks.isTruncated(playableVideos.map { it.videoId })
}

@HiltViewModel
class PlaylistDetailViewModel @Inject constructor(
    private val playlistRepository: PlaylistRepository,
    savedStateHandle: SavedStateHandle,
) : ViewModel() {

    private val playlistId: Long = checkNotNull(savedStateHandle[Routes.ARG_PLAYLIST_ID])

    /**
     * One query feeds the whole screen: each video carries its availability,
     * so there is no second pass over the same rows to find unavailable ones.
     * Derived lists are computed here, once per emission, rather than as
     * getters that recompose into fresh allocations.
     */
    val uiState: StateFlow<PlaylistDetailUiState> = playlistRepository.observePlaylistWithVideos(playlistId)
        .map { playlist ->
            if (playlist == null) {
                PlaylistDetailUiState(isLoading = false, notFound = true)
            } else {
                PlaylistDetailUiState(
                    name = playlist.playlist.name,
                    videos = playlist.videos,
                    playableVideos = playlist.videos.filter { it.isAvailable },
                    isLoading = false,
                )
            }
        }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(STOP_TIMEOUT_MS), PlaylistDetailUiState())

    fun removeVideo(videoId: String) {
        viewModelScope.launch { playlistRepository.removeVideo(playlistId, videoId) }
    }

    /** Moves [videoId] by [offset] places from wherever it is now (negative is up). */
    fun moveVideo(videoId: String, offset: Int) {
        viewModelScope.launch { playlistRepository.moveVideo(playlistId, videoId, offset) }
    }

    /** Share text for the current playlist; unavailable videos are left out. */
    fun buildShareText(): String {
        val state = uiState.value
        return ShareLinks.playlistShareText(
            playlistName = state.name,
            videos = state.playableVideos.map { it.videoId to it.title },
        )
    }

    private companion object {
        const val STOP_TIMEOUT_MS = 5_000L
    }
}
