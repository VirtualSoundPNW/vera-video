package org.veraproject.veravideo.ui.browse

import androidx.lifecycle.SavedStateHandle
import com.google.common.truth.Truth.assertThat
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import androidx.paging.testing.asSnapshot
import kotlinx.coroutines.flow.drop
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

    private fun viewModel(handle: SavedStateHandle = SavedStateHandle()) = BrowseViewModel(
        graph.catalogRepository,
        graph.savedSearchRepository,
        graph.playlistRepository,
        handle,
    )

    /** The ids the list would show, once its first page has loaded. */
    private suspend fun BrowseViewModel.shownIds() = videos.asSnapshot().map { it.videoId }

    /** The first query the screen state reports beyond the placeholder initial value. */
    private suspend fun BrowseViewModel.reportedQuery() = uiState.drop(1).first().query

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
}
