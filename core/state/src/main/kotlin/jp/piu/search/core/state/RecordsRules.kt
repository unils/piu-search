// SPDX-License-Identifier: Apache-2.0

package jp.piu.search.core.state

import jp.piu.search.core.search.AppId
import jp.piu.search.core.search.LaunchHistory
import jp.piu.search.core.search.LearnedPair
import jp.piu.search.core.search.LearnedRecord
import jp.piu.search.core.search.LearningDecision

/** 記録の読み込みの状態。失敗を空の記録に置き換えない（空のスナップショットから保存すると、保存済みの記録を上書きするため）。 */
internal sealed interface RecordsLoad {
    /** 読み込み中。変更のリクエストは読み込みを待つ（待つのは呼ぶ側）。 */
    data object Loading : RecordsLoad

    /**
     * 読み込みに失敗した。次のリクエストとフォアグラウンドへの復帰で読み直す。
     *
     * @property cause 理由
     */
    data class Failed(
        val cause: String,
    ) : RecordsLoad

    /**
     * 読めた。
     *
     * @property records スナップショット
     */
    data class Ready(
        val records: UserRecords,
    ) : RecordsLoad
}

/**
 * リクエストを処理するその場で、アクターが OS に問い合わせたプロファイルの存在。アクターは 1 本のキューの中で順に問い合わせて渡す。
 * 削除したプロファイルの番号は覚えない。リクエストのたびの問い合わせで今ない番号への書き込みを拒み、問い合わせに失敗した回の書き込みは受ける
 * （その番号の記録は、次に存在を確かめた回の整理で消える）。
 */
public sealed interface ProfileCheck {
    /**
     * 有効な一覧で確かめた。一覧の検証（自分の番号を含む・番号の取れない項目がない）は問い合わせる側が済ませる。
     *
     * @param serials 存在するプロファイルのシリアル番号。自分の番号を含む。コピーして持つ
     */
    public class Existing(
        serials: Collection<Long>,
    ) : ProfileCheck {
        /** 存在するプロファイルのシリアル番号。 */
        public val serials: Set<Long> = serials.toSet()

        override fun equals(other: Any?): Boolean = other is Existing && other.serials == serials

        override fun hashCode(): Int = serials.hashCode()

        override fun toString(): String = "Existing($serials)"
    }

    /** 確かめられなかった。整理の対象を変えず、どの番号への書き込みも受ける。 */
    public data object Unknown : ProfileCheck
}

// [serial] への書き込みを受けるか。拒むのは、今ないと確かめた番号だけ
private fun ProfileCheck.accepts(serial: Long): Boolean = this !is ProfileCheck.Existing || serial in serials

/**
 * 自動学習の通知 1 つ（「「おかね」で PayPay を出すようにしました［取り消す］」）。
 *
 * @property id 通知の識別子。取り消すときに照合し、同じ内容の別の保存で作った通知と取り違えない
 * @property pair 自動学習で記録した組
 * @property label 選んだ時点で固定したアプリの表示名
 * @property selection 同じセッションの選択。取り消しても選択の分は残す
 * @property at 記録した時刻
 */
public data class RescueNotice(
    val id: Long,
    val pair: LearnedPair,
    val label: String,
    val selection: LearnedPair?,
    val at: Long,
)

/**
 * 取り消し用の変更前データ 1 つ。
 *
 * @property notice 通知
 * @property before 自動学習を記録する前の記録。なければ null
 */
public data class UndoMaterial(
    val notice: RescueNotice,
    val before: LearnedRecord?,
)

/**
 * 記録側の状態の全体（不変）。通知と取り消し用の変更前データはメモリだけに持つ。
 *
 * DB の差分の基準にする保存済みスナップショット（[saved]）と、画面に出すスナップショット（[records]）を分ける。消えたプロファイルの記録は、
 * 整理（DB から消す書き込み）が終わるまで保存済みスナップショットに残るが、画面には出さない（削除は整理を待たずに画面に効かせる）。
 *
 * @property load 読み込みの状態と保存済みスナップショット
 * @property pendingPrune 記録から消すべきで、まだ消せていない番号（終わっていない整理）
 * @property notices まだ表示し終えていない通知
 * @property undo 通知の識別子 → まだ有効な取り消し用の変更前データ
 * @property nextNoticeId 次の通知の識別子
 * @property storedSerials DB の表に行のあるプロファイルの番号（表から直に数えた値）。スナップショットに見えない行（長すぎる語の学習など）の番号も含み、
 *   整理の対象を決めるのに使う
 */
@ConsistentCopyVisibility
public data class RecordsState internal constructor(
    internal val load: RecordsLoad = RecordsLoad.Loading,
    val pendingPrune: Set<Long> = emptySet(),
    val notices: List<RescueNotice> = emptyList(),
    internal val undo: Map<Long, UndoMaterial> = emptyMap(),
    internal val nextNoticeId: Long = 1,
    internal val storedSerials: Set<Long> = emptySet(),
) {
    // DB の差分の基準。消えたプロファイルの記録も、整理が終わるまで含む
    internal val saved: UserRecords? get() = (load as? RecordsLoad.Ready)?.records

    /** 画面に出すスナップショット。整理を待つプロファイルの記録を除く。読めていなければ null。 */
    public val records: UserRecords?
        get() = saved?.let { if (it.serials.none { s -> s in pendingPrune }) it else it.without(pendingPrune) }

    /** 読み込みに失敗した理由。失敗していなければ null。 */
    public val loadFailure: String? get() = (load as? RecordsLoad.Failed)?.cause

    /** 通知 [id] の取り消しがまだ有効か。 */
    public fun canUndo(id: Long): Boolean = id in undo

    /** 定数。 */
    public companion object {
        /** 読み込み前の状態。 */
        public val INITIAL: RecordsState = RecordsState()
    }
}

/** 記録の変更リクエスト。 */
public sealed interface RecordsRequest {
    /**
     * アプリを開いた: 学習の判定と起動の記録を 1 つのリクエストにする（片方だけが保存されることをなくすため）。
     *
     * @property decision 学習の判定
     * @property launched 起動の記録に数えるアプリ。数えないなら null
     * @property at 時刻
     * @property labels 自動学習の組 → 選んだ時点で固定した表示名。ない組はパッケージ名を出す
     */
    public data class Open(
        val decision: LearningDecision,
        val launched: AppId?,
        val at: Long,
        val labels: Map<LearnedPair, String> = emptyMap(),
    ) : RecordsRequest

    /**
     * 検索語ごとの非表示設定（「この検索語では表示しない」）を設定する。
     *
     * @property pair 組
     * @property at 時刻
     */
    public data class Suppress(
        val pair: LearnedPair,
        val at: Long,
    ) : RecordsRequest

    /**
     * 自動学習を取り消す。
     *
     * @property noticeId 通知の識別子
     */
    public data class Undo(
        val noticeId: Long,
    ) : RecordsRequest

    /**
     * 組 1 つの学習を消す。
     *
     * @property pair 組
     */
    public data class Remove(
        val pair: LearnedPair,
    ) : RecordsRequest

    /**
     * 学習の全消去。学習テーブルの全行を消し、起動の記録は残す（学習データの一覧画面の操作）。
     * 起動の記録の全消去（[ClearLaunches]）とリクエストを分ける。引数の既定値で両方を消す形だと、移植のときに起動の記録まで消しやすいため。
     */
    public data object ClearLearned : RecordsRequest

    /** 起動の記録の全消去。起動の記録の表の全行を消し、学習は残す（設定の画面の操作）。 */
    public data object ClearLaunches : RecordsRequest

    /**
     * 書き出した学習を読み込んで合わせる。ファイルの読み取りと解析は呼ぶ側が先に済ませる（キューを長く止めないため）。
     *
     * @property records 解析した記録
     * @property at 時刻
     */
    public data class Import(
        val records: List<LearnedRecord>,
        val at: Long,
    ) : RecordsRequest

    /**
     * 最後に使ってから期限を過ぎた学習データを自動削除する。
     *
     * @property now 時刻
     */
    public data class Forget(
        val now: Long,
    ) : RecordsRequest
}

/** リクエストの結果。 */
public sealed interface RecordsResult {
    /**
     * 成功した（書くものがなく、何も書かなかった場合を含む）。
     *
     * @property notices 新しく作った自動学習の通知
     * @property skipped 読み込みで、消えたプロファイルのために受けなかった記録の数
     */
    public data class Success(
        val notices: List<RescueNotice> = emptyList(),
        val skipped: Int = 0,
    ) : RecordsResult

    /**
     * 失敗した。スナップショットは変わらない。
     *
     * @property reason 理由
     */
    public data class Failure(
        val reason: RecordsFailure,
    ) : RecordsResult
}

/** リクエストの失敗の理由。 */
public enum class RecordsFailure {
    /** 記録を読めていない。計算も書き込みもしていない。 */
    NOT_LOADED,

    /** DB に書けなかった。 */
    WRITE_FAILED,
}

/**
 * リクエスト 1 つで計算した変更。[write] を 1 つのトランザクションで書けたときだけ [next] を当て、書けなければ [base] に戻す（[RecordsRules.commit]）。
 *
 * @property next 書けたときの次の状態
 * @property write 書く中身。書くものがなければ null で、[next] をそのまま当てる
 * @property result 書けたときの結果。読めていないときは失敗で、[next] は [base]
 * @property base リクエストの前の状態に、その場のプロファイルの確認だけを当てたもの。書けなくても確認した削除を忘れないため、こちらに戻す
 */
public data class RecordsChange(
    val next: RecordsState,
    val write: RecordsWrite?,
    val result: RecordsResult,
    val base: RecordsState,
)

/**
 * 記録の規則。学習の積み方は `LearnedMemory` の純粋な操作に任せ、ここでは読み込みの状態・プロファイル・取り消し用の変更前データと、
 * DB に書く中身を決める。どの関数も状態を変えず、新しい状態を返す。
 *
 * アクターは 1 つずつ、OS にプロファイルを問い合わせ、[change] で計算し、[RecordsChange.write] を DB に書き、[commit] で当てる。
 * 書けなければ記録を変えない。画面に出した記録が保存されていない状態を作らないため。
 */
public object RecordsRules {
    /**
     * 読み込みが成功した。その場の確認 [check] を当て、消えたプロファイルの記録を整理の対象にする。
     *
     * @param storedSerials 同じ読み込みのトランザクションで、両方の表から直に数えた行のある番号。スナップショットに見えない行の番号も整理するため、
     *   スナップショットの番号と別に必ず渡す（スナップショットの番号で代えると、長すぎる語の学習の行だけを持つ番号を見落とす）
     * @param check 読み込みの時点で問い合わせたプロファイルの存在
     */
    public fun loaded(
        state: RecordsState,
        records: UserRecords,
        storedSerials: Set<Long>,
        check: ProfileCheck,
    ): RecordsState = checked(state.copy(load = RecordsLoad.Ready(records), storedSerials = storedSerials.toSet()), check)

    /** 読み込みが失敗した。前に読めたスナップショットがあっても、ここでは失敗として持つ（保存先の内容と合っているか分からないため）。 */
    public fun loadFailed(
        state: RecordsState,
        cause: String,
    ): RecordsState = state.copy(load = RecordsLoad.Failed(cause))

    /**
     * リクエストのほか（フォアグラウンドへの復帰・プロファイル変更の通知）で、その場で問い合わせた存在 [check] を当てる。
     * 有効な一覧なら、記録と表の行にあって今ない番号を整理の対象にし、今ない番号の取り消し用の変更前データと通知を無効にする
     * （削除より前に作った取り消しで、消えたプロファイルの記録を書き戻さないため）。確かめられなければ何も変えない。
     */
    public fun checked(
        state: RecordsState,
        check: ProfileCheck,
    ): RecordsState {
        if (check !is ProfileCheck.Existing) return state
        val gone = (state.saved?.serials.orEmpty() + state.storedSerials).filterTo(HashSet()) { !check.accepts(it) }
        val withPrune = if (gone.all { it in state.pendingPrune }) state else state.copy(pendingPrune = state.pendingPrune + gone)
        return withPrune.invalidate {
            !check.accepts(it.pair.app.profileSerial) ||
                it.selection
                    ?.app
                    ?.profileSerial
                    ?.let(check::accepts) == false
        }
    }

    /**
     * 終わっていない整理の変更。読めていて、整理の対象があるときだけ返す。
     * アクターはリクエストのたびとフォアグラウンドへの復帰のたびに試す。プロファイル変更の通知だけに頼ると、再試行の機会がないため。
     */
    public fun pruneChange(state: RecordsState): RecordsChange? {
        val records = state.saved ?: return null
        val targets = state.pendingPrune
        if (targets.isEmpty()) return null
        val next =
            state.copy(
                load = RecordsLoad.Ready(records.without(targets)),
                pendingPrune = emptySet(),
                storedSerials = state.storedSerials - targets,
            )
        return RecordsChange(next, RecordsWrite(deleteSerials = targets), RecordsResult.Success(), state)
    }

    /**
     * リクエスト [request] の変更を計算する。先にその場の確認 [check] を当て、今ないと確かめた番号への書き込みを拒む。
     * 読めていなければ、計算も書き込みもせずに [RecordsFailure.NOT_LOADED] の結果を返す（確認は当てる）。
     *
     * @param check リクエストを処理するその場で問い合わせたプロファイルの存在
     */
    public fun change(
        state: RecordsState,
        request: RecordsRequest,
        check: ProfileCheck,
    ): RecordsChange {
        val base = checked(state, check)
        val records = base.saved ?: return RecordsChange(base, null, RecordsResult.Failure(RecordsFailure.NOT_LOADED), base)
        return compute(base, records, request, check)
    }

    /** [change] を当てた次の状態。書くものがあって [written] が偽（書けなかった）なら、確認だけを当てた状態に戻す。 */
    public fun commit(
        change: RecordsChange,
        written: Boolean,
    ): RecordsState = if (written || change.write == null) change.next else change.base

    /** [change] を当てたときにリクエスト元へ返す結果。 */
    public fun resultOf(
        change: RecordsChange,
        written: Boolean,
    ): RecordsResult = if (change.write != null && !written) RecordsResult.Failure(RecordsFailure.WRITE_FAILED) else change.result

    /** 通知 [id] を表示し終えた。取り消し用の変更前データは保つ（取り消しの保存は別の操作のため）。 */
    public fun consumeNotice(
        state: RecordsState,
        id: Long,
    ): RecordsState = state.copy(notices = state.notices.filterNot { it.id == id })

    private fun compute(
        state: RecordsState,
        records: UserRecords,
        request: RecordsRequest,
        check: ProfileCheck,
    ): RecordsChange =
        when (request) {
            is RecordsRequest.Open -> {
                open(state, records, request, check)
            }

            is RecordsRequest.Suppress -> {
                val learned =
                    if (check.accepts(
                            request.pair.app.profileSerial,
                        )
                    ) {
                        records.learned.suppressed(request.pair, request.at)
                    } else {
                        records.learned
                    }
                saved(state, records, UserRecords(learned, records.launches))
            }

            is RecordsRequest.Undo -> {
                undo(state, records, request.noticeId)
            }

            is RecordsRequest.Remove -> {
                saved(state, records, UserRecords(records.learned.removed(request.pair), records.launches))
            }

            RecordsRequest.ClearLearned -> {
                clear(state, records, learned = true)
            }

            RecordsRequest.ClearLaunches -> {
                clear(state, records, learned = false)
            }

            is RecordsRequest.Import -> {
                val accepted = request.records.filter { check.accepts(it.app.profileSerial) }
                saved(
                    state,
                    records,
                    UserRecords(records.learned.merged(accepted, request.at), records.launches),
                    skipped = request.records.size - accepted.size,
                )
            }

            is RecordsRequest.Forget -> {
                saved(state, records, UserRecords(records.learned.forgotten(request.now), records.launches))
            }
        }

    private fun open(
        state: RecordsState,
        records: UserRecords,
        request: RecordsRequest.Open,
        check: ProfileCheck,
    ): RecordsChange {
        val decision = request.decision
        // 今ないと確かめた番号への遅い記録は受けない
        val accepted =
            decision.copy(
                selection = decision.selection?.takeIf { check.accepts(it.app.profileSerial) },
                rescues = decision.rescues.filter { check.accepts(it.app.profileSerial) },
                used = decision.used?.takeIf { check.accepts(it.app.profileSerial) },
            )
        val launched = request.launched?.takeIf { check.accepts(it.profileSerial) }
        val next =
            UserRecords(
                records.learned.recorded(accepted, request.at),
                launched?.let { records.launches.recorded(it, request.at) } ?: records.launches,
            )
        var id = state.nextNoticeId
        // 通知は、最新の学習に当たった自動学習だけに作る。非表示設定の組・長すぎる語の自動学習は学習に当たらず、取り消すものがないため
        val made =
            accepted.rescues.filter { next.learned.records[it]?.let { r -> r.rescued && !r.suppressed } == true }.map {
                RescueNotice(id++, it, request.labels[it] ?: it.app.packageName, accepted.selection, request.at)
            }
        // 回数が上限で値が変わらない組も、後の保存を古い取り消しで巻き戻さないよう無効にする
        val recorded = (accepted.rescues + listOfNotNull(accepted.selection, accepted.used)).toSet()
        val base = saved(state, records, next)
        val invalidated = base.next.invalidate { it.pair in recorded }
        val withNotices =
            invalidated.copy(
                notices = invalidated.notices + made,
                undo = invalidated.undo + made.associate { it.id to UndoMaterial(it, records.learned.records[it.pair]) },
                nextNoticeId = id,
            )
        return base.copy(next = withNotices, result = RecordsResult.Success(made))
    }

    // 通知の識別子で照合する。取り消し用の変更前データが無効なら、何も変えずに成功を返す（その間に同じ組を保存したので、戻すと新しい記録を失う）
    private fun undo(
        state: RecordsState,
        records: UserRecords,
        noticeId: Long,
    ): RecordsChange {
        val material = state.undo[noticeId] ?: return RecordsChange(state, null, RecordsResult.Success(), state)
        val notice = material.notice
        val learned = records.learned.rescueUndone(notice.pair, material.before, notice.selection, notice.at)
        val base = saved(state, records, UserRecords(learned, records.launches))
        return base.copy(next = base.next.invalidate { it.id == noticeId })
    }

    // learned なら学習の表を、そうでなければ起動の記録の表を消す
    private fun clear(
        state: RecordsState,
        records: UserRecords,
        learned: Boolean,
    ): RecordsChange {
        val next =
            if (learned) {
                UserRecords(
                    records.learned.cleared(),
                    records.launches,
                )
            } else {
                UserRecords(records.learned, LaunchHistory.EMPTY)
            }
        // 差分ではなく全行を消す。旧バージョンなどのスナップショットに見えない行も残さないため
        val write = RecordsWrite(clearLearned = learned, clearLaunches = !learned)
        // 片方の表だけを消すので、残る表の行の番号が分からない。表の番号を保つ（整理で余分に消しても害はない）
        val ready = state.copy(load = RecordsLoad.Ready(next))
        return RecordsChange(if (learned) ready.invalidate { true } else ready, write, RecordsResult.Success(), state)
    }

    // 差分を書く変更。書くものがなければ書き込みをせず、同じ状態を返す。値が変わった組の取り消し用の変更前データを無効にする
    private fun saved(
        state: RecordsState,
        old: UserRecords,
        next: UserRecords,
        skipped: Int = 0,
    ): RecordsChange {
        val write = RecordsWrite.diff(old, next)
        if (write.isEmpty) return RecordsChange(state, null, RecordsResult.Success(skipped = skipped), state)
        // 書いた番号は表に行がある。読み込みに失敗してスナップショットがない間の確認でも、消えたプロファイルの行を見落とさないため
        val changed =
            state
                .copy(load = RecordsLoad.Ready(next), storedSerials = state.storedSerials + next.serials)
                .invalidate { old.learned.records[it.pair] != next.learned.records[it.pair] }
        return RecordsChange(changed, write, RecordsResult.Success(skipped = skipped), state)
    }

    private fun RecordsState.invalidate(affected: (RescueNotice) -> Boolean): RecordsState {
        val removed = undo.values.filter { affected(it.notice) }.mapTo(HashSet()) { it.notice.id }
        if (removed.isEmpty()) return this
        return copy(notices = notices.filterNot { it.id in removed }, undo = undo - removed)
    }
}
