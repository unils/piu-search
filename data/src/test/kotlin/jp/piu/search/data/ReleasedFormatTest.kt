// SPDX-License-Identifier: Apache-2.0

package jp.piu.search.data

import android.content.Context
import androidx.room.Room
import androidx.room.RoomDatabase
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import jp.piu.search.data.index.IndexRoomDatabase
import jp.piu.search.data.records.RecordsRoomDatabase
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith

/**
 * リリースした DB の形式を固定する。
 *
 * 利用者の端末には、リリースしたバージョンの DB がそのまま残っている。バージョンを上げずにテーブル定義を変えると、Room は書き出したスキーマの JSON も
 * 書き直すので、JSON と比べる移行のテストは、定義と移行と JSON をそろって書き換えた変更を見つけられない（端末の DB は同じバージョンのまま形が合わず、開けなくなる）。
 * そこで、Room がテーブル定義から計算する識別値（identity hash。DB の `room_master_table` と JSON の両方に入る）を、ここに書き写して比べる。
 *
 * **リリースしたバージョンの行は変えない。** 落ちたら、定義を元に戻してからバージョンを上げ、新しいバージョンの行を足す。
 * リリース前のバージョンの行だけは、形が決まるまで書き直してよい。
 */
@RunWith(AndroidJUnit4::class)
class ReleasedFormatTest {
    private val context: Context = ApplicationProvider.getApplicationContext()

    @Test
    fun theRecordsDatabaseKeepsTheFormatOfItsVersion() {
        assertEquals(RECORDS.keys.max(), RecordsRoomDatabase.VERSION)
        assertEquals(RECORDS.getValue(RecordsRoomDatabase.VERSION), identityOfNew(RecordsRoomDatabase::class.java))
    }

    @Test
    fun theIndexDatabaseKeepsTheFormatOfItsVersion() {
        assertEquals(INDEX.keys.max(), IndexRoomDatabase.VERSION)
        assertEquals(INDEX.getValue(IndexRoomDatabase.VERSION), identityOfNew(IndexRoomDatabase::class.java))
    }

    // 移行のテストは JSON から古いバージョンの DB を作る。バージョンを上げる前のビルドで古い JSON が書き直されたまま残ると、
    // 端末にない形からの移行を試すことになる
    @Test
    fun theExportedSchemasKeepTheFormatOfTheirVersions() {
        val exported =
            RECORDS.mapValues { (version, _) ->
                identityOfExported(
                    if (version <=
                        LAST_COMBINED
                    ) {
                        COMBINED
                    } else {
                        RECORDS_FOLDER
                    },
                    version,
                )
            }
        assertEquals(RECORDS, exported)
        assertEquals(INDEX, INDEX.mapValues { (version, _) -> identityOfExported(INDEX_FOLDER, version) })
    }

    // 書き出した JSON ではなく、作った DB から読む。テストの assets の JSON は、定義を変えた最初のビルドでは古いままのことがある
    private fun <T : RoomDatabase> identityOfNew(type: Class<T>): String {
        val room = Room.inMemoryDatabaseBuilder(context, type).allowMainThreadQueries().build()
        try {
            return room.openHelper.writableDatabase.query("SELECT identity_hash FROM room_master_table").use {
                it.moveToFirst()
                it.getString(0)
            }
        } finally {
            room.close()
        }
    }

    private fun identityOfExported(
        folder: String,
        version: Int,
    ): String {
        val json =
            context.assets
                .open("$folder/$version.json")
                .bufferedReader()
                .use { it.readText() }
        return JSONObject(json).getJSONObject("database").getString("identityHash")
    }

    private companion object {
        /** `piu.db`。0.1.0・0.1.1 は 5、0.2.0 は 6、0.3.0 からは 7。 */
        val RECORDS =
            mapOf(
                1 to "8d91fb3286329cd6625fa90c2f020972",
                2 to "02f327002fae3da9e4bd82b38f1ed66b",
                3 to "d4c5ccea1d313c0d1b651242fb234b02",
                4 to "b5048218a43cad7b80aaf2666a7c3d1e",
                5 to "eb798186390e67aebd67c8b3165aa696",
                6 to "f47b82817b008a7b85a197f1fad4909e",
                7 to "8b82803786caef52d7bfae4390b5f845",
            )

        /** `index.db`。0.3.0 から。 */
        val INDEX = mapOf(1 to "d8440e3b1720fdbffc82e2f8204155e9")

        // バージョン 6 までは、索引と記録が 1 つの DB だった
        const val LAST_COMBINED = 6
        const val COMBINED = "jp.piu.search.data.db.PiuRoomDatabase"
        const val RECORDS_FOLDER = "jp.piu.search.data.records.RecordsRoomDatabase"
        const val INDEX_FOLDER = "jp.piu.search.data.index.IndexRoomDatabase"
    }
}
