package org.veraproject.veravideo.data.prefs

import androidx.datastore.core.DataStore
import androidx.datastore.core.handlers.ReplaceFileCorruptionHandler
import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.emptyPreferences
import androidx.datastore.preferences.core.longPreferencesKey
import androidx.datastore.preferences.core.stringPreferencesKey
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import java.io.File
import java.io.IOException
import java.time.Instant
import javax.inject.Inject
import javax.inject.Singleton

/** A consistent read of the sync bookkeeping, taken once per sync. */
data class SyncState(
    val cursor: String?,
    val etag: String?,
    val lastSyncedAt: Instant?,
    val lastFullSyncAt: Instant?,
)

/**
 * Small bits of sync bookkeeping. DataStore rather than Room: these are
 * single-value settings, not queryable records.
 *
 * Not backed up (see data_extraction_rules.xml): a restored install must start
 * with a full sync, because the cursor only means something next to the exact
 * catalog it was recorded with.
 */
@Singleton
class SyncPrefs @Inject constructor(
    private val dataStore: DataStore<Preferences>,
) {
    /**
     * When the catalog was last confirmed current (a 304 counts), for showing
     * the user how fresh it is. Null before the first successful sync.
     *
     * A file that cannot be read for a transient reason reads as "never
     * synced" rather than crashing the screen that shows it. A corrupt one is
     * replaced on first access; see [createDataStore].
     */
    val lastSyncedAt: Flow<Instant?> = dataStore.data
        .catch { e -> if (e is IOException) emit(emptyPreferences()) else throw e }
        .map { prefs -> prefs[KEY_LAST_SYNCED_AT]?.let(Instant::ofEpochMilli) }
        .distinctUntilChanged()

    suspend fun current(): SyncState = dataStore.data.first().let { prefs ->
        SyncState(
            cursor = prefs[KEY_CURSOR],
            etag = prefs[KEY_ETAG],
            lastSyncedAt = prefs[KEY_LAST_SYNCED_AT]?.let(Instant::ofEpochMilli),
            lastFullSyncAt = prefs[KEY_LAST_FULL_SYNC_AT]?.let(Instant::ofEpochMilli),
        )
    }

    /**
     * @param cursor backend cursor (`updatedAt` of the newest row we hold).
     *   Null means "no change": the stored one is kept rather than reset,
     *   which would force a full re-download next time.
     * @param etag sent as If-None-Match next time; null clears it.
     * @param full whether this sync applied a full catalog.
     */
    suspend fun recordSync(cursor: String?, etag: String?, at: Instant, full: Boolean) {
        dataStore.edit { prefs ->
            cursor?.let { prefs[KEY_CURSOR] = it }
            if (etag != null) prefs[KEY_ETAG] = etag else prefs.remove(KEY_ETAG)
            prefs[KEY_LAST_SYNCED_AT] = at.toEpochMilli()
            if (full) prefs[KEY_LAST_FULL_SYNC_AT] = at.toEpochMilli()
        }
    }

    /** Forces the next sync to fetch everything. Used when the local cache is cleared. */
    suspend fun reset() {
        dataStore.edit { prefs ->
            prefs.remove(KEY_CURSOR)
            prefs.remove(KEY_ETAG)
            prefs.remove(KEY_LAST_FULL_SYNC_AT)
        }
    }

    companion object {
        /**
         * The DataStore behind [SyncPrefs]. A corrupt file is replaced with
         * empty preferences: without a handler, every read and every edit
         * throws, so every sync fails and nothing ever rewrites the file.
         * Empty bookkeeping only means the next sync fetches the full
         * catalog, which is always safe.
         */
        fun createDataStore(scope: CoroutineScope, produceFile: () -> File): DataStore<Preferences> =
            PreferenceDataStoreFactory.create(
                corruptionHandler = ReplaceFileCorruptionHandler { emptyPreferences() },
                scope = scope,
                produceFile = produceFile,
            )

        internal val KEY_CURSOR = stringPreferencesKey("catalog_cursor")
        internal val KEY_ETAG = stringPreferencesKey("catalog_etag")
        internal val KEY_LAST_SYNCED_AT = longPreferencesKey("catalog_last_synced_at")
        internal val KEY_LAST_FULL_SYNC_AT = longPreferencesKey("catalog_last_full_sync_at")
    }
}
