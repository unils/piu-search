// SPDX-License-Identifier: Apache-2.0

package jp.piu.search

/**
 * 検索の画面のセッションの状態。[SearchViewModel] が 1 つだけ持ち、入力を学習に使うか・起動を受け付けるか・並びを変えてよいかを、すべてこれで決める。
 *
 * | 今の状態 | 出来事 | 次の状態 |
 * |---|---|---|
 * | [Searching]・[Opened] | アプリを選んだ | [Opening] |
 * | [Opening] | OS が起動を受け付けた | [Opened]（画面を離れていたら [Away]） |
 * | [Opening] | OS が起動を拒んだ | [Searching]（画面を離れていたら [Away]） |
 * | [Searching]・[Opened] | 画面を離れた | [Away] |
 * | [Opened] | 検索語を打った・行のメニューで学習を変えた | [Searching] |
 * | [Away] | 画面に戻った・検索語を打った | [Searching] |
 * | どれでも | 呼び出し直された | [Searching] |
 *
 * [Opened] で操作できるのは、起動処理中に回転で作り直し、閉じずに残った画面だけ（元の画面は閉じかけで、Activity が操作を受けない）。
 * 回転などの構成の変更は画面を離れたことにせず、どの状態も変えない。
 * [Opening] の間に画面を離れても・打っても、受理した起動が終わるまで [Opening] のまま。
 */
internal sealed interface SessionState {
    /**
     * 並びを止めているか。選んだアプリの記録は起動の前に届くので、そのまま並びに使うと、押した行の場所に別のアプリが出る。
     * 止めている間に届いた記録は、止めない状態に移ったときに反映する。
     */
    val holdsOrder: Boolean

    /** 検索中。打った文字の列と見えていた結果を学習に使う。 */
    data object Searching : SessionState {
        override val holdsOrder = false
    }

    /**
     * 起動処理中。受理した起動の、記録の保存と OS の受付を待っている。比べるのは参照（呼び出し直しの後に届いた、古い起動の完了を見分ける）。
     *
     * @property screen アプリを選んだ画面。OS が受け付けたら、この画面だけを閉じる
     */
    class Opening(
        val screen: ScreenToken,
    ) : SessionState {
        override val holdsOrder = true
    }

    /** 起動を OS に渡した。画面はまだ見えていて、閉じるか、起動したアプリに隠れるのを待っている。 */
    data object Opened : SessionState {
        override val holdsOrder = true
    }

    /** 画面を離れた。誰も見ていないので、届いた記録はすぐ反映し、戻ったときの最初の表示に間に合わせる。 */
    data object Away : SessionState {
        override val holdsOrder = false
    }
}
