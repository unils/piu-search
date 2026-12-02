// SPDX-License-Identifier: Apache-2.0

package jp.piu.search

import jp.piu.search.core.search.AppId
import jp.piu.search.core.search.SearchIndex
import jp.piu.search.core.state.IndexSnapshot
import jp.piu.search.core.state.RecordsRequest
import jp.piu.search.core.state.RecordsResult
import jp.piu.search.core.state.RecordsState
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.flow.StateFlow
import jp.piu.search.data.index.IndexStatus as IndexWriterStatus

/**
 * 画面が記録のアクター（`RecordsActor`）にリクエストすること。本物は [AppContainer] がアクターを包んで作り、テストでは偽物を渡す。
 * 画面はスナップショットを読むだけで、変更の計算はアクターが自分のスナップショットで行う（空のスナップショットから差分を作らないため）。
 */
interface RecordsPort {
    /** 記録のスナップショット。 */
    val state: StateFlow<RecordsState>

    /** 記録の DB が壊れていて、新しく始めたことを、まだ利用者に知らせていない。 */
    val rebuiltAfterCorruption: StateFlow<Boolean>

    /** [request] をリクエストする。受理したリクエストは、待つのをやめてもアクターが最後まで処理する。 */
    fun submit(request: RecordsRequest): Deferred<RecordsResult>

    /** [request] をリクエストし、結果を待つ。 */
    suspend fun request(request: RecordsRequest): RecordsResult = submit(request).await()

    /** 読めていなければ読み直し、終わっていない整理を試す（前面への復帰）。 */
    fun refresh(): Deferred<Unit>

    /** 通知 [id] を出し終えた。 */
    fun consumeNotice(id: Long)

    /** 作り直したことを知らせた。 */
    fun acknowledgeRebuilt()
}

/** 画面と更新後のジョブ（[IndexRebuildJob]）が索引のアクター（`IndexActor`）にリクエストすること。 */
interface IndexPort {
    /** 照合に使う索引（スナップショットから作ったもの）。スナップショットが変わるたびに、プロセス存続中の `CoroutineScope` 側で 1 回だけ作る。 */
    val searchIndex: StateFlow<SearchIndex>

    /** 索引のスナップショット（一覧の状態と取得・生成エラーを読むため）。 */
    val snapshot: StateFlow<IndexSnapshot>

    /** アクターの状態。 */
    val status: StateFlow<IndexWriterStatus>

    /** 検索画面が前面か。前面になれば同期し、バックグラウンドでは Callback を溜めるだけにする。 */
    fun setForeground(visible: Boolean)

    /** 同期をリクエストする。返す [Deferred] は、このリクエストを含む同期のスナップショットを公開し、保存を試した後に終わる。画面は待たない。 */
    fun requestSync(): Deferred<Unit>
}

/** OS へアプリの起動をリクエストする。本物は [AppLauncher]。 */
fun interface Launcher {
    /** [app] を開く準備。選んだ時点で呼ぶ。 */
    fun prepare(app: AppId): PreparedLaunch
}

/** 計測ログの記録（logcat のタグ `PiuTiming`）。定義は [LogTiming]。 */
interface SearchTiming {
    /** 今の時刻（起動からのミリ秒。眠っている間は進まない）。 */
    fun now(): Long

    /** 空でない索引を、検索の画面の状態に初めて当てた。 */
    fun searchReady()

    /** 検索語を打った（空でない検索語にした）。プロセスで最初の 1 回から [firstResultShown] までを測る。 */
    fun queryTyped()

    /** 打った検索語の結果（一致する行か「見つかりません」）を、検索の画面の状態に当てた。 */
    fun firstResultShown()

    /** [acceptedAt] に受け付けた起動を、OS にリクエストする直前。[recorded] は記録の保存を待ったか。 */
    fun launchRequested(
        acceptedAt: Long,
        recorded: Boolean,
    )
}
