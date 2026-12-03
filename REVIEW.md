# Code Review: Vera-Video (Android)

Reviewed 2026-12-01 against `main` @ `d5c8f03`. This review covers the whole
repository: app source, tests, Gradle build, manifest and resources, and CI.
Nothing was run on a device. Findings come from reading the code, and the
ones that depend on runtime behaviour say so.

Severity key:

- **High**: crash, data loss, or a feature that does not work.
- **Medium**: wrong behaviour in a plausible situation, or a real performance or memory cost.
- **Low**: polish, dead code, small inefficiencies.
- **Idea**: an improvement, not a defect.

Paths are relative to `app/src/main/java/org/veraproject/veravideo/` unless
they start at the repository root.

## Status

Findings #1–#27 are addressed on branch `fix/review-findings` (PR #30), with
tests for the behavioural ones. From the Ideas section, the PR also does the
periodic full sync, `ExistingPeriodicWorkPolicy.UPDATE` with a retry cap,
`distinctUntilChanged()` on repository flows, and `INSERT OR IGNORE` in
`addVideo`.

#9 is fully addressed: lists select a projection without descriptions or
tags, and Browse pages through results with Paging 3 (40 rows per load, at
most 200 held).

Partially addressed:

- **#12:** the WAL file is backed up and the sync cursor is not, but the
  catalog still shares a database file with user data (see "Split the
  databases").

Done from Ideas: Paging 3, and the "last synced" indicator.

Still open from Ideas: split databases, type-safe Navigation,
thumbnail size (a backend question), and drag-to-reorder.

---

## Summary

| # | Severity | Area | Finding |
|---|---|---|---|
| 1 | High | Sync | A non-JSON or malformed 200 response crashes the app |
| 2 | High | Dev setup | The documented `http://10.0.2.2:8787/` local backend is blocked as cleartext |
| 3 | Medium | Sync | Overlapping syncs (launch, pull-to-refresh, WorkManager) are not serialized |
| 4 | Medium | Sync | A 304 without an `ETag` header erases the stored ETag |
| 5 | Medium | Sync | `apply()` is not one transaction: torn state and an invalidation storm |
| 6 | Medium | Search | The FTS `simple` tokenizer ignores accents and non-ASCII case |
| 7 | Medium | Search | `videoId` is full-text indexed, so short queries match random video IDs |
| 8 | Medium | Memory/Perf | Saved Searches loads every matching row only to count them |
| 9 | Medium | Memory/Perf | Browse loads whole `VideoEntity` rows, descriptions included, for every match |
| 10 | Medium | Player | Rotating the device restarts the video from 0:00 |
| 11 | Medium | UI | The "unavailable" thumbnail dimming draws behind the image, so it is invisible |
| 12 | Medium | Backup | Backup includes the catalog, omits the WAL file, and restores the sync cursor |
| 13 | Medium | Playlists | Orphaned `playlist_items` give wrong counts and make reorder move the wrong row (latent) |
| 14 | Low/Medium | Layout | Nested Scaffolds probably apply system-bar insets twice |
| 15 | Low | Sync | Delta sync permanently skips videos dropped for malformed timestamps |
| 16 | Low | Player | "Open in YouTube" and share can throw `ActivityNotFoundException` |
| 17 | Low | Perf | Duplicate queries in playlist detail and the player |
| 18 | Low | Perf | A `DateTimeFormatter` is built on every row composition |
| 19 | Low | Search | Sorts have no tiebreaker, so equal keys can reorder between emissions |
| 20 | Low | Playlists | `observePlaylistIdsContaining` scans `playlist_items` (no `videoId` index) |
| 21 | Low | State | Browse query and filters are lost on process death; every new Browse VM re-syncs |
| 22 | Low | UI | Empty-state flashes and a stuck "loading" state |
| 23 | Low | i18n | Hardcoded English in `SearchQuery.describe()` and a fixed date pattern |
| 24 | Low | Dead code | Unused DAO/repository methods and unused dependencies |
| 25 | Low | Build/Docs | Stale and contradictory comments (Robolectric SDK pin, Netty) |
| 26 | Low | CI | Release/R8 is never built in CI; workflow permissions and action pinning |
| 27 | Low | Tests | Gaps in coverage around the failure modes above |
| — | Idea | — | Improvement opportunities (section at the end) |

---

## High

### 1. A malformed or non-JSON 200 response crashes the app

`data/CatalogRepository.kt:61-84` catches only `IOException` and
`retrofit2.HttpException`. Decoding errors from kotlinx.serialization
(`SerializationException` / `JsonDecodingException`, which are
`IllegalArgumentException`s) propagate out of `sync()`. Room/SQLite exceptions
from `apply()` propagate the same way.

Failure scenario: the phone is on a captive-portal Wi-Fi network that answers
every request with a `200 text/html` login page. Or the backend ships a
response missing the required `generatedAt` field (`CatalogResponseDto` gives
it no default). Then:

- `BrowseViewModel.refresh()` (`ui/browse/BrowseViewModel.kt:129-136`) runs
  `sync()` inside `viewModelScope.launch` with no handler, so the exception is
  uncaught and **the app crashes on launch**. `refresh()` is called from
  `init`.
- `isSyncing` would also stay `true` forever if anything caught it higher up,
  because it is reset only on the success path.
- `CatalogSyncWorker` fails the run instead of retrying.

Fix: in `sync()`, also catch `SerializationException` (and probably
`SQLiteException`), mapping them to `SyncResult.Failed`, while still letting
`CancellationException` through. Reset `isSyncing` in a `finally`. Add a
MockWebServer test that returns an HTML body with status 200.

### 2. The documented local-backend URL is blocked as cleartext

`CLAUDE.md` and `app/build.gradle.kts:65-66` tell developers to build with
`-Pvera.catalog.baseUrl=http://10.0.2.2:8787/`. The app targets SDK 37 and
has no `networkSecurityConfig` or `usesCleartextTraffic`, so cleartext HTTP is
refused. OkHttp throws `UnknownServiceException: CLEARTEXT communication to
10.0.2.2 not permitted by network security policy`. Today that becomes
`SyncResult.Failed` and a "sync failed" snackbar.

Fix: add `src/debug/res/xml/network_security_config.xml` that permits
cleartext only for `10.0.2.2` and `localhost`, and reference it from a
`src/debug/AndroidManifest.xml` overlay, so release builds stay HTTPS-only.

---

## Medium

### 3. Overlapping syncs are not serialized

Three things can call `CatalogRepository.sync()` at the same time:

- the `BrowseViewModel` `init` refresh,
- pull-to-refresh,
- the periodic `CatalogSyncWorker`.

Every new `BrowseViewModel` also triggers another sync, for example opening a
saved search, which pops and recreates Browse (`ui/VeraVideoAppUi.kt:82-84`).

Two concurrent runs read the same cursor and ETag, both download the catalog,
and both call `recordSync`. The last writer wins, so a full sync that finishes
after a delta can rewind the cursor. If a full and a delta interleave, the
full sync's reconciliation can also mark a video removed that the delta had
just re-activated.

Fix: guard `sync()` with a `Mutex`. If a sync is already running, either
await its result or return early. Consider `ExistingPeriodicWorkPolicy` plus a
one-time `enqueueUniqueWork(KEEP)` for user refreshes, so WorkManager is the
single runner.

### 4. A 304 without an `ETag` header erases the stored ETag

`data/CatalogRepository.kt:67` records `response.headers()["ETag"]` on a 304,
and `SyncPrefs.recordSync` (`data/prefs/SyncPrefs.kt:42`) **removes** the key
when that value is null. RFC 9110 says a 304 *should* repeat the ETag, but it
is not required, and proxies or Workers code may drop it. When it is dropped,
the next request goes out with no `If-None-Match`, so every other sync is a
full 200 instead of a 304.

Fix: on 304, pass the previously stored ETag when the header is absent, or
make `recordSync` keep the old ETag on null for the 304 path. Separately,
confirm with `vera-video-backend` that its ETag identifies catalog state, not
the bytes of one `since=` response. The app sends the ETag from the previous
request together with a *new* cursor, which only works if the ETag is
independent of `since`.

### 5. `apply()` is not one transaction

`data/CatalogRepository.kt:86-109` runs `upsertAll`, then
`activeVideoIds()`, then one `updateStatus` per 500-id chunk, each in its own
transaction. This has two consequences:

- **Torn state.** If the process dies between steps, rows are upserted but
  stale ones are not retired. The cursor is not saved either, so the next sync
  repeats the work. That is mostly self-healing, but only by luck of ordering.
- **Invalidation storm.** Each write invalidates `videos`, so every observing
  Flow re-runs its query once per step: Browse search, channel list, active
  count, playlist summaries, and every saved-search query (see #8). A full
  sync that retires 2,000 videos triggers about 6 rounds of every query.

Fix: wrap the body in `database.withTransaction { … }`, or move it into a
`@Transaction` DAO method. While doing that, the reconciliation can be pure
SQL: insert the returned IDs into a temp table, then run
`UPDATE videos SET status='removed' WHERE status='active' AND videoId NOT IN
(SELECT id FROM temp)`. That avoids loading every active ID into a Kotlin
`List`.

Also note that `SyncResult.Updated.added` is really "upserted" (it counts
updates and removals too). The log line says "upserted", but the field name
misleads.

### 6. The FTS `simple` tokenizer ignores accents and non-ASCII case

`@Fts4(contentEntity = VideoEntity::class)` (`data/local/Entities.kt:47`)
uses Room's default tokenizer, `simple`. That tokenizer case-folds ASCII only
and treats every non-ASCII code point as a literal token character. The
problems:

- Searching `ros` does not find "Sigur Rós".
- `ÉLAN` does not match "élan".
- Curly apostrophes and dashes become parts of tokens.

`FtsQuery` (`data/local/FtsQuery.kt`) splits on Unicode categories, so the
sanitizer and the index disagree about what a token is. The test
`keeps accented letters so band names stay searchable` only checks the
sanitizer string, never a real MATCH.

Fix: `@Fts4(contentEntity = …, tokenizer = FtsOptions.TOKENIZER_UNICODE61,
tokenizerArgs = ["remove_diacritics=2"])`. Check that the minimum API level's
SQLite supports `remove_diacritics=2`; if it does not, use `=1`. This changes
the schema and needs a Room migration (see #7: do both in one migration).
Add a `VideoDaoTest` case that searches `ros` and expects "Rós".

### 7. `videoId` is full-text indexed

`VideoFtsEntity` (`data/local/Entities.kt:49-55`) includes `videoId`, so it
is tokenized and searchable. YouTube IDs are 11 random characters, so a
one- or two-letter prefix query (`dq*`) matches videos whose ID happens to
start with those letters. That produces unexplained results and makes the
index larger.

The search query then joins back through that column:
`videoId IN (SELECT videoId FROM videos_fts …)` (`data/local/VideoDao.kt:82`).
For an external-content table, that reads `videoId` from `videos` by rowid,
then probes `videos`' TEXT primary-key index again.

Fix: drop `videoId` from the FTS entity, or list it in `notIndexed`, and join
on rowid: `rowid IN (SELECT rowid FROM videos_fts WHERE videos_fts MATCH ?)`.
This also needs a migration (combine it with #6). Note that
`fallbackToDestructiveMigration` is **not** an option, because it would delete
playlists.

### 8. Saved Searches loads every matching row only to count them

`ui/searches/SavedSearchesViewModel.kt:47` runs
`catalogRepository.observeVideos(search.query)` for **each** saved search.
That is a full `SELECT *`, mapped to domain `Video` objects, kept only for
`.size`. With N saved searches and a catalog of a few thousand videos, the
screen holds N full copies of the catalog's matching rows, descriptions and
tags included. It re-runs all of them on every write to `videos`, including
each sync step (#5).

Fix: add a count variant of the query builder,
`SELECT COUNT(*) FROM videos WHERE …` (same WHERE clause and bindings, no
ORDER BY), exposed as `@RawQuery(observedEntities = …) fun countRaw(...):
Flow<Int>`. Apply `distinctUntilChanged()` so unchanged counts do not
recompose.

### 9. Browse loads whole rows, descriptions included, for every match

`VideoDao.buildSearchQuery` selects `*`, so every Browse emission
materializes `description` (up to 5,000 characters on YouTube) and `tags`
for every matching video, then maps each to a domain `Video`. That happens on
every debounced keystroke, every filter tap, and every catalog write. The list
row (`ui/components/VideoRow.kt`) needs only id, title, channel, date,
duration and thumbnail.

Fix, in order of effort:

1. Select a projection (`VideoListItem`) without `description` and `tags`.
2. Add `distinctUntilChanged()` on the repository flows.
3. For a catalog that will keep growing, use Paging 3 (`PagingSource` from
   the raw query) so only visible pages are in memory.

### 10. Rotating the device restarts the video from 0:00

The activity does not handle configuration changes, and `EmbeddedPlayer`
(`ui/player/PlayerScreen.kt:209-212`) always calls
`loadVideo(videoId, 0f)`. A rotation, dark-mode toggle or locale change
recreates the `YouTubePlayerView`, and the video starts over. This is the
most common way users will run into it, because rotating to watch is natural.

Fix: track the current second with `YouTubePlayerTracker` or `onCurrentSecond`,
store it in `PlayerViewModel` (and `SavedStateHandle`), and pass it to
`loadVideo`. Alternatively, handle `orientation|screenSize|screenLayout|
smallestScreenSize` config changes on the activity and add a proper
fullscreen mode. Both are compatible with the IFrame-only ToS constraint.

### 11. The "unavailable" thumbnail dimming is invisible

`ui/components/VideoRow.kt:124` dims removed videos with
`Modifier.background(scrim)` on the `AsyncImage`. `background` draws
*behind* the node's content, so once the thumbnail loads it covers the scrim
completely. The dimming shows only when the image fails to load.

Fix: draw the scrim on top, either with
`Modifier.drawWithContent { drawContent(); drawRect(scrim) }`, with
`alpha = 0.5f`, or with a desaturating `colorFilter` on `AsyncImage`.

### 12. Backup includes the catalog, omits the WAL file, and restores the sync cursor

`res/xml/backup_rules.xml` and `res/xml/data_extraction_rules.xml` say the
catalog "is a cache… so it is excluded". It is not. The catalog lives in the
same file, `vera-video.db`, as playlists and saved searches, and that whole
file is included. Specifically:

- **Size.** The catalog, with descriptions, counts against the 25 MB Auto
  Backup quota. If the backup exceeds the quota, it stops happening, and that
  loses the user's playlists.
- **WAL.** Room uses WAL journaling, and only `vera-video.db` is listed, not
  `vera-video.db-wal`. Recent playlist edits that have not been checkpointed
  are not backed up.
- **Cursor/DB mismatch.** On Android 12+, `datastore/` (the sync cursor and
  ETag) is backed up with the DB. If the restored DB is behind the restored
  cursor (see WAL above), delta sync never re-fetches the missing videos, and
  the catalog stays incomplete until a full sync, which nothing triggers.
- On Android 11 and below, `backup_rules.xml` includes `sharedpref`, but
  DataStore does not use SharedPreferences, so that include does nothing.

Fix: move the catalog into its own database (`catalog.db`, excluded from
backup) and keep user data in `user.db`. Alternatively, exclude `datastore/`
so a restored install always does a full sync. Include the `-wal` file, or
checkpoint before backup.

### 13. Orphaned playlist items give wrong counts and make reorder move the wrong row (latent)

`PlaylistDao.observePlaylistVideos` (`data/local/PlaylistDao.kt:56-64`) uses
an INNER JOIN to `videos`. `observePlaylists` counts `playlist_items`
without the join, and `moveVideo` reorders by index over
`orderedVideoIds()`, which also comes from `playlist_items` without the join.
If any `playlist_items` row has no matching `videos` row:

- The Playlists list says "5 videos" while the detail screen shows 3.
- `moveVideo(index, index - 1)` from `PlaylistDetailScreen.kt:123-124` uses
  indices from the joined list, so it **moves the wrong item**.

Two pieces of code can produce such rows: `CatalogRepository.clearCache()`
and `VideoDao.replaceAll()`. Both `DELETE FROM videos`, which contradicts the
"videos are never deleted" rule. After that, removed videos never come back,
because a full sync lists only active ones. Neither method is reachable from
the UI today, so this is latent, but it is one "Clear cache" settings item
away.

Fix:

- Delete `replaceAll`, and make `clearCache` keep rows that playlists
  reference.
- Reorder by `videoId` rather than index (`moveVideo(playlistId, videoId,
  toIndex)`). That also removes the race where two quick taps act on stale
  indices.
- Make the count and the cover query consistent with the detail query.

### 14. Nested Scaffolds probably apply system-bar insets twice

This needs a device check. The outer `Scaffold` in `ui/VeraVideoAppUi.kt:63`
applies `.padding(padding)` to the `NavHost` without
`consumeWindowInsets(padding)`. Each inner screen's `Scaffold`, using the
default `contentWindowInsets = systemBars`, then pads for the navigation bar
again, which leaves an extra gap above the bottom bar on gesture-nav devices.

Fix: add `.consumeWindowInsets(padding)` after `.padding(padding)`, or set
`contentWindowInsets = WindowInsets(0)` on the inner Scaffolds that sit under
the bottom bar.

---

## Low

### 15. Delta sync permanently skips videos dropped for malformed timestamps

`CatalogVideoDto.toEntity()` returns null for bad timestamps
(`data/Mappers.kt:21-23`), and that choice is reasonable. In a **delta**,
though, the cursor still advances past the dropped row, so the video is never
fetched again until a full sync, and only a cleared cursor triggers one. In a
**full** sync, a dropped video that already exists locally is marked
`removed`. At minimum, log the dropped IDs. Consider a periodic full sync
(see Ideas) as a safety net.

### 16. Share and "Open in YouTube" can throw `ActivityNotFoundException`

`ui/player/PlayerScreen.kt:90,98` and
`ui/playlists/PlaylistDetailScreen.kt:75` call `startActivity` unguarded.
Browse's overflow menu already wraps its launches in `runCatching` and shows a
snackbar. Do the same in these two screens. Devices with no browser, such as
work profiles and kiosk modes, do exist.

### 17. Duplicate queries in playlist detail and the player

- `PlaylistDetailViewModel` (`ui/playlists/PlaylistDetailViewModel.kt:41-43`)
  combines `observePlaylistWithVideos` and `observeUnavailableVideoIds`. Both
  run the same `observePlaylistVideos` SQL, so every change runs it twice.
- `PlayerViewModel.buildQueue` (`ui/player/PlayerViewModel.kt:56-59`) does the
  same with two `.first()` calls.
- Fix: return status with the video, for example a `PlaylistEntry(video,
  available)`, from one query.
- `PlaylistDetailUiState.playableVideos` and `PlayerUiState.upNext` are
  getters that allocate a new filtered list on every access (several per
  recomposition). Compute them once in the state constructor.
- `UpNextList` (`ui/player/PlayerScreen.kt:264`) iterates the whole queue and
  emits empty items for already-played indices. Use
  `items(state.upNext)` with an index offset.

### 18. A `DateTimeFormatter` is built on every row composition

`util/Formatting.kt:34` calls `DateTimeFormatter.ofPattern(...)` on every
call, and `VideoRow` calls it for every visible row on every recomposition.
The comment explains why there is no static cache: the locale can change.
A small cache keyed by `(locale, zone)`, or `remember(locale)` at the
composable level, avoids reparsing the pattern while still following locale
changes.

### 19. Sorts have no tiebreaker

`ORDER BY durationSeconds DESC`, `title COLLATE NOCASE` and `publishedAt`
(`data/local/VideoDao.kt:108-113`) have no secondary key. Rows with equal keys
can swap between emissions, which makes items in the `LazyColumn` jump. This
happens most with `LONGEST`, where many videos have a null duration. Append
`, videoId`.

### 20. `observePlaylistIdsContaining` scans `playlist_items`

The primary key is `(playlistId, videoId)` and the other index is
`(playlistId, position)`. A lookup by `videoId` alone scans the whole table.
Playlists are small, so this is cheap today. Add `Index("videoId")` alongside
the other migrations, or delete the method (#24).

### 21. Browse state is lost on process death, and every new Browse VM re-syncs

`BrowseViewModel.query` is a plain `MutableStateFlow`
(`ui/browse/BrowseViewModel.kt:54`). After process death, typed text and
filters are gone. If Browse was opened from a saved search, the saved search
is re-applied over whatever the user had changed. Back it with
`savedStateHandle.getMutableStateFlow`.

The saved search also loads asynchronously after the empty-query flow has
started, so the full catalog shows for a moment before the saved search
applies.

### 22. Empty-state flashes and a stuck "loading" state

- `PlaylistsScreen` and `SavedSearchesScreen` start from `emptyList()` and
  show their empty-state message until the first DB emission. Use a nullable
  initial value, or a loading flag as Browse does.
- `PlaylistDetailViewModel` sets `isLoading = playlist == null`. If the
  playlist was deleted, or the ID is bad, the screen stays blank forever.
- The `EmptyState` in `PlaylistDetailScreen.kt:95` ignores the Scaffold's
  `padding`.
- `PlayerViewModel` with an unknown `videoId` shows an empty player with no
  message.
- `PlayerUiState.isLoading` is never read.

### 23. Hardcoded English and a fixed date pattern

`SearchQuery.describe()` (`ui/searches/SavedSearchesScreen.kt:88-95`)
hardcodes "one channel", "duration filtered", "date filtered" and
"All videos". Move them to `strings.xml`.

`formatDate` uses the fixed pattern `"d MMM yyyy"`. Prefer
`DateTimeFormatter.ofLocalizedDate(FormatStyle.MEDIUM)` so each locale gets
its own ordering.

### 24. Dead code and unused dependencies

Never called from app code:

- `VideoDao.replaceAll` (and it is dangerous; see #13)
- `CatalogRepository.observeVideoAvailability`, `observeCatalogSize`,
  `lastSyncedAt`, `getVideos` (`getVideos` would also exceed SQLite's
  variable limit without chunking)
- `PlaylistRepository.observePlaylistIdsContaining`
- `BrowseViewModel.applyQuery`

Unused dependencies:

- `okhttp-logging` is a `debugImplementation`, but no interceptor is installed
  in `di/AppModule.kt`. Either wire it in for debug builds or drop it.
- `turbine` is declared but no test uses it.
- No `src/androidTest` exists, yet espresso, `compose-ui-test-junit4`,
  `work-testing` and the test runner are declared.

`Video.watchUrl` duplicates `ShareLinks.videoUrl`.

### 25. Stale and contradictory comments

- `app/src/test/resources/robolectric.properties` says "Robolectric 4.16 ships
  sandboxes up to API 36… Raise this once Robolectric supports 37".
  `app/build.gradle.kts:138-147` says "Robolectric 4.17 added SDK 37 support"
  and adds `--add-opens` flags for it, and the pinned version is 4.18.1.
  Either `sdk=36` can now become 37, or the comment and flags are wrong.
  `CLAUDE.md` repeats the "no sandbox for 37 yet" claim.
- `app/build.gradle.kts:163-180` says "Netty keeps the 4.1.x line binary
  compatible, so force the patched version" but forces **4.2.21**, which is a
  different minor line. The force may well be fine, but the comment's
  justification does not apply.
- The comment on `PlaylistDao.observePlaylistVideos` reads as if it argues
  against the INNER JOIN it then uses. Reword it.
- The backup XML comments claim the catalog is excluded (#12).
- `gradle.properties` sets `android.enableR8.fullMode=true` "explicitly". It
  is the default, and newer AGP versions warn about it. Drop it if AGP 9.5
  reports it as deprecated.

### 26. CI

- CI never builds the release variant, so R8/minify and keep-rule breakage
  (for example in kotlinx.serialization or the YouTube JS bridge) shows up
  only when a tag is pushed. Add an unsigned `:app:assembleRelease` to
  `ci.yml` (signing is already optional).
- `ci.yml` declares no `permissions:`. Add `permissions: contents: read`.
- `release.yml` holds signing secrets and `contents: write` but references
  actions by moving major tags (`@v7`, `@v5`, `@v4`, `@v6`). Pin these to
  commit SHAs; Dependabot's `github-actions` ecosystem can keep them current.
  `dependabot.yml` currently covers only `gradle`, so action versions are not
  updated automatically at all.
- `versionCode = 3` and `versionName = "0.1.2"` are hand-maintained, and
  `release.yml` does not check that the tag matches `versionName`. A
  mismatched tag produces a release whose APK reports a different version.

### 27. Test gaps

The existing tests are good and target the right silent-failure areas.
Missing:

- A sync test for a **non-JSON 200 body** (#1) and for a **304 without an
  ETag** (#4).
- A real MATCH test for **accented and non-ASCII case** (#6), and one showing
  a short query does **not** match by video ID (#7).
- A test for concurrent `sync()` calls (#3).
- The test `Json` in `CatalogRepositoryTest` lacks `coerceInputValues = true`,
  so it does not mirror production `AppModule.provideJson()`. Inject the same
  instance, or a shared factory.
- No ViewModel tests at all. `BrowseViewModel`'s split debounce and
  `PlayerViewModel`'s queue and advance logic are pure enough to test with
  `runTest` and fake repositories. This is where Turbine would earn its place.
- No migration test infrastructure (`MigrationTestHelper`), and #6 and #7
  will need the first migration.

---

## Ideas

- **Split the databases.** A cache `catalog.db` (rebuildable, can be
  destructively migrated, excluded from backup) and a `user.db` (playlists and
  saved searches, migrated carefully). This removes most of #12 and #13 and
  makes FTS schema changes cheap.
- **A periodic full sync**, for example weekly or when the cursor is older
  than N days, as a reconciliation safety net for deltas (#15, and any
  backend bug that misses a `removed` row).
- **`ExistingPeriodicWorkPolicy.UPDATE`** instead of `KEEP`
  (`sync/SyncScheduler.kt:34`), so a future change to the interval or
  constraints reaches existing installs. Consider capping retries with
  `runAttemptCount` for permanent 4xx errors such as a misconfigured base URL.
- **Type-safe Navigation** (`@Serializable` routes, Navigation 2.8+) instead
  of string templates and `-1L` sentinels in `ui/navigation/Destinations.kt`.
- **`distinctUntilChanged()`** on repository flows, so table invalidations
  that do not change results do not recompose.
- **`INSERT OR IGNORE`** in `PlaylistDao.addVideo` instead of a
  `countOf` + `insert` pair.
- **Thumbnail size.** Confirm the backend sends `mqdefault` (320×180) rather
  than `hqdefault` or `maxresdefault` URLs. Rows render at 148 dp wide, and
  Coil downsamples on decode, but not on download.
- **"Last synced" UI.** *(Done: Browse shows "Updated 3 hours ago" under
  the filters, or "Couldn't update" after a failure, and an automatic refresh
  that fails no longer raises a snackbar.)* `SyncPrefs.lastSyncedAt` is already stored. Showing it
  (for example "Updated 3 h ago" in the Browse empty or error state) would
  make a failed sync less mysterious than a transient snackbar, which
  currently appears on every offline launch.
- **Drag-to-reorder** as a complement to the up/down buttons for longer
  playlists. Keep the buttons for accessibility, as the code comment argues.
