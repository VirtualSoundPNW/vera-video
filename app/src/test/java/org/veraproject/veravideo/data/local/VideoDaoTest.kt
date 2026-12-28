package org.veraproject.veravideo.data.local

import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.google.common.truth.Truth.assertThat
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.veraproject.veravideo.domain.SearchQuery
import org.veraproject.veravideo.domain.SortOrder
import org.veraproject.veravideo.testing.searchAll
import java.time.Instant

@RunWith(RobolectricTestRunner::class)
class VideoDaoTest {

    private lateinit var database: VeraDatabase
    private lateinit var dao: VideoDao

    @Before
    fun setUp() {
        database = Room.inMemoryDatabaseBuilder(
            ApplicationProvider.getApplicationContext(),
            VeraDatabase::class.java,
        ).allowMainThreadQueries().build()
        dao = database.videoDao()
    }

    @After
    fun tearDown() = database.close()

    private fun video(
        id: String,
        title: String = "Video $id",
        description: String = "",
        channelId: String = "UCvera",
        channelTitle: String = "The Vera Project",
        publishedAt: Instant = Instant.parse("2026-01-01T00:00:00Z"),
        durationSeconds: Int? = 300,
        tags: List<String> = emptyList(),
        status: String = VideoStatus.ACTIVE,
        updatedAt: Instant = Instant.parse("2026-07-01T00:00:00Z"),
    ) = VideoEntity(
        videoId = id,
        title = title,
        description = description,
        channelId = channelId,
        channelTitle = channelTitle,
        publishedAt = publishedAt,
        durationSeconds = durationSeconds,
        thumbnailUrl = null,
        tags = tags,
        status = status,
        updatedAt = updatedAt,
    )

    private suspend fun search(query: SearchQuery) = dao.searchAll(query).map { it.videoId }

    // ---- full-text search -------------------------------------------------

    // The FTS table is external-content: it holds no data of its own and relies
    // on Room's generated triggers. If those were absent, search would silently
    // return nothing, so this is the load-bearing test for the whole feature.
    @Test
    fun `finds a video by a word in its title`() = runTest {
        dao.upsertAll(listOf(video("a", title = "Chastity Belt live set"), video("b", title = "Unrelated")))

        assertThat(search(SearchQuery(text = "chastity"))).containsExactly("a")
    }

    @Test
    fun `matches on a prefix so results appear while typing`() = runTest {
        dao.upsertAll(listOf(video("a", title = "Chastity Belt live set")))

        assertThat(search(SearchQuery(text = "chast"))).containsExactly("a")
    }

    @Test
    fun `searches the description as well as the title`() = runTest {
        dao.upsertAll(listOf(video("a", title = "Live set", description = "Recorded at the matinee show")))

        assertThat(search(SearchQuery(text = "matinee"))).containsExactly("a")
    }

    @Test
    fun `searches tags`() = runTest {
        dao.upsertAll(listOf(video("a", title = "Live set", tags = listOf("punk", "all ages"))))

        assertThat(search(SearchQuery(text = "punk"))).containsExactly("a")
    }

    @Test
    fun `searches the channel name`() = runTest {
        dao.upsertAll(listOf(video("a", title = "Set", channelTitle = "KEXP")))

        assertThat(search(SearchQuery(text = "kexp"))).containsExactly("a")
    }

    @Test
    fun `multiple words must all match`() = runTest {
        // Neutral channel title: the default one contains "Vera", which would
        // legitimately match both rows via the channel name.
        dao.upsertAll(
            listOf(
                video("both", title = "Chastity Belt at Vera", channelTitle = "Live Sets"),
                video("one", title = "Chastity Belt at the Showbox", channelTitle = "Live Sets"),
            ),
        )

        assertThat(search(SearchQuery(text = "chastity vera"))).containsExactly("both")
    }

    @Test
    fun `is case insensitive`() = runTest {
        dao.upsertAll(listOf(video("a", title = "Chastity Belt")))

        assertThat(search(SearchQuery(text = "CHASTITY"))).containsExactly("a")
    }

    // The FTS index must track edits, or a renamed video stays findable only by
    // its old title.
    @Test
    fun `reflects an updated title`() = runTest {
        dao.upsertAll(listOf(video("a", title = "Original title")))
        dao.upsertAll(listOf(video("a", title = "Renamed to Chastity Belt")))

        assertThat(search(SearchQuery(text = "chastity"))).containsExactly("a")
        assertThat(search(SearchQuery(text = "original"))).isEmpty()
    }

    @Test
    fun `stops matching a deleted video`() = runTest {
        dao.upsertAll(listOf(video("a", title = "Chastity Belt")))
        dao.clearUnreferenced()

        assertThat(search(SearchQuery(text = "chastity"))).isEmpty()
    }

    // The unicode61 tokenizer folds case and strips diacritics, so a band name
    // is found however it is typed. The default `simple` tokenizer did neither
    // for non-ASCII text.
    @Test
    fun `matches accented names without the accent`() = runTest {
        dao.upsertAll(listOf(video("a", title = "Sigur Rós live")))

        assertThat(search(SearchQuery(text = "ros"))).containsExactly("a")
        assertThat(search(SearchQuery(text = "Rós"))).containsExactly("a")
    }

    @Test
    fun `folds case of non-ASCII letters`() = runTest {
        dao.upsertAll(listOf(video("a", title = "Élan Vital")))

        assertThat(search(SearchQuery(text = "élan"))).containsExactly("a")
        assertThat(search(SearchQuery(text = "ÉLAN"))).containsExactly("a")
    }

    // Video ids are random text; indexing them made short queries match
    // videos that had nothing to do with what was typed.
    @Test
    fun `does not match on the video id`() = runTest {
        dao.upsertAll(listOf(video("dQw4w9WgXcQ", title = "Something else entirely")))

        assertThat(search(SearchQuery(text = "dqw"))).isEmpty()
    }

    @Test
    fun `counts the same videos the search returns`() = runTest {
        dao.upsertAll(
            listOf(
                video("a", title = "Chastity Belt", durationSeconds = 900),
                video("b", title = "Chastity Belt acoustic", durationSeconds = 120),
                video("c", title = "Something else"),
                video("d", title = "Chastity Belt", status = VideoStatus.REMOVED),
            ),
        )
        val query = SearchQuery(text = "chastity", minDurationSeconds = 600)

        assertThat(dao.count(query).first()).isEqualTo(search(query).size)
        assertThat(dao.count(query).first()).isEqualTo(1)
        assertThat(dao.count(SearchQuery()).first()).isEqualTo(3)
    }

    // Punctuation is FTS MATCH syntax; unsanitized input throws rather than
    // returning no results, which would crash the search box mid-typing.
    @Test
    fun `does not crash on punctuation that is FTS syntax`() = runTest {
        dao.upsertAll(listOf(video("a", title = "Chastity Belt")))

        listOf("\"", "-", "*", "^", "chastity \"belt", "NOT belt", "a OR b", "(", ":").forEach { input ->
            dao.searchAll(SearchQuery(text = input))
        }
    }

    @Test
    fun `blank text returns everything rather than nothing`() = runTest {
        dao.upsertAll(listOf(video("a"), video("b")))

        assertThat(search(SearchQuery(text = "   "))).containsExactly("a", "b")
    }

    @Test
    fun `punctuation-only text is treated as no search`() = runTest {
        dao.upsertAll(listOf(video("a"), video("b")))

        assertThat(search(SearchQuery(text = "!!!"))).containsExactly("a", "b")
    }

    // ---- filters ----------------------------------------------------------

    @Test
    fun `excludes removed videos from browsing`() = runTest {
        dao.upsertAll(listOf(video("live"), video("gone", status = VideoStatus.REMOVED)))

        assertThat(search(SearchQuery())).containsExactly("live")
    }

    @Test
    fun `filters by channel`() = runTest {
        dao.upsertAll(listOf(video("a", channelId = "UCvera"), video("b", channelId = "UCother")))

        assertThat(search(SearchQuery(channelId = "UCother"))).containsExactly("b")
    }

    @Test
    fun `filters by minimum duration`() = runTest {
        dao.upsertAll(listOf(video("short", durationSeconds = 60), video("long", durationSeconds = 3600)))

        assertThat(search(SearchQuery(minDurationSeconds = 600))).containsExactly("long")
    }

    @Test
    fun `filters by maximum duration`() = runTest {
        dao.upsertAll(listOf(video("short", durationSeconds = 60), video("long", durationSeconds = 3600)))

        assertThat(search(SearchQuery(maxDurationSeconds = 600))).containsExactly("short")
    }

    @Test
    fun `filters by published date range`() = runTest {
        dao.upsertAll(
            listOf(
                video("old", publishedAt = Instant.parse("2020-01-01T00:00:00Z")),
                video("new", publishedAt = Instant.parse("2026-06-01T00:00:00Z")),
            ),
        )

        assertThat(search(SearchQuery(publishedAfter = Instant.parse("2025-01-01T00:00:00Z"))))
            .containsExactly("new")
    }

    @Test
    fun `filters by published-before bound`() = runTest {
        dao.upsertAll(
            listOf(
                video("old", publishedAt = Instant.parse("2020-01-01T00:00:00Z")),
                video("new", publishedAt = Instant.parse("2026-06-01T00:00:00Z")),
            ),
        )

        assertThat(search(SearchQuery(publishedBefore = Instant.parse("2025-01-01T00:00:00Z"))))
            .containsExactly("old")
    }

    // The "between" case the date-range picker produces. Both bounds are
    // inclusive: the picker's upper bound is the last instant of the chosen day,
    // so a video published any time that day still falls inside the window.
    @Test
    fun `filters by a two-sided published range inclusively`() = runTest {
        dao.upsertAll(
            listOf(
                video("before", publishedAt = Instant.parse("2023-12-31T23:59:59Z")),
                video("startEdge", publishedAt = Instant.parse("2024-01-01T00:00:00Z")),
                video("inside", publishedAt = Instant.parse("2024-06-15T12:00:00Z")),
                video("endEdge", publishedAt = Instant.parse("2024-12-31T23:59:59.999Z")),
                video("after", publishedAt = Instant.parse("2025-01-01T00:00:00Z")),
            ),
        )

        val results = search(
            SearchQuery(
                publishedAfter = Instant.parse("2024-01-01T00:00:00Z"),
                publishedBefore = Instant.parse("2024-12-31T23:59:59.999Z"),
            ),
        )

        assertThat(results).containsExactly("startEdge", "inside", "endEdge")
    }

    @Test
    fun `combines text search with filters`() = runTest {
        dao.upsertAll(
            listOf(
                video("match", title = "Chastity Belt", channelId = "UCvera", durationSeconds = 1200),
                video("wrongChannel", title = "Chastity Belt", channelId = "UCother", durationSeconds = 1200),
                video("tooShort", title = "Chastity Belt", channelId = "UCvera", durationSeconds = 30),
            ),
        )

        val results = search(
            SearchQuery(text = "chastity", channelId = "UCvera", minDurationSeconds = 600),
        )

        assertThat(results).containsExactly("match")
    }

    // ---- sorting ----------------------------------------------------------

    @Test
    fun `sorts newest first by default`() = runTest {
        dao.upsertAll(
            listOf(
                video("old", publishedAt = Instant.parse("2020-01-01T00:00:00Z")),
                video("new", publishedAt = Instant.parse("2026-06-01T00:00:00Z")),
            ),
        )

        assertThat(search(SearchQuery())).containsExactly("new", "old").inOrder()
    }

    @Test
    fun `sorts oldest first`() = runTest {
        dao.upsertAll(
            listOf(
                video("old", publishedAt = Instant.parse("2020-01-01T00:00:00Z")),
                video("new", publishedAt = Instant.parse("2026-06-01T00:00:00Z")),
            ),
        )

        assertThat(search(SearchQuery(sortOrder = SortOrder.OLDEST))).containsExactly("old", "new").inOrder()
    }

    @Test
    fun `sorts longest first`() = runTest {
        dao.upsertAll(listOf(video("short", durationSeconds = 60), video("long", durationSeconds = 3600)))

        assertThat(search(SearchQuery(sortOrder = SortOrder.LONGEST))).containsExactly("long", "short").inOrder()
    }

    // Equal sort keys (many videos have no duration) are ordered by id, so rows
    // do not swap places between emissions.
    @Test
    fun `breaks sort ties by video id`() = runTest {
        dao.upsertAll(
            listOf(
                video("c", durationSeconds = null),
                video("a", durationSeconds = null),
                video("b", durationSeconds = null),
            ),
        )

        assertThat(search(SearchQuery(sortOrder = SortOrder.LONGEST))).containsExactly("a", "b", "c").inOrder()
    }

    @Test
    fun `sorts by title ignoring case`() = runTest {
        dao.upsertAll(listOf(video("b", title = "banana"), video("a", title = "Apple")))

        assertThat(search(SearchQuery(sortOrder = SortOrder.TITLE))).containsExactly("a", "b").inOrder()
    }

    // ---- other queries ----------------------------------------------------

    // Older rows can keep a renamed channel's old title. Grouping by title too
    // would list the channel twice, each entry with part of its count.
    @Test
    fun `a renamed channel is listed once, under its newest title`() = runTest {
        dao.upsertAll(
            listOf(
                video("old", channelId = "UCvera", channelTitle = "Vera Project", publishedAt = Instant.parse("2025-01-01T00:00:00Z")),
                video("new", channelId = "UCvera", channelTitle = "The Vera Project", publishedAt = Instant.parse("2026-01-01T00:00:00Z")),
            ),
        )

        val channels = dao.observeChannels().first()

        assertThat(channels).containsExactly(ChannelSummary("UCvera", "The Vera Project", 2))
    }

    @Test
    fun `groups channels with counts and ignores removed videos`() = runTest {
        dao.upsertAll(
            listOf(
                video("a", channelId = "UCvera", channelTitle = "Vera"),
                video("b", channelId = "UCvera", channelTitle = "Vera"),
                video("c", channelId = "UCkexp", channelTitle = "KEXP"),
                video("d", channelId = "UCkexp", channelTitle = "KEXP", status = VideoStatus.REMOVED),
            ),
        )

        val channels = dao.observeChannels().first()

        assertThat(channels).hasSize(2)
        assertThat(channels.first { it.channelId == "UCvera" }.videoCount).isEqualTo(2)
        assertThat(channels.first { it.channelId == "UCkexp" }.videoCount).isEqualTo(1)
    }

    @Test
    fun `upsert preserves tags round trip`() = runTest {
        dao.upsertAll(listOf(video("a", tags = listOf("punk", "all ages", "seattle"))))

        val stored = dao.observeVideo("a").first()!!

        assertThat(stored.tags).containsExactly("punk", "all ages", "seattle").inOrder()
    }

    @Test
    fun `the active count excludes removed videos`() = runTest {
        dao.upsertAll(listOf(video("live"), video("gone", status = VideoStatus.REMOVED)))

        assertThat(dao.activeCount()).isEqualTo(1)
    }

    @Test
    fun `updateStatus marks videos removed`() = runTest {
        dao.upsertAll(listOf(video("a"), video("b")))

        dao.updateStatus(listOf("a"), VideoStatus.REMOVED)

        assertThat(search(SearchQuery())).containsExactly("b")
    }

    // ---- applying a catalog response ---------------------------------------

    private suspend fun applyFull(vararg videos: VideoEntity) =
        dao.applyCatalog(videos.toList(), videos.mapTo(HashSet()) { it.videoId }, isDelta = false)

    // The backend only advances updatedAt on a real change. Rewriting a row
    // that did not change costs a failed INSERT, an UPDATE and an FTS reindex,
    // for every video, on every full sync. The title differs here only to
    // make a skipped write observable.
    @Test
    fun `a full sync skips rows whose version has not changed`() = runTest {
        dao.upsertAll(listOf(video("a", title = "Stored")))

        applyFull(video("a", title = "Resent"))

        assertThat(dao.observeVideo("a").first()!!.title).isEqualTo("Stored")
    }

    @Test
    fun `a full sync writes rows with a newer version`() = runTest {
        dao.upsertAll(listOf(video("a", title = "Old")))

        applyFull(video("a", title = "New", updatedAt = Instant.parse("2026-07-02T00:00:00Z")))

        assertThat(dao.observeVideo("a").first()!!.title).isEqualTo("New")
        assertThat(search(SearchQuery(text = "new"))).containsExactly("a")
    }

    // A video retired locally (say, by an earlier full sync that missed it)
    // and listed again unchanged must come back, though its version is equal.
    @Test
    fun `a full sync reactivates a retired row even at the same version`() = runTest {
        dao.upsertAll(listOf(video("a", status = VideoStatus.REMOVED)))

        applyFull(video("a"))

        assertThat(dao.observeVideo("a").first()!!.status).isEqualTo(VideoStatus.ACTIVE)
    }

    @Test
    fun `a full sync does not retire a video the response listed but could not parse`() = runTest {
        dao.upsertAll(listOf(video("a"), video("unparsed")))

        val retired = dao.applyCatalog(listOf(video("a")), listedIds = setOf("a", "unparsed"), isDelta = false)

        assertThat(retired).isEqualTo(0)
        assertThat(search(SearchQuery())).containsExactly("a", "unparsed")
    }

    @Test
    fun `a delta counts only videos it newly removes`() = runTest {
        dao.upsertAll(listOf(video("a"), video("gone", status = VideoStatus.REMOVED)))
        val later = Instant.parse("2026-07-02T00:00:00Z")

        val removed = dao.applyCatalog(
            listOf(
                video("a", status = VideoStatus.REMOVED, updatedAt = later),
                video("gone", status = VideoStatus.REMOVED, updatedAt = later),
            ),
            listedIds = setOf("a", "gone"),
            isDelta = true,
        )

        assertThat(removed).isEqualTo(1)
    }
}
