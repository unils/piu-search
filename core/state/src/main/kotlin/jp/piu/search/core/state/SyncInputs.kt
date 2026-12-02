// SPDX-License-Identifier: Apache-2.0

package jp.piu.search.core.state

import jp.piu.search.core.search.AppEntry
import jp.piu.search.core.search.AppId
import jp.piu.search.core.search.GenreId
import jp.piu.search.core.search.SearchKey

/**
 * プロファイル 1 つの一覧の観測情報。
 *
 * @property status 読み取りの状態
 * @property packages パッケージ名 → パッケージ観測情報。[ListingStatus.COMPLETE] のときだけ意味を持つ
 */
public data class ProfileListing(
    val status: ListingStatus,
    val packages: Map<String, PackageObservation> = emptyMap(),
)

/**
 * 同期 1 回の観測情報。一覧取得の時点に 1 回だけ取る。
 *
 * @property profiles プロファイルごとの一覧。観測に出ないプロファイルのプロファイル別パッケージは以前のスナップショットのまま保持する
 * @property removedProfiles 存在しないと確認できたプロファイル（有効な一覧で不在を確かめたものだけ）
 */
public data class DeviceObservation(
    val profiles: Map<Long, ProfileListing>,
    val removedProfiles: Set<Long> = emptySet(),
)

/**
 * パッケージ変更通知 1 件（`LauncherApps.Callback`）。
 *
 * @property seq 届いた順に増える番号
 * @property packageName パッケージ名
 * @property profileSerial 受信時点で分かったシリアル番号。分からなければ null で、同期のときに [userHandle] から解決する
 * @property userHandle 通知元のユーザーの識別子（`UserHandle` の番号）
 */
public data class Notice(
    val seq: Long,
    val packageName: String,
    val profileSerial: Long?,
    val userHandle: Int,
)

/** プロファイル別パッケージを作り直す（アプリ情報を取得し、検索キーを再生成する）きっかけ。 */
public enum class ReadReason {
    /** まだ試していない。 */
    MISSING,

    /** 直近の試行の [MaterialKey] が現在の変更検知キーと異なる。 */
    KEY_CHANGED,

    /** まだ適用していないパッケージ変更通知がある。 */
    NOTICE,

    /** 再試行フラグが立っている。 */
    RETRY,

    /** 取得・生成エラーを記録したバージョンが現在のこのアプリのバージョンと異なる。 */
    VERSION,

    /** 変更検知キーのないプロファイル別パッケージで、再起動回数が直近の試行時と異なる。 */
    BOOT,

    /**
     * 直近の試行の [DerivedKey] が現在の変更検知キーと異なり、取得・生成エラーが残っている。以前のアプリ情報から検索キーだけを再生成してもエラーは直らず、
     * 成功すればエラーを消してしまうため、アプリ情報の取得から作り直す。
     */
    DERIVED_CHANGED,
}

/**
 * プロファイル別パッケージ 1 つのアプリ情報取得リクエスト。結果との照合はプロファイル別パッケージで行う。
 *
 * @property key プロファイル別パッケージ
 * @property reasons きっかけ
 * @property auxiliary 追加のアプリ情報（別の言語の名前・署名証明書の DN）を取得するか。アーカイブ済みのプロファイル別パッケージは APK がないので取得対象外とし、空で正常扱いとする
 */
@ConsistentCopyVisibility
public data class MaterialJob internal constructor(
    val key: PackageKey,
    val reasons: Set<ReadReason>,
    val auxiliary: Boolean,
) {
    /**
     * きっかけが再試行だけか。このときだけ再試行フラグを消費する（再び一時的に失敗してもフラグを立て直さない）。
     * 変更検知キーの変化やパッケージ変更通知と重なった回は、その変化に対する 1 回目の試行なので、失敗すればフラグを立て直す。
     */
    public val retryOnly: Boolean get() = reasons == setOf(ReadReason.RETRY)
}

/**
 * ジャンルの問い合わせリクエスト。
 *
 * @property targets 問い合わせる起動用 Activity（一覧を読めたプロファイルのすべての起動用 Activity）
 */
@ConsistentCopyVisibility
public data class GenreRequest internal constructor(
    val targets: List<AppId>,
)

/**
 * プロファイル 1 つのアプリ情報取得リクエスト。読めた結果も読めなかった結果も、このリクエストを持って返す。結果との照合はプロファイルの番号とプロファイル別パッケージで行う。
 *
 * @property serial プロファイルのシリアル番号
 * @property jobs このプロファイルのプロファイル別パッケージごとのリクエスト
 */
@ConsistentCopyVisibility
public data class ProfileReadRequest internal constructor(
    val serial: Long,
    val jobs: List<MaterialJob>,
)

/**
 * 同期 1 回の計画（[IndexRules.plan] の出力）。以前のスナップショット・観測情報・環境を中に束ね、[IndexRules.prepare] に渡し直す引数をなくす
 * （別の回のものを組み合わせても気づけないため）。
 *
 * @property reads 作り直すプロファイル別パッケージ → アプリ情報取得リクエスト
 * @property profileReads プロファイル → アプリ情報取得リクエスト。結果はこのリクエストごとに 1 つ返す（[ProfileReads]）
 * @property keys アプリ情報は取得せず検索キーだけを再生成するプロファイル別パッケージ（エラーがなく、[DerivedKey] だけが異なる）
 * @property removals 削除候補のプロファイル別パッケージ。適用対象のプロファイルの分だけを [IndexRules.apply] が削除する
 * @property genres ジャンルの問い合わせリクエスト
 * @property noticeTargets パッケージ変更通知の番号 → 解決したプロファイル別パッケージ。解決できなければ null で、通知は残る
 */
public class SyncPlan internal constructor(
    public val reads: Map<PackageKey, MaterialJob>,
    public val profileReads: Map<Long, ProfileReadRequest>,
    public val keys: Set<PackageKey>,
    public val removals: Set<PackageKey>,
    public val genres: GenreRequest,
    public val noticeTargets: Map<Long, PackageKey?>,
    internal val previous: IndexSnapshot,
    internal val observation: DeviceObservation,
    internal val env: Environment,
) {
    /**
     * アプリ情報を取得するか検索キーを生成するプロファイル別パッケージがあるか。偽でも、削除・ジャンル・パッケージ変更通知の消費があるので [IndexRules.apply] は要る。
     * スナップショットを保存するかは、最後に保存できたスナップショットと次のスナップショットを比べて決める（この値では決めない）。
     */
    public val hasBuildWork: Boolean get() = reads.isNotEmpty() || keys.isNotEmpty()

    override fun toString(): String = "SyncPlan(reads=${reads.values}, keys=$keys, removals=$removals, noticeTargets=$noticeTargets)"
}

/**
 * 変更検知キーの観測（アプリ情報を取得する前か後）。
 *
 * @property apkKey [PackageObservation.apkKey]
 * @property updatedAt [PackageObservation.updatedAt]
 */
public data class KeyObservation(
    val apkKey: String?,
    val updatedAt: Long?,
)

/**
 * プロファイル別パッケージ 1 つのアプリ情報取得結果。成功（該当データなし・取得対象外の空を含む）と実際の失敗に分け、部分的な結果は持たない（プロファイル別パッケージ単位で全工程成功時のみ更新するため）。
 * ないことが決まっているもの（その言語の名前のリソースがない・名前がリソースでない・署名がない・アーカイブ済み）は、エラーにせず空の値で成功にする。
 *
 * 成功でも失敗でも、取得できた読み取り前後の変更検知キーを持つ。[IndexRules] は先に前後の変更検知キーの変化（[Failure.CHANGED_DURING_READ]）を判定し、
 * その後で完全なアプリ情報か失敗かを決める。読み取り中に APK が差し替わったなら、処理工程の失敗より差し替わったことを先に扱い、再試行するため。
 */
public sealed interface MaterialRead {
    /** 読み取り前の変更検知キー。取得できなかった成分は null。 */
    public val before: KeyObservation

    /** 読み取り後の変更検知キー。取得できなかった成分は null。 */
    public val after: KeyObservation

    /**
     * すべての処理工程を読めた。
     *
     * @property labels 起動用 Activity ごとの表示名。一覧のすべての起動用 Activity の分が必要（取得できなかったなら [Failed] にする）
     * @property before 読み取り前の変更検知キー
     * @property after 読み取り後の変更検知キー
     * @property localized 起動用 Activity ごとの別の言語の名前。追加のアプリ情報をリクエストされなかった（アーカイブ済み）なら空
     * @property signerDns 署名証明書の DN。追加のアプリ情報をリクエストされなかったなら空
     */
    public data class Read(
        val labels: Map<String, String>,
        override val before: KeyObservation,
        override val after: KeyObservation,
        val localized: Map<String, List<String>> = emptyMap(),
        val signerDns: List<String> = emptyList(),
    ) : MaterialRead

    /**
     * 実際の失敗があった（一時的な失敗・不具合の疑い・同一条件で再現する失敗）。プロファイル別パッケージは以前の状態を丸ごと保持する。
     *
     * @property stage 失敗した処理工程（[Stage.KEYS] 以外）
     * @property failure 失敗
     * @property before 読み取り前の変更検知キー
     * @property after 読み取り後の変更検知キー（失敗の後に取得する）
     * @property labels 失敗の前に取得できた表示名。現在の有効データのない起動用 Activity のフォールバック用の表示名にだけ使う
     */
    public data class Failed(
        val stage: Stage,
        val failure: Failure,
        override val before: KeyObservation,
        override val after: KeyObservation,
        val labels: Map<String, String> = emptyMap(),
    ) : MaterialRead
}

/**
 * プロファイル 1 つのアプリ情報取得結果。
 *
 * @property request 応答対象のリクエスト
 * @property status 読み終えた後に確認したプロファイルの状態。[ListingStatus.COMPLETE] でなければ結果を使わない
 *   （一時停止を該当データなし（正常）にしないため）。一時停止などの読めない状態と、問い合わせの失敗を分ける
 * @property packages リクエスト → 結果。[ListingStatus.COMPLETE] なら、リクエストしたプロファイル別パッケージの分がちょうどそろう
 * @property failure [ListingStatus.FAILED] の理由
 */
public data class ProfileReads(
    val request: ProfileReadRequest,
    val status: ListingStatus,
    val packages: Map<MaterialJob, MaterialRead> = emptyMap(),
    val failure: String? = null,
) {
    /** 結果を使えるか。 */
    val complete: Boolean get() = status == ListingStatus.COMPLETE
}

/** ジャンルの問い合わせ結果。「該当データなし（正常）」と「失敗」を分ける。 */
public sealed interface GenreResult {
    /** 応答対象のリクエスト。 */
    public val request: GenreRequest

    /**
     * 問い合わせが成功した。
     *
     * @property request 応答対象のリクエスト
     * @property byEntry 起動用 Activity → ジャンル。ない起動用 Activity はジャンルなし。リクエストした起動用 Activity 以外は入れない
     */
    public data class Found(
        override val request: GenreRequest,
        val byEntry: Map<AppId, List<GenreId>>,
    ) : GenreResult

    /**
     * 問い合わせが失敗した。既存のジャンルを保持する。
     *
     * @property request 応答対象のリクエスト
     * @property cause 理由
     */
    public data class Failed(
        override val request: GenreRequest,
        val cause: String,
    ) : GenreResult
}

/**
 * 生成器にリクエストする起動用 Activity 1 つ。結果との照合は起動用 Activity で行う。
 *
 * @property entry 生成器の入力（ジャンルは入れない。ジャンルのキーはスナップショットが別に足す）
 */
@ConsistentCopyVisibility
public data class KeyJob internal constructor(
    val entry: AppEntry,
)

/** 起動用 Activity 1 つの検索キー生成結果。 */
public sealed interface KeyOutcome {
    /**
     * 生成できた。
     *
     * @property keys 検索キー
     */
    public data class Built(
        val keys: List<SearchKey>,
    ) : KeyOutcome

    /**
     * 生成できなかった。
     *
     * @property failure 失敗
     */
    public data class Failed(
        val failure: Failure,
    ) : KeyOutcome
}

/**
 * 同期 1 回の適用結果（[IndexRules.apply] の出力）。
 *
 * @property snapshot 次のスナップショット
 * @property appliedProfiles 一覧とアプリ情報の両方が有効で、結果を適用したプロファイル。スナップショットの [IndexSnapshot.listings] には、
 *   一覧が読めてもアプリ情報を読み終えた後に読めなくなったプロファイルを、その読み取りの状態で残す
 * @property consumableNotices このスナップショットを保存できたら消去してよいパッケージ変更通知の番号（適用したプロファイル別パッケージの通知と、不在を確定したプロファイル別パッケージの通知）
 * @property staleIcons アイコンを失効させるプロファイル別パッケージ（作り直しを試したか削除したもの）。キーやジャンルだけが変わったものは入らないので、
 *   保存の判断には使わない（最後に保存できたスナップショットと [snapshot] を比べる）
 */
public data class SyncOutcome(
    val snapshot: IndexSnapshot,
    val appliedProfiles: Set<Long>,
    val consumableNotices: Set<Long>,
    val staleIcons: Set<PackageKey>,
)
