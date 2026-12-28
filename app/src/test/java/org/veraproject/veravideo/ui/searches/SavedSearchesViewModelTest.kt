package org.veraproject.veravideo.ui.searches

import com.google.common.truth.Truth.assertThat
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.filterNotNull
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
import org.veraproject.veravideo.domain.SearchQuery
import org.veraproject.veravideo.testing.TestGraph
import org.veraproject.veravideo.testing.TestGraph.Companion.video

@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
class SavedSearchesViewModelTest {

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

    private fun viewModel() = graph.track(SavedSearchesViewModel(graph.savedSearchRepository, graph.catalogRepository))

    /** The first loaded list that satisfies [predicate]. */
    private suspend fun SavedSearchesViewModel.searchesWhere(predicate: (List<SavedSearchWithCount>) -> Boolean) =
        searches.filterNotNull().first(predicate)

    // Null means "not loaded yet", so the screen can tell that apart from
    // "no saved searches" and not flash its empty state.
    @Test
    fun `starts unloaded, then loads an empty list`() = runTest {
        val vm = viewModel()

        assertThat(vm.searches.value).isNull()
        assertThat(vm.searchesWhere { true }).isEmpty()
    }

    @Test
    fun `counts each search's matches among active videos`() = runTest {
        graph.seedVideos(
            video("a", title = "Chastity Belt live"),
            video("b", title = "Chastity Belt interview"),
            video("c", title = "Something else"),
            video("d", title = "Chastity Belt old", status = VideoStatus.REMOVED),
        )
        graph.savedSearchRepository.save("Belt", SearchQuery(text = "chastity"))
        graph.savedSearchRepository.save("Everything", SearchQuery())

        val counts = viewModel().searchesWhere { it.size == 2 }.associate { it.search.name to it.matchCount }

        assertThat(counts).containsExactly("Belt", 2, "Everything", 3)
    }

    // The count is live: a sync that adds a matching video updates it
    // without reopening the screen.
    @Test
    fun `recounts when the catalog changes`() = runTest {
        graph.seedVideos(video("a", title = "Chastity Belt live"))
        graph.savedSearchRepository.save("Belt", SearchQuery(text = "chastity"))
        val vm = viewModel()
        assertThat(vm.searchesWhere { it.isNotEmpty() }.single().matchCount).isEqualTo(1)

        graph.seedVideos(video("b", title = "Chastity Belt again"))

        assertThat(vm.searchesWhere { it.singleOrNull()?.matchCount == 2 }).hasSize(1)
    }

    @Test
    fun `deleting a search removes it from the list`() = runTest {
        val keep = graph.savedSearchRepository.save("Keep", SearchQuery(text = "keep"))
        val drop = graph.savedSearchRepository.save("Drop", SearchQuery(text = "drop"))
        val vm = viewModel()
        vm.searchesWhere { it.size == 2 }

        vm.delete(drop)

        assertThat(vm.searchesWhere { it.size == 1 }.single().search.id).isEqualTo(keep)
    }
}
