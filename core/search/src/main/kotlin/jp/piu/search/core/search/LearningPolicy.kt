// SPDX-License-Identifier: Apache-2.0

package jp.piu.search.core.search

import jp.piu.search.core.text.NormalizedText
import jp.piu.search.core.text.TextNormalizer

/**
 * 検索語とアプリの組 1 つ。検索語は正規化した厳密形。
 *
 * @property query 検索語の厳密形
 * @property app アプリ
 */
public data class LearnedPair(
    val query: NormalizedText,
    val app: AppId,
)

/**
 * 1 つのセッションから記録する組（[LearningPolicy.decide] の出力）。
 *
 * @property selection 選択（R1）。アプリを開かなかった・検索の結果から開かなかった・検索語が空なら null
 * @property rescues 自動学習（R2）。見つかった順（古い検索試行が先）
 * @property used アプリを出した学習のキーの組。回数を足さず、最後に使った時刻だけ進める（R5）
 */
public data class LearningDecision(
    val selection: LearnedPair?,
    val rescues: List<LearnedPair>,
    val used: LearnedPair? = null,
) {
    /** 記録するものがないか。 */
    public val isEmpty: Boolean get() = selection == null && rescues.isEmpty() && used == null

    /** 自動学習の通知で「取り消す」を選んだとき（learning.md の R2）: [pair] の自動学習を除いたもの。選択は残す。 */
    public fun withoutRescue(pair: LearnedPair): LearningDecision = copy(rescues = rescues - pair)

    /** 定数。 */
    public companion object {
        /** 何も記録しない。 */
        public val NONE: LearningDecision = LearningDecision(null, emptyList())
    }
}

/**
 * 学習の判定（learning.md の「規則」の R1・R2）。セッションの出来事の列から、記録する組を返す純粋な関数。
 *
 * 検索試行の区切り（learning.md の「用語の定義」）:
 *
 * - 検索語の厳密形が今の検索試行の最長入力語で始まる（書き足した・同じ）なら同じ検索試行で、長くなれば最長入力語を置き換える
 * - 最長入力語の前方部分に戻った（文字を消した途中）なら同じ検索試行で、最長入力語と「初期表示範囲にあった」結果はそのまま残す
 * - それ以外（消して別の語を打った）と、検索語が空になった後は、次の検索試行に移る
 *
 * 検索試行の終わりの時刻は、その検索試行での最後の入力（[SessionEvent.QueryChanged]）の時刻にした。
 * 画面を眺めているだけの時間を数えないと、検索語を残したまま長く一覧を探してから開いたアプリまで結びつけてしまうため。
 *
 * @property config 判定の数値（仮）
 */
public class LearningPolicy(
    private val config: LearningConfig = LearningConfig.DEFAULT,
) {
    /**
     * [events] から、記録する組を返す。最初の [SessionEvent.AppOpened] か [SessionEvent.Closed] でセッションが終わり、その後の出来事は見ない。
     * アプリを開かずに終わったら [LearningDecision.NONE]。
     */
    public fun decide(events: List<SessionEvent>): LearningDecision {
        val trials = ArrayList<Trial>()
        var current: Trial? = null
        for (event in events) {
            when (event) {
                is SessionEvent.QueryChanged -> current = onQuery(event, current, trials)
                is SessionEvent.AppOpened -> return decideOpen(event, current, trials)
                is SessionEvent.Closed -> return LearningDecision.NONE
                is SessionEvent.Scrolled, is SessionEvent.AllAppsShown -> Unit
            }
        }
        return LearningDecision.NONE
    }

    /** 検索語の変化を検索試行に振り分け、変化の後の今の検索試行を返す（検索語が空なら null）。 */
    private fun onQuery(
        event: SessionEvent.QueryChanged,
        current: Trial?,
        trials: MutableList<Trial>,
    ): Trial? {
        val text = TextNormalizer.strict(event.query).value
        if (text.isEmpty()) return null
        if (current == null || !(text.startsWith(current.representative) || current.representative.startsWith(text))) {
            return Trial(text, event.visibleResults.toSet(), event.at).also { trials.add(it) }
        }
        // 書き足したか同じなら最長入力語を進め、消している途中なら最長入力語と初期表示範囲にあった結果を残す
        if (text.startsWith(current.representative)) {
            current.representative = text
            current.visible = event.visibleResults.toSet()
        }
        current.lastInputAt = event.at
        return current
    }

    private fun decideOpen(
        event: SessionEvent.AppOpened,
        current: Trial?,
        trials: List<Trial>,
    ): LearningDecision {
        val query = TextNormalizer.strict(event.query)
        // すべてのアプリの一覧から開いたのは、結果で見つけて選んだのではないので選択にしない（learning.md の「例」の「ぎんこう」）
        val selection =
            if (event.route == LaunchRoute.SEARCH_RESULT &&
                LearningLimits.accepts(query)
            ) {
                LearnedPair(query, event.app)
            } else {
                null
            }
        val rescues =
            trials
                .filter { trial ->
                    event.app !in trial.visible &&
                        trial.representative.codePointCount(0, trial.representative.length) in
                        config.minRescueLength..LearningLimits.MAX_QUERY_CODE_POINTS &&
                        event.at - trial.lastInputAt <= config.rescueWindowMillis &&
                        // 前の検索試行が開いたときの検索語の前方部分なら、打ち直しの途中にすぎない（R2 の 4 つ目）。
                        // 今の検索試行（検索語を残したまま一覧やスクロールで開いた）にはこの条件をかけない（「てんき」「ぎんこう」の例）
                        (trial === current || !query.value.startsWith(trial.representative))
                }.map { it.representative }
                .distinct()
                .map { LearnedPair(NormalizedText(it), event.app) }
        return LearningDecision(selection, rescues)
    }

    /** 検索試行 1 つ。[visible] は最長入力語での結果の「初期表示範囲にあった」上位。 */
    private class Trial(
        var representative: String,
        var visible: Set<AppId>,
        var lastInputAt: Long,
    )
}
