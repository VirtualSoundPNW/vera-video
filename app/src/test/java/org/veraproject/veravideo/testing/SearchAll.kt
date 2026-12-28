package org.veraproject.veravideo.testing

import androidx.paging.PagingSource
import org.veraproject.veravideo.data.local.VideoDao
import org.veraproject.veravideo.data.local.VideoListItem
import org.veraproject.veravideo.domain.SearchQuery

/**
 * Every match for [query] in one load, through the same paging source Browse
 * uses, so tests check the SQL the app actually runs.
 *
 * A failed query is rethrown: the paging source reports errors as a result
 * rather than throwing, and a test that only looks at the rows would pass on
 * a query that never ran.
 */
suspend fun VideoDao.searchAll(query: SearchQuery): List<VideoListItem> {
    val params = PagingSource.LoadParams.Refresh<Int>(key = null, loadSize = Int.MAX_VALUE, placeholdersEnabled = false)
    return when (val result = searchPaged(query).load(params)) {
        is PagingSource.LoadResult.Page -> result.data
        is PagingSource.LoadResult.Error -> throw result.throwable
        is PagingSource.LoadResult.Invalid -> error("paging source was invalidated during the load")
    }
}
