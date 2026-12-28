package org.veraproject.veravideo.data.local

import android.content.Context
import android.database.sqlite.SQLiteDatabase
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.google.common.truth.Truth.assertThat
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.After
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.veraproject.veravideo.domain.SearchQuery
import org.veraproject.veravideo.testing.searchAll
import java.io.File

/**
 * Migrations run against a database built from the exported schema of the
 * old version, seeded with user data, and must leave that data intact and
 * pass Room's own schema validation on open.
 *
 * The old database is built straight from `schemas/…/N.json` rather than via
 * MigrationTestHelper, which looks for the schemas in instrumentation assets
 * that a Robolectric unit test does not have.
 */
@RunWith(RobolectricTestRunner::class)
class MigrationTest {

    private val context: Context = ApplicationProvider.getApplicationContext()

    @After
    fun tearDown() {
        context.deleteDatabase(DB_NAME)
    }

    @Test
    fun `1 to 2 keeps user data and rebuilds search with the new tokenizer`() = runTest {
        createDatabase(version = 1) { db ->
            db.execSQL(
                "INSERT INTO videos VALUES ('dQw4w9WgXcQ', 'Sigur Rós live', 'Recorded at the matinee', " +
                    "'UCvera', 'Vera', 1000, 200, NULL, 'post rock', 'active', 1000)",
            )
            db.execSQL("INSERT INTO playlists VALUES (1, 'Mine', 0, 0)")
            db.execSQL("INSERT INTO playlist_items VALUES (1, 'dQw4w9WgXcQ', 0)")
            db.execSQL(
                "INSERT INTO saved_searches VALUES (1, 'Rós', 'ros', NULL, NULL, NULL, NULL, NULL, 'NEWEST', 0)",
            )
        }

        val database = Room.databaseBuilder(context, VeraDatabase::class.java, DB_NAME)
            .addMigrations(*Migrations.ALL)
            .allowMainThreadQueries()
            .build()
        try {
            val videoDao = database.videoDao()
            suspend fun ids(text: String) = videoDao.searchAll(SearchQuery(text = text))

            // Existing rows were re-indexed, accent-insensitively, without the id.
            assertThat(ids("ros").map { it.videoId }).containsExactly("dQw4w9WgXcQ")
            assertThat(ids("matinee").map { it.videoId }).containsExactly("dQw4w9WgXcQ")
            assertThat(ids("post").map { it.videoId }).containsExactly("dQw4w9WgXcQ")
            assertThat(ids("dqw")).isEmpty()

            // The recreated triggers keep the index in step with new writes.
            videoDao.upsertAll(listOf(newVideo("new", "Chastity Belt")))
            assertThat(ids("chastity").map { it.videoId }).containsExactly("new")

            // User data survived.
            val playlist = database.playlistDao().observePlaylistVideos(1).first()
            assertThat(playlist.map { it.videoId }).containsExactly("dQw4w9WgXcQ")
            assertThat(database.savedSearchDao().getById(1)?.name).isEqualTo("Rós")
        } finally {
            database.close()
        }
    }

    /** Builds [DB_NAME] exactly as schema [version] describes, then lets [seed] add rows. */
    private fun createDatabase(version: Int, seed: (SQLiteDatabase) -> Unit) {
        val schema = Json.parseToJsonElement(File(SCHEMA_DIR, "$version.json").readText())
            .jsonObject.getValue("database").jsonObject

        val file = context.getDatabasePath(DB_NAME).apply { parentFile?.mkdirs() }
        SQLiteDatabase.openOrCreateDatabase(file, null).use { db ->
            schema.getValue("entities").jsonArray.map { it.jsonObject }.forEach { entity ->
                val table = entity.string("tableName")
                db.execSQL(entity.string("createSql").withTable(table))
                entity["indices"]?.jsonArray?.forEach { db.execSQL(it.jsonObject.string("createSql").withTable(table)) }
                entity["contentSyncTriggers"]?.jsonArray?.forEach { db.execSQL(it.jsonPrimitive.content) }
            }
            schema.getValue("setupQueries").jsonArray.forEach { db.execSQL(it.jsonPrimitive.content) }
            seed(db)
            db.version = version
        }
    }

    private fun JsonObject.string(key: String) = getValue(key).jsonPrimitive.content

    private fun String.withTable(table: String) = replace("\${TABLE_NAME}", table)

    private fun newVideo(id: String, title: String) = VideoEntity(
        videoId = id,
        title = title,
        description = "",
        channelId = "UCvera",
        channelTitle = "Vera",
        publishedAt = java.time.Instant.EPOCH,
        durationSeconds = 60,
        thumbnailUrl = null,
        tags = emptyList(),
        status = VideoStatus.ACTIVE,
        updatedAt = java.time.Instant.EPOCH,
    )

    private companion object {
        const val DB_NAME = "migration-test.db"

        /** Test JVMs run with the module directory as their working directory. */
        val SCHEMA_DIR = File("schemas/${VeraDatabase::class.java.name}")
    }
}
