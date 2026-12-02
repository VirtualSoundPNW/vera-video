package org.veraproject.veravideo.data.prefs

import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.longPreferencesKey
import androidx.datastore.preferences.core.stringPreferencesKey
import kotlinx.coroutines.flow.first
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

    internal companion object {
        val KEY_CURSOR = stringPreferencesKey("catalog_cursor")
        val KEY_ETAG = stringPreferencesKey("catalog_etag")
        val KEY_LAST_SYNCED_AT = longPreferencesKey("catalog_last_synced_at")
        val KEY_LAST_FULL_SYNC_AT = longPreferencesKey("catalog_last_full_sync_at")
    }
}
