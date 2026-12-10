package org.veraproject.veravideo.ui.playlists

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
import org.veraproject.veravideo.util.ShareLinks

@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
class PlaylistDetailViewModelTest {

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

    private fun viewModel(playlistId: Long) = graph.track(
        PlaylistDetailViewModel(
            graph.playlistRepository,
            SavedStateHandle(mapOf(Routes.ARG_PLAYLIST_ID to playlistId)),
        ),
    )

    private suspend fun playlistOf(vararg ids: String): Long {
        val playlistId = graph.playlistRepository.create("Mix")
        ids.forEach { graph.playlistRepository.addVideo(playlistId, it) }
        return playlistId
    }

    private suspend fun PlaylistDetailViewModel.loaded() = uiState.first { !it.isLoading }

    @Test
    fun `lists every entry in order and plays only the available ones`() = runTest {
        graph.seedVideos(video("a"), video("gone", status = VideoStatus.REMOVED), video("b"))
        val vm = viewModel(playlistOf("a", "gone", "b"))

        val state = vm.loaded()

        assertThat(state.name).isEqualTo("Mix")
        assertThat(state.videos.map { it.videoId }).containsExactly("a", "gone", "b").inOrder()
        assertThat(state.videos.first { it.videoId == "gone" }.isAvailable).isFalse()
        assertThat(state.playableVideos.map { it.videoId }).containsExactly("a", "b").inOrder()
        assertThat(state.canPlay).isTrue()
    }

    // A deleted playlist or a stale link must say so rather than stay blank.
    @Test
    fun `a missing playlist reports not found`() = runTest {
        val state = viewModel(playlistId = 999).loaded()

        assertThat(state.notFound).isTrue()
        assertThat(state.canPlay).isFalse()
    }

    @Test
    fun `moving acts on the named video`() = runTest {
        graph.seedVideos(video("a"), video("b"), video("c"))
        val vm = viewModel(playlistOf("a", "b", "c"))
        vm.loaded()

        vm.moveVideo("c", -2)

        assertThat(vm.uiState.first { it.videos.first().videoId == "c" }.videos.map { it.videoId })
            .containsExactly("c", "a", "b").inOrder()
    }

    // Remove sits right under "move down" and acts at once, so it must be
    // undoable, and undoing must put the entry back where it was.
    @Test
    fun `a removal can be undone, back in the same place`() = runTest {
        graph.seedVideos(video("a"), video("b", title = "Second"), video("c"))
        val vm = viewModel(playlistOf("a", "b", "c"))
        vm.loaded()

        vm.removeVideo("b")
        // The notice and Room's re-query arrive separately; wait for both.
        val afterRemove = vm.uiState.first { it.removed != null && it.videos.size == 2 }
        assertThat(afterRemove.removed!!.title).isEqualTo("Second")
        assertThat(afterRemove.videos.map { it.videoId }).containsExactly("a", "c").inOrder()

        vm.undoRemove()

        val restored = vm.uiState.first { it.videos.size == 3 }
        assertThat(restored.videos.map { it.videoId }).containsExactly("a", "b", "c").inOrder()
        assertThat(restored.removed).isNull()
    }

    @Test
    fun `dismissing the undo offer keeps the removal`() = runTest {
        graph.seedVideos(video("a"), video("b"))
        val vm = viewModel(playlistOf("a", "b"))
        vm.loaded()

        vm.removeVideo("a")
        vm.uiState.first { it.removed != null && it.videos.size == 1 }
        vm.dismissRemoved()
        vm.undoRemove() // nothing left to undo

        val state = vm.uiState.first { it.removed == null }
        assertThat(state.videos.map { it.videoId }).containsExactly("b")
    }

    @Test
    fun `share text leaves out unavailable videos`() = runTest {
        graph.seedVideos(video("a", title = "First"), video("gone", status = VideoStatus.REMOVED))
        val vm = viewModel(playlistOf("a", "gone"))
        vm.loaded()

        val text = vm.buildShareText()

        assertThat(text).contains(ShareLinks.videoUrl("a"))
        assertThat(text).doesNotContain("gone")
    }
}
