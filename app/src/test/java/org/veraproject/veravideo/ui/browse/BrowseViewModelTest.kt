package org.veraproject.veravideo.ui.browse

import androidx.lifecycle.SavedStateHandle
import com.google.common.truth.Truth.assertThat
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import androidx.paging.testing.asSnapshot
import kotlinx.coroutines.channels.Channel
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
import org.veraproject.veravideo.domain.SearchQuery
import org.veraproject.veravideo.domain.SortOrder
import org.veraproject.veravideo.testing.TestGraph
import org.veraproject.veravideo.testing.TestGraph.Companion.video
import org.veraproject.veravideo.ui.navigation.Routes
import java.time.Duration
import java.time.Instant

@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
class BrowseViewModelTest {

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

    private fun viewModel(handle: SavedStateHandle = SavedStateHandle()) = graph.track(
        BrowseViewModel(
            graph.catalogRepository,
            graph.savedSearchRepository,
            graph.playlistRepository,
            handle,
        ),
    )

    /** The ids the list would show, once its first page has loaded. */
    private suspend fun BrowseViewModel.shownIds() = videos.asSnapshot().map { it.videoId }

    /**
     * The query the screen state reports once it is past the placeholder
     * initial value. Waits for a state other than the default rather than for
     * "the next emission", which can arrive before a collector subscribes.
     */
    private suspend fun BrowseViewModel.reportedQuery() = uiState.first { it != BrowseUiState() }.query

    // Opened from a saved search, the first results shown must already be
    // that search's, not a flash of the whole catalog while it loads.
    @Test
    fun `opening a saved search shows its results first`() = runTest {
        graph.seedVideos(video("a", title = "Chastity Belt"), video("b", title = "Something else"))
        val savedId = graph.savedSearchRepository.save("Belt", SearchQuery(text = "chastity"))

        val vm = viewModel(SavedStateHandle(mapOf(Routes.ARG_SAVED_SEARCH_ID to savedId)))

        assertThat(vm.shownIds()).containsExactly("a")
        assertThat(vm.uiState.first { it.query.text.isNotEmpty() }.query.text).isEqualTo("chastity")
    }

    // The query lives in SavedStateHandle, so process death does not lose
    // what the user typed or filtered, and a restored query wins over the
    // saved search the screen was first opened with.
    @Test
    fun `the query survives process death`() = runTest {
        val savedId = graph.savedSearchRepository.save("Belt", SearchQuery(text = "chastity"))
        val handle = SavedStateHandle(mapOf(Routes.ARG_SAVED_SEARCH_ID to savedId))
        viewModel(handle).apply {
            shownIds() // the saved search has been applied
            onQueryTextChange("live")
            onChannelFilterChange("UCvera")
            onSortOrderChange(SortOrder.OLDEST)
        }

        val restored = viewModel(handle).reportedQuery()

        assertThat(restored).isEqualTo(
            SearchQuery(text = "live", channelId = "UCvera", sortOrder = SortOrder.OLDEST),
        )
    }

    // Opening Browse refreshes the catalog; the status line then has a time to
    // show. The stub answers 304, which still confirms the copy is current.
    @Test
    fun `reports when the catalog was last confirmed current`() = runTest {
        val vm = viewModel()

        val state = vm.uiState.first { it.lastSyncedAt != null && !it.isSyncing }

        assertThat(state.lastSyncFailed).isFalse()
    }

    // The snackbar flag is cleared once shown, but the status line must keep
    // saying the refresh failed until one succeeds.
    @Test
    fun `a failed refresh stays reported until one succeeds`() = runTest {
        graph.networkDown = true
        val vm = viewModel()
        vm.uiState.first { it.syncFailed }
        vm.dismissSyncError()

        val afterDismiss = vm.uiState.first { !it.syncFailed }
        assertThat(afterDismiss.lastSyncFailed).isTrue()
        assertThat(afterDismiss.lastSyncedAt).isNull()

        graph.networkDown = false
        vm.refresh()

        val recovered = vm.uiState.first { it.lastSyncedAt != null && !it.isSyncing }
        assertThat(recovered.lastSyncFailed).isFalse()
    }

    // Offline launches are common; once the status line can show the failure,
    // a snackbar on every one would be noise.
    @Test
    fun `a failed automatic refresh is shown in the status line, not a snackbar`() = runTest {
        graph.syncPrefs.recordSync(cursor = null, etag = null, at = Instant.now().minus(Duration.ofHours(3)), full = true)
        graph.networkDown = true

        val state = viewModel().uiState.first { it.lastSyncFailed }

        assertThat(state.syncFailed).isFalse()
        assertThat(state.lastSyncedAt).isNotNull()
    }

    // A pull during the launch refresh waits on the repository's lock. The
    // spinner must stay up until that second sync is done too, not drop when
    // the first one ends.
    @Test
    fun `the spinner stays up until every overlapping sync is done`() = runTest {
        val permits = Channel<Unit>(Channel.UNLIMITED)
        graph.permits = permits
        val vm = viewModel()
        graph.requests.receive() // the launch refresh is in flight

        vm.refresh()
        permits.send(Unit)
        graph.requests.receive() // the first finished; the pull is in flight

        assertThat(vm.uiState.first { it.lastSyncedAt != null }.isSyncing).isTrue()

        permits.send(Unit)
        assertThat(vm.uiState.first { !it.isSyncing }.lastSyncFailed).isFalse()
    }

    @Test
    fun `a second pull while one is running does not sync again`() = runTest {
        graph.syncPrefs.recordSync(cursor = null, etag = null, at = Instant.now(), full = true)
        val permits = Channel<Unit>(Channel.UNLIMITED)
        graph.permits = permits
        val vm = viewModel()
        vm.uiState.first { it.lastSyncedAt != null } // the launch refresh was skipped as fresh

        vm.refresh()
        graph.requests.receive()
        vm.refresh()
        permits.send(Unit)
        vm.uiState.first { !it.isSyncing }

        assertThat(graph.requests.tryReceive().isSuccess).isFalse()
    }

    @Test
    fun `adding to a playlist confirms it, and says when it was already there`() = runTest {
        graph.seedVideos(video("a"))
        val playlistId = graph.playlistRepository.create("Favourites")
        val vm = viewModel()

        vm.addToPlaylist(playlistId, "a")
        assertThat(vm.uiState.first { it.playlistNotice != null }.playlistNotice)
            .isEqualTo(PlaylistNotice("Favourites", alreadyThere = false))
        vm.dismissPlaylistNotice()

        vm.addToPlaylist(playlistId, "a")
        assertThat(vm.uiState.first { it.playlistNotice != null }.playlistNotice)
            .isEqualTo(PlaylistNotice("Favourites", alreadyThere = true))
    }

    // The user pulled to refresh and is waiting for an answer, so a failure
    // gets the snackbar even though the status line also shows it.
    @Test
    fun `a failed refresh the user asked for gets a snackbar`() = runTest {
        graph.syncPrefs.recordSync(cursor = null, etag = null, at = Instant.now(), full = true)
        graph.networkDown = true
        val vm = viewModel()
        vm.uiState.first { it.lastSyncedAt != null && !it.isSyncing }

        vm.refresh()

        assertThat(vm.uiState.first { it.syncFailed }.lastSyncFailed).isTrue()
    }
}
