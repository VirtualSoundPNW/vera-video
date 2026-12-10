package org.veraproject.veravideo.ui.browse

import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import androidx.paging.PagingData
import androidx.paging.cachedIn
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.debounce
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.filter
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.take
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import org.veraproject.veravideo.data.CatalogRepository
import org.veraproject.veravideo.data.PlaylistRepository
import org.veraproject.veravideo.data.SavedSearchRepository
import org.veraproject.veravideo.data.SyncResult
import org.veraproject.veravideo.data.local.ChannelSummary
import org.veraproject.veravideo.domain.Playlist
import org.veraproject.veravideo.domain.SearchQuery
import org.veraproject.veravideo.domain.SortOrder
import org.veraproject.veravideo.domain.Video
import org.veraproject.veravideo.ui.navigation.Routes
import java.time.Duration
import java.time.Instant
import javax.inject.Inject

data class BrowseUiState(
    val query: SearchQuery = SearchQuery(),
    val channels: List<ChannelSummary> = emptyList(),
    val playlists: List<Playlist> = emptyList(),
    val isSyncing: Boolean = false,
    /** A one-off signal for the snackbar; cleared once shown. */
    val syncFailed: Boolean = false,
    /** When the catalog was last confirmed current; null if never. */
    val lastSyncedAt: Instant? = null,
    /**
     * The latest refresh from this screen failed. Unlike [syncFailed] it stays
     * set until a refresh succeeds, so the status line can keep saying so.
     */
    val lastSyncFailed: Boolean = false,
    /** A one-off confirmation for the snackbar after adding to a playlist; cleared once shown. */
    val playlistNotice: PlaylistNotice? = null,
)

/** What happened when a video was added to the playlist named [playlistName]. */
data class PlaylistNotice(val playlistName: String, val alreadyThere: Boolean)

/** The sync half of [BrowseUiState], combined separately to stay within combine's arity. */
private data class SyncStatus(
    val isSyncing: Boolean,
    val syncFailed: Boolean,
    val lastSyncedAt: Instant?,
    val lastSyncFailed: Boolean,
)

@OptIn(ExperimentalCoroutinesApi::class)
@HiltViewModel
class BrowseViewModel @Inject constructor(
    private val catalogRepository: CatalogRepository,
    private val savedSearchRepository: SavedSearchRepository,
    private val playlistRepository: PlaylistRepository,
    private val savedStateHandle: SavedStateHandle,
) : ViewModel() {

    private val savedSearchId: Long = savedStateHandle[Routes.ARG_SAVED_SEARCH_ID] ?: Routes.NO_SAVED_SEARCH

    /**
     * The query survives process death through [savedStateHandle]. A restored
     * query wins over the saved search this screen was opened with, so coming
     * back to the app does not undo what the user changed since.
     */
    private val restoredQuery: SearchQuery? = savedStateHandle.restoreQuery()
    private val query = MutableStateFlow(restoredQuery ?: SearchQuery())

    /**
     * False until the opening query is known. When Browse is opened from a
     * saved search, that search loads asynchronously, and running the empty
     * query meanwhile would flash the whole catalog first.
     */
    private val queryReady = MutableStateFlow(restoredQuery != null || savedSearchId == Routes.NO_SAVED_SEARCH)

    private val isSyncing = MutableStateFlow(false)
    private val syncFailed = MutableStateFlow(false)
    private val lastSyncFailed = MutableStateFlow(false)
    private val playlistNotice = MutableStateFlow<PlaylistNotice?>(null)

    /**
     * Syncs this screen has started and not yet seen finish. The spinner
     * stays up until all of them have: a pull during the launch refresh
     * waits on the repository's lock, and must not lose its spinner when the
     * first one ends. Touched only on the main thread.
     */
    private var activeSyncs = 0

    /** A pull-to-refresh is already running, so another pull adds nothing. */
    private var userSyncRunning = false

    /**
     * Typing debounces; changing a filter or sort does not. Re-running the
     * query on every keystroke is wasteful, but a filter tap is a deliberate
     * action and should feel immediate — so the two halves are debounced
     * separately and recombined rather than debouncing the whole query.
     */
    private val debouncedText = query
        .map { it.text }
        .distinctUntilChanged()
        .debounce { text -> if (text.isBlank()) 0L else TEXT_DEBOUNCE_MS }

    private val filters = query
        .map { it.copy(text = "") }
        .distinctUntilChanged()

    private val effectiveQuery = combine(debouncedText, filters) { text, filters -> filters.copy(text = text) }

    /**
     * Results, a page at a time. Nothing is emitted until the opening query is
     * known (see [queryReady]); until then the list reports itself as loading
     * rather than empty. [cachedIn] keeps the loaded pages across
     * configuration changes instead of re-querying from the top.
     */
    val videos: Flow<PagingData<Video>> = queryReady
        .filter { it }
        .take(1)
        .flatMapLatest { effectiveQuery }
        .flatMapLatest { catalogRepository.pagedVideos(it) }
        .cachedIn(viewModelScope)

    val uiState: StateFlow<BrowseUiState> = combine(
        query,
        catalogRepository.observeChannels(),
        playlistRepository.observePlaylists(),
        combine(isSyncing, syncFailed, catalogRepository.lastSyncedAt, lastSyncFailed, ::SyncStatus),
        playlistNotice,
    ) { query, channels, playlists, sync, notice ->
        BrowseUiState(
            query = query,
            channels = channels,
            playlists = playlists,
            isSyncing = sync.isSyncing,
            syncFailed = sync.syncFailed,
            lastSyncedAt = sync.lastSyncedAt,
            lastSyncFailed = sync.lastSyncFailed,
            playlistNotice = notice,
        )
    }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(STOP_TIMEOUT_MS), BrowseUiState())

    init {
        // Opened from the Searches tab: start with that search applied.
        if (!queryReady.value) {
            viewModelScope.launch {
                savedSearchRepository.get(savedSearchId)?.let { saved -> updateQuery { saved.query } }
                queryReady.value = true
            }
        }

        // Refresh on open so a returning user sees new videos without pulling,
        // but not on every visit: a new Browse instance is created each time a
        // saved search is opened, and the catalog changes a few times a day.
        sync(userInitiated = false) { catalogRepository.syncIfStale(AUTO_REFRESH_MAX_AGE) }
    }

    fun onQueryTextChange(text: String) = updateQuery { it.copy(text = text) }

    fun onChannelFilterChange(channelId: String?) = updateQuery { it.copy(channelId = channelId) }

    fun onSortOrderChange(sortOrder: SortOrder) = updateQuery { it.copy(sortOrder = sortOrder) }

    fun onDurationFilterChange(min: Int?, max: Int?) =
        updateQuery { it.copy(minDurationSeconds = min, maxDurationSeconds = max) }

    /**
     * Sets the published-date window. Either bound may be null (open-ended); the
     * date-range UI is responsible for keeping `before` at or after `after`.
     */
    fun onDateRangeChange(after: Instant?, before: Instant?) =
        updateQuery { it.copy(publishedAfter = after, publishedBefore = before) }

    fun clearFilters() = updateQuery { SearchQuery(text = it.text) }

    /** A user-initiated refresh (pull, or the empty state's button): always hits the network. */
    fun refresh() = sync(userInitiated = true) { catalogRepository.sync() }

    /**
     * Runs a sync and reports how it went. A failed automatic refresh gets no
     * snackbar once the status line can say so: otherwise every launch without
     * a connection would announce it. The user's own refresh always gets one,
     * since they are waiting for an answer.
     *
     * Syncs run one at a time in the repository, so they finish in the order
     * they started, and the last to finish reports the latest state.
     */
    private fun sync(userInitiated: Boolean, block: suspend () -> SyncResult) {
        if (userInitiated) {
            if (userSyncRunning) return
            userSyncRunning = true
        }
        activeSyncs++
        isSyncing.value = true
        viewModelScope.launch {
            try {
                val failed = block() is SyncResult.Failed
                lastSyncFailed.value = failed
                syncFailed.value = failed && (userInitiated || catalogRepository.lastSyncedAt.first() == null)
            } finally {
                if (userInitiated) userSyncRunning = false
                activeSyncs--
                isSyncing.value = activeSyncs > 0
            }
        }
    }

    fun dismissSyncError() {
        syncFailed.value = false
    }

    fun saveCurrentSearch(name: String) {
        viewModelScope.launch { savedSearchRepository.save(name, query.value) }
    }

    fun addToPlaylist(playlistId: Long, videoId: String) {
        viewModelScope.launch {
            val added = playlistRepository.addVideo(playlistId, videoId)
            val name = playlistRepository.getName(playlistId) ?: return@launch
            playlistNotice.value = PlaylistNotice(name, alreadyThere = !added)
        }
    }

    fun createPlaylistAndAdd(name: String, videoId: String) {
        viewModelScope.launch {
            val playlistId = playlistRepository.create(name)
            playlistRepository.addVideo(playlistId, videoId)
            playlistNotice.value = PlaylistNotice(name.trim(), alreadyThere = false)
        }
    }

    fun dismissPlaylistNotice() {
        playlistNotice.value = null
    }

    private fun updateQuery(transform: (SearchQuery) -> SearchQuery) {
        query.update(transform)
        savedStateHandle.saveQuery(query.value)
    }

    private companion object {
        const val STOP_TIMEOUT_MS = 5_000L
        const val TEXT_DEBOUNCE_MS = 250L
        val AUTO_REFRESH_MAX_AGE: Duration = Duration.ofMinutes(15)
    }
}

// SearchQuery is not Parcelable, so it is stored field by field. The sort key
// doubles as the "a query was saved" marker, since it is always written.
private const val KEY_TEXT = "query.text"
private const val KEY_CHANNEL = "query.channelId"
private const val KEY_MIN_DURATION = "query.minDuration"
private const val KEY_MAX_DURATION = "query.maxDuration"
private const val KEY_AFTER = "query.publishedAfter"
private const val KEY_BEFORE = "query.publishedBefore"
private const val KEY_SORT = "query.sort"

private fun SavedStateHandle.saveQuery(query: SearchQuery) {
    this[KEY_TEXT] = query.text
    this[KEY_CHANNEL] = query.channelId
    this[KEY_MIN_DURATION] = query.minDurationSeconds
    this[KEY_MAX_DURATION] = query.maxDurationSeconds
    this[KEY_AFTER] = query.publishedAfter?.toEpochMilli()
    this[KEY_BEFORE] = query.publishedBefore?.toEpochMilli()
    this[KEY_SORT] = query.sortOrder.name
}

private fun SavedStateHandle.restoreQuery(): SearchQuery? {
    val sort = get<String>(KEY_SORT) ?: return null
    return SearchQuery(
        text = get<String>(KEY_TEXT).orEmpty(),
        channelId = get<String>(KEY_CHANNEL),
        minDurationSeconds = get<Int>(KEY_MIN_DURATION),
        maxDurationSeconds = get<Int>(KEY_MAX_DURATION),
        publishedAfter = get<Long>(KEY_AFTER)?.let(Instant::ofEpochMilli),
        publishedBefore = get<Long>(KEY_BEFORE)?.let(Instant::ofEpochMilli),
        sortOrder = SortOrder.entries.firstOrNull { it.name == sort } ?: SortOrder.NEWEST,
    )
}
