// SPDX-License-Identifier: Apache-2.0

package jp.piu.search.data.records

import android.content.Context
import androidx.room.Room
import androidx.room.migration.Migration
import androidx.room.testing.MigrationTestHelper
import androidx.sqlite.db.SupportSQLiteDatabase
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import jp.piu.search.core.search.AppId
import jp.piu.search.core.search.LaunchRecord
import jp.piu.search.core.search.LearnedRecord
import jp.piu.search.core.text.NormalizedText
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File

// 0.2.0 以前の piu.db（バージョン 1〜6。書き出したスキーマで作る）を、記録 DB のバージョン 7 に移行する
@RunWith(AndroidJUnit4::class)
class RecordsMigrationTest {
    private val context: Context = ApplicationProvider.getApplicationContext()

    @get:Rule
    val old = legacyMigrationHelper()

    @get:Rule
    val records = MigrationTestHelper(InstrumentationRegistry.getInstrumentation(), RecordsRoomDatabase::class.java)

    @After
    fun delete() {
        context.deleteDatabase(FILE)
    }

    @Test
    fun version6IsMigratedTo7KeepingTheRecordsAndDroppingTheIndex() {
        old.createDatabase(FILE, 6).use(::insertVersion6Rows)
        // 移行後のテーブル構造が 7.json と同じで、索引テーブルが残っていないこと（validateDroppedTables）
        records.runMigrationsAndValidate(FILE, 7, true, Migration6To7).close()
        withRawDatabase(context, FILE) { db ->
            assertEquals(TOKEN, db.stringOf("SELECT token FROM installation WHERE id = 0"))
        }
        assertRecordsAreKept()
    }

    @Test
    fun aMigrationEndedHalfwayLeavesVersion6AndTheNextOpenFinishesIt() {
        old.createDatabase(FILE, 6).use(::insertVersion6Rows)
        // 本物の移行を最後の DDL（列の追加）まで適用した直後に終了する。Room は移行を 1 つのトランザクションで適用するので、すべて戻る
        val interrupted =
            object : Migration(6, 7) {
                override fun migrate(db: SupportSQLiteDatabase) {
                    Migration6To7.migrate(db)
                    throw Ended()
                }
            }
        val room =
            Room
                .databaseBuilder(context, RecordsRoomDatabase::class.java, FILE)
                .addMigrations(interrupted)
                .allowMainThreadQueries()
                .build()
        assertThrows(Ended::class.java) { room.recordsDao().learned() }
        room.close()
        withRawDatabase(context, FILE) { db ->
            assertEquals(6L, db.count("PRAGMA user_version"))
            assertEquals(1L, db.count("SELECT COUNT(*) FROM app"))
            assertEquals(1L, db.count("SELECT COUNT(*) FROM search_key"))
            assertEquals(1L, db.count("SELECT COUNT(*) FROM meta"))
            assertEquals(1L, db.count("SELECT COUNT(*) FROM material_issue"))
            assertEquals(2L, db.count("SELECT COUNT(*) FROM learned"))
            assertEquals(1L, db.count("SELECT COUNT(*) FROM launch_stat"))
        }
        // 次は本番と同じ開き方（バージョン 6 までの移行の後ろに 6 → 7）で開く
        assertRecordsAreKept()
        withRawDatabase(context, FILE) { db ->
            assertEquals(7L, db.count("PRAGMA user_version"))
            assertEquals(0L, db.count("SELECT COUNT(*) FROM sqlite_master WHERE name IN ('app', 'search_key', 'meta', 'material_issue')"))
        }
    }

    // 0.1.x の各バージョンの DB を、1 段階ずつ書き出したスキーマと比べながらバージョン 6 まで進め、バージョン 7 で開く
    @Test
    fun everyOlderVersionIsMigratedStepByStepAndKeepsTheRecordsOfItsTables() {
        for (start in 1..5) {
            old.createDatabase(FILE, start).use { db -> insertOlderRows(db, start) }
            for (target in start + 1..6) old.runMigrationsAndValidate(FILE, target, true, *LEGACY_MIGRATIONS).close()
            records.runMigrationsAndValidate(FILE, 7, true, Migration6To7).close()
            assertOlderRecordsAreOpened(start)
        }
    }

    // 本番の経路: 開始バージョンのまま、記録 DB の開き方（バージョン 1〜6 の移行の後ろに 6 → 7）で一度にバージョン 7 へ開く
    @Test
    fun everyOlderVersionIsOpenedAtOnceByTheProductPath() {
        for (start in 1..5) {
            old.createDatabase(FILE, start).use { db -> insertOlderRows(db, start) }
            assertOlderRecordsAreOpened(start)
        }
    }

    // インストール識別子のないバージョン（3 以前）は端末間移行と区別できないので、仕事用の記録を捨てて自分の記録だけを残す（0.2.0 の初回の更新と同じ）。
    // 識別子のあるバージョン（4・5）は、移行の後も同じ UUID の識別子が残り、識別子ファイルと一致するので仕事用の記録も残す
    private fun assertOlderRecordsAreOpened(start: Int) {
        markWith(TOKEN)
        val db = RecordsDatabase.open(context, FILE, allowMainThread = true, ownSerial = { ME })
        try {
            val stored = db.load().records
            val marked = start >= 4
            val learned =
                if (start < 3) {
                    emptySet()
                } else {
                    setOfNotNull(
                        LearnedRecord(NormalizedText("よみ"), MY_APP, 2, 3000, rescued = true, suppressed = false),
                        LearnedRecord(NormalizedText("かくす"), MY_APP, 1, 500, rescued = false, suppressed = true),
                        LearnedRecord(NormalizedText("よみ"), WORK_APP, 4, 4000, rescued = false, suppressed = false).takeIf { marked },
                    )
                }
            assertEquals(
                "バージョン $start の学習",
                learned,
                stored.learned.records.values
                    .toSet(),
            )
            val launches =
                if (start < 2) {
                    emptyMap()
                } else {
                    mapOf(MY_APP to LaunchRecord(3, 2000)) + if (marked) mapOf(WORK_APP to LaunchRecord(5, 2500)) else emptyMap()
                }
            assertEquals("バージョン $start の起動の記録", launches, stored.launches.records)
        } finally {
            db.close()
        }
        withRawDatabase(context, FILE) { raw ->
            assertEquals("バージョン $start", 7L, raw.count("PRAGMA user_version"))
            // バージョン 4・5 は移行の前の識別子がそのまま残る。3 以前は、整理の後に識別子ファイルの値が入る
            assertEquals("バージョン $start のインストール識別子", TOKEN, raw.stringOf("SELECT token FROM installation WHERE id = 0"))
        }
        context.deleteDatabase(FILE)
    }

    // 同じ端末の更新: 識別子ファイルは 0.2.0 が書いたもので、DB の識別子と一致する。仕事用の記録も残す
    private fun assertRecordsAreKept() {
        markWith(TOKEN)
        val db = RecordsDatabase.open(context, FILE, allowMainThread = true, ownSerial = { ME })
        try {
            val stored = db.load()
            assertEquals(
                setOf(record("よみ", MY_APP, count = 2, at = 3000), record("よみ", WORK_APP)),
                stored.records.learned.records.values
                    .toSet(),
            )
            assertEquals(mapOf(MY_APP to LaunchRecord(3, 2000)), stored.records.launches.records)
            assertEquals(setOf(ME, WORK), stored.storedSerials)
        } finally {
            db.close()
        }
        withRawDatabase(context, FILE) { assertEquals(1L, it.count("SELECT COUNT(*) FROM installation WHERE token = '$TOKEN'")) }
    }

    private fun markWith(token: String) {
        File(context.noBackupFilesDir, RecordsDatabase.MARKER_FILE).writeText(token)
    }

    private fun insertVersion6Rows(db: SupportSQLiteDatabase) {
        db.execSQL(
            "INSERT INTO app (id, package_name, activity_name, profile_serial, label, package_updated_at, apk_fingerprint) " +
                "VALUES (1, '${OWN_APP.packageName}', 'Main', $ME, '名前', 1000, 'fp')",
        )
        db.execSQL("INSERT INTO search_key VALUES (1, 0, 'なまえ', 'READING', 'STRICT', '')")
        db.execSQL("INSERT INTO meta (id, index_version, change_sequence, boot_count, locales) VALUES (0, 1, 1, 1, 'ja-JP')")
        db.execSQL(
            "INSERT INTO material_issue VALUES ($ME, '${OWN_APP.packageName}', 'LABEL', 'java.io.IOException', NULL, NULL, 1, 1, " +
                "'2026-11-15', '2026-11-15')",
        )
        db.execSQL("INSERT INTO installation VALUES (0, '$TOKEN')")
        db.execSQL("INSERT INTO launch_stat VALUES ('${OWN_APP.packageName}', 'Main', $ME, 3, 2000)")
        db.execSQL("INSERT INTO learned VALUES ('よみ', '${OWN_APP.packageName}', 'Main', $ME, 2, 3000, 0, 0)")
        db.execSQL("INSERT INTO learned VALUES ('よみ', '${WORK_APP.packageName}', 'Main', $WORK, 1, 1000, 0, 0)")
    }

    // バージョン [version] にあるテーブルにだけ行を入れる（launch_stat は 2、learned は 3、installation は 4 から）
    private fun insertOlderRows(
        db: SupportSQLiteDatabase,
        version: Int,
    ) {
        db.execSQL(
            "INSERT INTO app (id, package_name, activity_name, profile_serial, label, package_updated_at) " +
                "VALUES (1, '${OWN_APP.packageName}', 'Main', $ME, '名前', 1000)",
        )
        db.execSQL("INSERT INTO search_key VALUES (1, 0, 'なまえ', 'READING', 'STRICT', '')")
        db.execSQL("INSERT INTO meta (id, index_version, change_sequence, boot_count, locales) VALUES (0, 1, 1, 1, 'ja-JP')")
        if (version >= 2) {
            db.execSQL("INSERT INTO launch_stat VALUES ('${OWN_APP.packageName}', 'Main', $ME, 3, 2000)")
            db.execSQL("INSERT INTO launch_stat VALUES ('${WORK_APP.packageName}', 'Main', $WORK, 5, 2500)")
        }
        if (version >= 3) {
            db.execSQL("INSERT INTO learned VALUES ('よみ', '${OWN_APP.packageName}', 'Main', $ME, 2, 3000, 1, 0)")
            db.execSQL("INSERT INTO learned VALUES ('かくす', '${OWN_APP.packageName}', 'Main', $ME, 1, 500, 0, 1)")
            db.execSQL("INSERT INTO learned VALUES ('よみ', '${WORK_APP.packageName}', 'Main', $WORK, 4, 4000, 0, 0)")
        }
        if (version >= 4) db.execSQL("INSERT INTO installation VALUES (0, '$TOKEN')")
    }

    private fun android.database.sqlite.SQLiteDatabase.stringOf(sql: String): String? =
        rawQuery(sql, null).use { if (it.moveToFirst()) it.getString(0) else "（行がない）" }

    private class Ended : RuntimeException("移行の途中での終了")

    private companion object {
        const val FILE = "m802a-records-migration-test.db"

        // 主ユーザー以外に入れた場合の自分の番号。自分の番号の行を、0 の行と取り違えずに残すことも確かめる
        const val ME = 12L
        val MY_APP = AppId(OWN_APP.packageName, "Main", ME)
        const val TOKEN = "01234567-89ab-cdef-0123-456789abcdef"
    }
}
