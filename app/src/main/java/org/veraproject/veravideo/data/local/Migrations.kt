package org.veraproject.veravideo.data.local

import androidx.room.migration.Migration
import androidx.sqlite.db.SupportSQLiteDatabase

/**
 * Schema migrations. Never replace these with a destructive fallback: the
 * database holds the user's playlists and saved searches, not only the cache.
 */
object Migrations {

    /**
     * v1 → v2: rebuilds `videos_fts` with the unicode61 tokenizer (accent- and
     * case-insensitive across Unicode) and without the `videoId` column (ids
     * are random text that short queries matched by accident).
     *
     * The FTS table is external-content, so dropping it loses no data; the
     * 'rebuild' command repopulates the index from `videos`. The SQL matches
     * schemas/…/2.json exactly, which Room validates on open.
     */
    val MIGRATION_1_2 = object : Migration(1, 2) {
        override fun migrate(db: SupportSQLiteDatabase) {
            FTS_TRIGGERS.forEach { db.execSQL("DROP TRIGGER IF EXISTS $it") }
            db.execSQL("DROP TABLE IF EXISTS `videos_fts`")

            db.execSQL(
                "CREATE VIRTUAL TABLE IF NOT EXISTS `videos_fts` USING FTS4(`title` TEXT NOT NULL, " +
                    "`description` TEXT NOT NULL, `channelTitle` TEXT NOT NULL, `tags` TEXT NOT NULL, " +
                    "tokenize=unicode61, content=`videos`)",
            )
            db.execSQL(
                "CREATE TRIGGER IF NOT EXISTS room_fts_content_sync_videos_fts_BEFORE_UPDATE BEFORE UPDATE ON " +
                    "`videos` BEGIN DELETE FROM `videos_fts` WHERE `docid`=OLD.`rowid`; END",
            )
            db.execSQL(
                "CREATE TRIGGER IF NOT EXISTS room_fts_content_sync_videos_fts_BEFORE_DELETE BEFORE DELETE ON " +
                    "`videos` BEGIN DELETE FROM `videos_fts` WHERE `docid`=OLD.`rowid`; END",
            )
            db.execSQL(
                "CREATE TRIGGER IF NOT EXISTS room_fts_content_sync_videos_fts_AFTER_UPDATE AFTER UPDATE ON " +
                    "`videos` BEGIN INSERT INTO `videos_fts`(`docid`, `title`, `description`, `channelTitle`, " +
                    "`tags`) VALUES (NEW.`rowid`, NEW.`title`, NEW.`description`, NEW.`channelTitle`, " +
                    "NEW.`tags`); END",
            )
            db.execSQL(
                "CREATE TRIGGER IF NOT EXISTS room_fts_content_sync_videos_fts_AFTER_INSERT AFTER INSERT ON " +
                    "`videos` BEGIN INSERT INTO `videos_fts`(`docid`, `title`, `description`, `channelTitle`, " +
                    "`tags`) VALUES (NEW.`rowid`, NEW.`title`, NEW.`description`, NEW.`channelTitle`, " +
                    "NEW.`tags`); END",
            )
            db.execSQL("INSERT INTO `videos_fts`(`videos_fts`) VALUES('rebuild')")
        }
    }

    val ALL = arrayOf(MIGRATION_1_2)

    private val FTS_TRIGGERS = listOf(
        "room_fts_content_sync_videos_fts_BEFORE_UPDATE",
        "room_fts_content_sync_videos_fts_BEFORE_DELETE",
        "room_fts_content_sync_videos_fts_AFTER_UPDATE",
        "room_fts_content_sync_videos_fts_AFTER_INSERT",
    )
}
