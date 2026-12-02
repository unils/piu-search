// SPDX-License-Identifier: Apache-2.0

package jp.piu.search

import androidx.test.platform.app.InstrumentationRegistry
import jp.piu.search.core.search.AppId
import jp.piu.search.core.search.LaunchRecord
import jp.piu.search.core.search.LearnedPair
import jp.piu.search.core.search.LearnedRecord
import jp.piu.search.core.state.RecordsRequest
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout

/** インストルメンテーションテストから、アプリの記録のアクターを読み書きする。 */
class TestRecords {
    private val records =
        InstrumentationRegistry
            .getInstrumentation()
            .targetContext.appContainer.records

    /** それまでにリクエストした記録の変更が済むまで待つ（アクターはリクエストを順に処理するので、後ろにリクエストを足して待つ）。 */
    fun settle() {
        runBlocking { withTimeout(DeviceShell.TIMEOUT_MILLIS) { records.refresh().await() } }
    }

    /** 今の学習。 */
    fun learned(): Map<LearnedPair, LearnedRecord> {
        settle()
        return records.state.value.records
            ?.learned
            ?.records
            .orEmpty()
    }

    /** 今の起動の記録。 */
    fun launches(): Map<AppId, LaunchRecord> {
        settle()
        return records.state.value.records
            ?.launches
            ?.records
            .orEmpty()
    }

    /** 検索語 [query] の学習を消し、出しかけの自動学習（R2）の通知を消費する（前のテストや手で試した記録を残さない）。 */
    fun forget(query: String) {
        runBlocking {
            withTimeout(DeviceShell.TIMEOUT_MILLIS) {
                learned().keys.filter { it.query.value == query }.forEach { records.request(RecordsRequest.Remove(it)) }
            }
        }
        consumeNotices()
    }

    /** 学習 [pair] を消す。テストが書いた学習だけを後片付けするときに使う。 */
    suspend fun remove(pair: LearnedPair) {
        records.request(RecordsRequest.Remove(pair))
    }

    /** 出しかけの自動学習（R2）の通知を消費する。 */
    fun consumeNotices() {
        settle()
        records.state.value.notices
            .forEach { records.consumeNotice(it.id) }
        settle()
    }
}
