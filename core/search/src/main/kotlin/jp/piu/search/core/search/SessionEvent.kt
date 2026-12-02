// SPDX-License-Identifier: Apache-2.0

package jp.piu.search.core.search

/**
 * アプリを開いた経路（learning.md の R1・R2）。
 */
public enum class LaunchRoute {
    /** 検索の結果（確定キーを含む）。検索語が空でなければ選択（R1）になる。 */
    SEARCH_RESULT,

    /** 空の検索語の一覧（最近・よく使うアプリ）。 */
    SUGGESTION,

    /** すべてのアプリの一覧。検索語を残したまま開けば、その検索語が自動学習（R2）の候補になる。 */
    ALL_APPS,
}

/**
 * 検索画面のセッション（画面を開いてから、アプリを開くか画面を閉じるまで）の出来事 1 つ。[LearningPolicy] の入力。
 *
 * 時刻はエポックからのミリ秒で、外から渡す（テストで自由に進めるため）。出来事の列は時刻の順に並べる。
 */
public sealed interface SessionEvent {
    /** 出来事の時刻。 */
    public val at: Long

    /**
     * 検索語を打って [query] にし、結果の上位 [visibleResults] が画面に出た。[at] は入力の時刻で、検索試行の終わりの時刻になる。
     *
     * [visibleResults] は「初期表示範囲にあった」とみなす上位（[LearningConfig.visibleCount] 件まで）。
     * 打たずに同じ検索語の結果だけが変わったとき（索引・記録・タブ・読みの更新）は、新しい出来事を送らず、記録する側がこの出来事の
     * [visibleResults] を置き換える。同じ検索語でもう一度送ると、入力の時刻が進み、自動学習の期限（60 秒）を過ぎた検索試行が期限の内に戻るため。
     *
     * @property query 打たれたままの検索語（正規化しない）
     */
    public data class QueryChanged(
        override val at: Long,
        val query: String,
        val visibleResults: List<AppId>,
    ) : SessionEvent

    /** 結果をスクロールした。今の規則（R2 の「初期表示範囲にあった」は最初に出た上位で決める）では判定を変えない。 */
    public data class Scrolled(
        override val at: Long,
    ) : SessionEvent

    /** 「すべてのアプリ」の一覧を開いた。開いた経路は [AppOpened.route] で見るので、今の規則では判定を変えない。 */
    public data class AllAppsShown(
        override val at: Long,
    ) : SessionEvent

    /**
     * アプリ [app] を [route] から開いた。セッションはここで終わる。
     *
     * @property query 開いたときに検索窓にあった検索語（打ったまま）
     */
    public data class AppOpened(
        override val at: Long,
        val app: AppId,
        val route: LaunchRoute,
        val query: String,
    ) : SessionEvent

    /** 何も開かずに画面を閉じた。セッションはここで終わり、何も記録しない。 */
    public data class Closed(
        override val at: Long,
    ) : SessionEvent
}
