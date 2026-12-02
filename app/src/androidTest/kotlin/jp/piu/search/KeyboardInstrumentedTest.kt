// SPDX-License-Identifier: Apache-2.0

package jp.piu.search

import android.accessibilityservice.AccessibilityServiceInfo
import android.content.Intent
import android.graphics.Rect
import android.os.Bundle
import android.os.SystemClock
import android.view.accessibility.AccessibilityNodeInfo
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.runner.lifecycle.ActivityLifecycleMonitorRegistry
import androidx.test.runner.lifecycle.Stage
import org.junit.After
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith

// キーボード（IME）を出しておく範囲（ui.md の「検索画面」）を本物の Android で確かめる。
// 長押しのメニューを開いても閉じない（閉じると一覧が下がり、押していた行が指の下からずれる）。すべてのアプリでは下げる。
// Compose のテストの規則（ComposeTestRule）を使わない。使うと、テストのプロセスの入力欄が IME の代わりにテスト用の入力へつながり、
// キーボードが出ない（API 37 のエミュレータで、検索窓を押しても IME へ表示の要求が届かなかった）。
// 画面の操作は、TalkBack と同じユーザー補助の API と、shell の入力で行う
@RunWith(AndroidJUnit4::class)
class KeyboardInstrumentedTest {
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val context = instrumentation.targetContext
    private val automation = instrumentation.uiAutomation
    private val device = DeviceShell()
    private val records = TestRecords()
    private val transit = DeviceShell.label("乗換案内テスト", "Transit Test")
    private var showWithHardKeyboard: String? = null

    /**
     * 物理キーボードがある端末（エミュレータは PC のキーボードをつなぐ）でも、画面のキーボードを出す設定にしてから開く。
     * 切ったままだと、IME は表示の要求を受けても入力欄を描かず、高さ 0 のまま「出ている」になる（API 37 のエミュレータで確かめた）。
     */
    @Before
    fun openSearch() {
        showWithHardKeyboard = device.shell("settings get secure $SHOW_WITH_HARD_KEYBOARD").trim()
        writeShowWithHardKeyboard("1")
        records.forget(QUERY)
        // ほかのウィンドウ（メニューのポップアップ）の中も探せるようにする
        automation.serviceInfo =
            automation.serviceInfo.apply { flags = flags or AccessibilityServiceInfo.FLAG_RETRIEVE_INTERACTIVE_WINDOWS }
        // ランチャーのアイコンと同じ intent で開く
        val launch = context.packageManager.getLaunchIntentForPackage(context.packageName)!!
        context.startActivity(launch.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        device.waitFor("検索の画面が前に出る") { searchActivity() != null }
    }

    @After
    fun restore() {
        // 画面を閉じる処理が失敗しても、端末の設定は必ず戻す
        try {
            onMain { resumedSearch()?.finish() }
            // 次のテストが、閉じかけの画面を開いた画面と取り違えないようにする
            device.waitFor("検索の画面が閉じる") { searchActivity() == null }
            // 「この検索語では表示しない」の記録を残さない
            records.forget(QUERY)
        } finally {
            showWithHardKeyboard?.let(::writeShowWithHardKeyboard)
        }
    }

    /**
     * 画面のキーボードの設定を [value] にし、読み返して確かめる（"null" は設定を消す）。
     * 全体を回したとき、戻したはずの設定が 1 のまま端末に残ったことがあった
     * （API 37 で 3 回のうち 2 回。原因は未確認。:data のインストルメンテーションテストが同時に動いている）。
     */
    private fun writeShowWithHardKeyboard(value: String) {
        device.waitFor("画面のキーボードの設定が $value になる") {
            if (value == "null") {
                device.shell("settings delete secure $SHOW_WITH_HARD_KEYBOARD")
            } else {
                device.shell("settings put secure $SHOW_WITH_HARD_KEYBOARD $value")
            }
            device.shell("settings get secure $SHOW_WITH_HARD_KEYBOARD").trim() == value
        }
    }

    @Test
    fun rowMenuKeepsTheKeyboard() {
        device.waitFor("開いたらキーボードが出る") { imeVisible() }
        typeQuery()
        awaitNode("検索の結果") { it.isRow(transit) }

        // 戻るキーはメニューを閉じ、キーボードは残す（キーボードが先に受けると、メニューが残ったまま一覧が下がる）
        longPressRow()
        assertImeStaysVisible("メニューを開いた")
        device.shell("input keyevent KEYCODE_BACK")
        device.waitFor("戻るキーでメニューが閉じる") { findNode { it.isMenuItem(RowAction.APP_INFO) } == null }
        assertImeStaysVisible("戻るキーでメニューを閉じた")

        // TalkBack は入力フォーカスを持つウィンドウ（メニュー）から読み始め、項目をユーザー補助の API で押す。同じ方法で選ぶ
        longPressRow()
        val suppress = awaitNode("「この検索語では表示しない」") { it.isMenuItem(RowAction.SUPPRESS) }
        assertTrue(suppress.performAction(AccessibilityNodeInfo.ACTION_CLICK))

        device.waitFor("行が消える") { findNode { it.isRow(transit) } == null }
        assertImeStaysVisible("「この検索語では表示しない」を選んだ")
    }

    @Test
    fun allAppsLowersTheKeyboard() {
        device.waitFor("開いたらキーボードが出る") { imeVisible() }
        val button = awaitNode("すべてのアプリのボタン") { it.viewIdResourceName == ALL_APPS_BUTTON_TAG }

        assertTrue(button.performAction(AccessibilityNodeInfo.ACTION_CLICK))
        awaitNode("すべてのアプリの一覧") { it.viewIdResourceName == ALL_APPS_LIST_TAG }
        device.waitFor("すべてのアプリでキーボードが下がる") { !imeVisible() }

        assertTrue(button.performAction(AccessibilityNodeInfo.ACTION_CLICK))
        device.waitFor("検索に戻るとキーボードが出る") { imeVisible() }
    }

    @Test
    fun returningFromSettingsRestoresTheKeyboardOnlyIfItWasShown() {
        device.waitFor("開いたらキーボードが出る") { imeVisible() }
        // キーボードが出きる前に離れると、API 28 は戻ったときに出し直すことがある。利用者の操作に合わせ、出きってから離れる
        assertImeStaysVisible("開いた")
        openSettingsAndBack()
        // 戻った直後の insets は、離れる前のもののことがある（API 28）。出たまま続くことを見る
        device.waitFor("戻るとキーボードが出直す") { imeVisible() }
        assertImeStaysVisible("設定から戻った")

        // 利用者が閉じてから離れたときは、戻っても出さない（下の結果を見たいという意思なので）
        device.shell("input keyevent KEYCODE_BACK")
        device.waitFor("戻るキーでキーボードが閉じる") { !imeVisible() }
        openSettingsAndBack()
        val until = SystemClock.uptimeMillis() + STAY_MILLIS
        while (SystemClock.uptimeMillis() < until) {
            assertTrue("閉じたまま離れて戻ったとき、キーボードが出た", !imeVisible())
            SystemClock.sleep(POLL_MILLIS)
        }
    }

    /**
     * 検索窓の中の歯車から設定画面を開き、閉じて検索の画面に戻る。
     * 設定画面は戻るキーではなく finish で閉じる。API 28 のエミュレータで shell から戻るキーを送ると、
     * 設定画面が閉じた直後に戻った検索の画面まで閉じることがあった（6 回に 1 回ほど）
     */
    private fun openSettingsAndBack() {
        assertTrue(awaitNode("設定のボタン") { it.viewIdResourceName == SETTINGS_BUTTON_TAG }.performAction(AccessibilityNodeInfo.ACTION_CLICK))
        var settings: SettingsActivity? = null
        device.waitFor("設定画面が前に出る") {
            settings = onMain { resumed<SettingsActivity>() }
            settings != null && settings!!.hasWindowFocus()
        }
        onMain { settings!!.finish() }
        device.waitFor("検索の画面に戻る") { searchActivity() != null }
    }

    /** 検索窓に [QUERY] を入れ、入ったことを確かめる。入っていなければ入れ直す（結果を待つ前に、入力の取りこぼしと見分けるため）。 */
    private fun typeQuery() {
        device.waitFor("検索窓に検索語が入る") {
            val field = findNode { it.viewIdResourceName == SEARCH_FIELD_TAG } ?: return@waitFor false
            if (field.text?.toString() == QUERY) return@waitFor true
            field.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, setText(QUERY))
            SystemClock.sleep(SETTLE_MILLIS)
            findNode { it.viewIdResourceName == SEARCH_FIELD_TAG }?.text?.toString() == QUERY
        }
    }

    /** 結果の行を指で長押しする（ユーザー補助の長押しの操作ではなく、タッチで）。 */
    private fun longPressRow() {
        val bounds = Rect().also { awaitNode("検索の結果") { node -> node.isRow(transit) }.getBoundsInScreen(it) }
        val (x, y) = bounds.centerX() to bounds.centerY()
        device.shell("input swipe $x $y $x $y $LONG_PRESS_MILLIS")
        awaitNode("メニュー") { it.isMenuItem(RowAction.APP_INFO) }
        // メニューのウィンドウが入力フォーカスを持つ（戻るキーと TalkBack がメニューに向く）
        device.waitFor("メニューが入力フォーカスを持つ") { findNode { it.isMenuItem(RowAction.APP_INFO) }?.window?.isFocused == true }
    }

    private fun AccessibilityNodeInfo.isRow(label: String): Boolean = isClickable && hasLabel(label)

    private fun AccessibilityNodeInfo.isMenuItem(action: RowAction): Boolean =
        isClickable && isVisibleToUser && hasLabel(context.getString(action.label))

    /** 押せる要素の文。Compose は子の文を子の要素として出す（押せる要素自身は文を持たない）。 */
    private fun AccessibilityNodeInfo.hasLabel(label: String): Boolean =
        text?.toString() == label || (0 until childCount).any { getChild(it)?.text?.toString() == label }

    private fun awaitNode(
        what: String,
        predicate: (AccessibilityNodeInfo) -> Boolean,
    ): AccessibilityNodeInfo {
        var found: AccessibilityNodeInfo? = null
        device.waitFor("「$what」が見つかる") {
            found = findNode(predicate)
            found != null
        }
        return found!!
    }

    /** 画面のすべてのウィンドウから、[predicate] に合う最初の要素を探す。 */
    private fun findNode(predicate: (AccessibilityNodeInfo) -> Boolean): AccessibilityNodeInfo? =
        automation.windows.firstNotNullOfOrNull { window -> window.root?.let { search(it, predicate) } }

    /**
     * [node] から下を探す。要素は読み直してから見る。UiAutomation は要素を手元に控えていて、
     * アプリのデータを消した直後の 1 回目は、後から出た結果の行が控えに入らず見つからなかった（API 37）。
     */
    private fun search(
        node: AccessibilityNodeInfo,
        predicate: (AccessibilityNodeInfo) -> Boolean,
    ): AccessibilityNodeInfo? {
        if (!node.refresh()) return null
        if (predicate(node)) return node
        return (0 until node.childCount).firstNotNullOfOrNull { i -> node.getChild(i)?.let { search(it, predicate) } }
    }

    private fun setText(text: String) =
        Bundle().apply { putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, text) }

    /** 前に出ている検索の画面。 */
    private fun searchActivity(): SearchActivity? = onMain { resumedSearch() }

    /** 検索の画面のウィンドウで、キーボードが出ているか。 */
    private fun imeVisible(): Boolean =
        onMain {
            val insets = resumedSearch()?.window?.decorView?.let(ViewCompat::getRootWindowInsets)
            insets?.isVisible(WindowInsetsCompat.Type.ime()) == true
        }

    /** しばらくの間、キーボードが出たままか。閉じる処理は OS を経て非同期に届くので、1 回の確認では見逃す。 */
    private fun assertImeStaysVisible(what: String) {
        val until = SystemClock.uptimeMillis() + STAY_MILLIS
        while (SystemClock.uptimeMillis() < until) {
            assertTrue("${what}とき、キーボードが閉じた", imeVisible())
            SystemClock.sleep(POLL_MILLIS)
        }
    }

    /** メインスレッドから呼ぶ。 */
    private fun resumedSearch(): SearchActivity? = resumed<SearchActivity>()

    /** 前に出ている [T] の画面。メインスレッドから呼ぶ。 */
    private inline fun <reified T> resumed(): T? =
        ActivityLifecycleMonitorRegistry
            .getInstance()
            .getActivitiesInStage(Stage.RESUMED)
            .filterIsInstance<T>()
            .singleOrNull()

    private fun <T> onMain(block: () -> T): T {
        var result: Result<T>? = null
        instrumentation.runOnMainSync { result = runCatching(block) }
        return result!!.getOrThrow()
    }

    private companion object {
        /** テスト用の乗換のアプリが出る検索語。 */
        const val QUERY = "のりかえ"

        const val SHOW_WITH_HARD_KEYBOARD = "show_ime_with_hard_keyboard"

        /** 長押しに数える押下の長さ（ミリ秒）。OS の既定の長押しの時間（0.4〜0.5 秒）より長くする。 */
        const val LONG_PRESS_MILLIS = 1_000

        const val STAY_MILLIS = 1_500L

        /** 検索窓に入れた文字が残ったかを見るまでの時間。 */
        const val SETTLE_MILLIS = 1_000L

        const val POLL_MILLIS = 100L
    }
}
