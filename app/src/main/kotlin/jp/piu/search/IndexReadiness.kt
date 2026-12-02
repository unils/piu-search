// SPDX-License-Identifier: Apache-2.0

package jp.piu.search

import jp.piu.search.core.state.IndexSnapshot
import jp.piu.search.data.index.IndexStatus as IndexWriterStatus

/**
 * 索引の準備ができていないときに、結果の代わりに出すもの。照合に使える索引がある（同期が終わって 0 件のときを含む）なら null。
 *
 * 判断の順:
 * 1. 照合に使う索引に 1 件でもアプリがある → 使える
 * 2. 保存した索引をまだ読み戻していない → 読み戻し中
 * 3. スナップショットにアプリがあるのに、照合に使う索引がまだない → 読み戻し中（スナップショットから照合の索引を作る間。
 *    同期全体が失敗していても、前の索引で検索できるので失敗にしない）
 * 4. 索引に関する通知がある → 作れなかった（同期全体か一覧の取得の失敗。失敗の文は通知が出す）
 * 5. このプロセスで同期が終わった → 使える（0 件。入っているアプリがすべて対象外のときなど。待ちのままにしない）
 * 6. どれでもない → 最初の作成中（保存した索引が空か読めず、同期の途中か始まる前）
 *
 * 0 件を件数だけで「準備中」とみなすと、0 件で成功したときに待ちの表示が消えないので、同期が終わったかで見分ける。
 *
 * @param status 索引のアクターの状態
 * @param snapshot 索引のスナップショット
 * @param hasApps 照合に使う索引（派生インデックスの元）に 1 件でもアプリがあるか
 * @param ownSerial このアプリが動くプロファイルのシリアル番号
 * @param workMode 設定の「仕事用プロファイルのアプリ」
 */
internal fun indexWaitOf(
    status: IndexWriterStatus,
    snapshot: IndexSnapshot,
    hasApps: Boolean,
    ownSerial: Long,
    workMode: WorkProfileMode,
): SearchContent? =
    when {
        hasApps -> null
        !status.loaded -> SearchContent.Waiting(WaitReason.LOADING_INDEX)
        snapshot.packages.values.any { it.observed.entries.isNotEmpty() } -> SearchContent.Waiting(WaitReason.LOADING_INDEX)
        IndexNotice.of(status, snapshot.listings, hasApps, ownSerial, workMode) != null -> SearchContent.IndexUnavailable
        status.lastSync != null -> null
        else -> SearchContent.Waiting(WaitReason.BUILDING_INDEX)
    }
