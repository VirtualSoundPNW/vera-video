package org.veraproject.veravideo.data

import androidx.paging.PagingSource
import androidx.paging.testing.TestPager
import androidx.paging.testing.asSnapshot
import com.google.common.truth.Truth.assertThat
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.veraproject.veravideo.data.local.VideoListItem
import org.veraproject.veravideo.domain.SearchQuery
import org.veraproject.veravideo.domain.SortOrder
import org.veraproject.veravideo.testing.TestGraph
import org.veraproject.veravideo.testing.TestGraph.Companion.video

@RunWith(RobolectricTestRunner::class)
class CatalogPagingTest {

    private lateinit var graph: TestGraph

    // Zero-padded so title order and id order agree.
    private val ids = (0 until CATALOG_SIZE).map { "v%03d".format(it) }

    @Before
    fun setUp() {
        graph = TestGraph()
    }

    @After
    fun tearDown() = graph.close()

    private suspend fun seedCatalog() = graph.seedVideos(*ids.map { video(it, title = "Title $it") }.toTypedArray())

    private val byTitle = SearchQuery(sortOrder = SortOrder.TITLE)

    // The point of paging: opening Browse loads the first pages, not the
    // whole catalog.
    @Test
    fun `the first load holds only the first pages`() = runTest {
        seedCatalog()

        val shown = graph.catalogRepository.pagedVideos(byTitle).asSnapshot()

        assertThat(shown.size).isLessThan(CATALOG_SIZE)
        assertThat(shown.map { it.videoId }).isEqualTo(ids.take(shown.size))
    }

    // Scrolling reaches every match in order, while pages far behind are
    // dropped so memory stays bounded. (asSnapshot cannot follow dropped
    // pages, so this drives the PagingSource directly with the app's config.)
    @Test
    fun `scrolling to the end reaches every match while holding a bounded window`() = runTest {
        seedCatalog()
        val pager = TestPager(CATALOG_PAGING_CONFIG, graph.database.videoDao().searchPaged(byTitle))

        val seen = mutableListOf<String>()
        var result: PagingSource.LoadResult<Int, VideoListItem>? = pager.refresh()
        while (result is PagingSource.LoadResult.Page) {
            seen += result.data.map { it.videoId }
            result = pager.append()
        }

        assertThat(seen).isEqualTo(ids)
        assertThat(pager.getPages().sumOf { it.data.size }).isAtMost(CATALOG_PAGING_CONFIG.maxSize)
    }

    @Test
    fun `paged results apply the search like the list query`() = runTest {
        graph.seedVideos(video("a", title = "Chastity Belt"), video("b", title = "Something else"))

        val shown = graph.catalogRepository.pagedVideos(SearchQuery(text = "chastity")).asSnapshot()

        assertThat(shown.map { it.videoId }).containsExactly("a")
    }

    private companion object {
        const val CATALOG_SIZE = 500
    }
}
