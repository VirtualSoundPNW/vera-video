package org.veraproject.veravideo.ui.player

import androidx.lifecycle.SavedStateHandle
import com.google.common.truth.Truth.assertThat
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.veraproject.veravideo.data.local.VideoStatus
import org.veraproject.veravideo.testing.TestGraph
import org.veraproject.veravideo.testing.TestGraph.Companion.video
import org.veraproject.veravideo.ui.navigation.Routes

@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
class PlayerViewModelTest {

    private lateinit var graph: TestGraph

    @Before
    fun setUp() {
        Dispatchers.setMain(UnconfinedTestDispatcher())
        graph = TestGraph()
    }

    @After
    fun tearDown() {
        graph.close()
        Dispatchers.resetMain()
    }

    private fun viewModel(handle: SavedStateHandle) =
        graph.track(PlayerViewModel(graph.catalogRepository, graph.playlistRepository, handle))

    private fun handle(videoId: String, playlistId: Long? = null) = SavedStateHandle(
        buildMap {
            put(Routes.ARG_VIDEO_ID, videoId)
            playlistId?.let { put(Routes.ARG_PLAYLIST_ID, it) }
        },
    )

    private suspend fun PlayerViewModel.loaded() = uiState.first { !it.isLoading }

    private suspend fun playlistOf(vararg ids: String): Long {
        val playlistId = graph.playlistRepository.create("Mix")
        ids.forEach { graph.playlistRepository.addVideo(playlistId, it) }
        return playlistId
    }

    @Test
    fun `a playlist queue skips unavailable videos and starts at the tapped one`() = runTest {
        graph.seedVideos(video("a"), video("gone", status = VideoStatus.REMOVED), video("b"), video("c"))
        val playlistId = playlistOf("a", "gone", "b", "c")

        val state = viewModel(handle("b", playlistId)).loaded()

        assertThat(state.queue.map { it.videoId }).containsExactly("a", "b", "c").inOrder()
        assertThat(state.currentVideo?.videoId).isEqualTo("b")
        assertThat(state.upNext.map { it.videoId }).containsExactly("c")
        assertThat(state.isPlaylist).isTrue()
    }

    @Test
    fun `an unknown video reports not found rather than an empty player`() = runTest {
        val state = viewModel(handle("nope")).loaded()

        assertThat(state.notFound).isTrue()
    }

    // Rotation or process death recreates the player; it must resume where
    // it was rather than restart the video from 0:00.
    @Test
    fun `a recreated player resumes the recorded position`() = runTest {
        graph.seedVideos(video("a"))
        val handle = handle("a")
        viewModel(handle).apply {
            loaded()
            onPlaybackProgress("a", 42f)
        }

        val recreated = viewModel(handle)

        assertThat(recreated.startPositionFor("a")).isEqualTo(42f)
        assertThat(recreated.startPositionFor("other")).isEqualTo(0f)
    }

    @Test
    fun `after process death the queue resumes at the video that was playing`() = runTest {
        graph.seedVideos(video("a"), video("b"), video("c"))
        val playlistId = playlistOf("a", "b", "c")
        val handle = handle("a", playlistId)
        viewModel(handle).apply {
            loaded()
            next()
            next()
        }

        val recreated = viewModel(handle).loaded()

        assertThat(recreated.currentVideo?.videoId).isEqualTo("c")
    }

    @Test
    fun `a finished video advances the playlist and starts the next from zero`() = runTest {
        graph.seedVideos(video("a"), video("b"))
        val playlistId = playlistOf("a", "b")
        val vm = viewModel(handle("a", playlistId))
        vm.loaded()
        vm.onPlaybackProgress("a", 300f)

        vm.onVideoEnded()

        assertThat(vm.uiState.value.currentVideo?.videoId).isEqualTo("b")
        assertThat(vm.startPositionFor("a")).isEqualTo(0f)
        assertThat(vm.startPositionFor("b")).isEqualTo(0f)
    }
}
