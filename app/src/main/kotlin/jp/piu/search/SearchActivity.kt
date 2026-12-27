// SPDX-License-Identifier: Apache-2.0

package jp.piu.search

import android.content.Intent
import android.os.Bundle
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.setValue
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.createSavedStateHandle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.viewmodel.initializer
import androidx.lifecycle.viewmodel.viewModelFactory
import jp.piu.search.core.search.AppId
import kotlinx.coroutines.launch

/**
 * 検索の画面。ランチャーのアイコン・デジタルアシスタント（`ACTION_ASSIST`）・クイック設定のタイル（[SearchTileService]）から開く。
 *
 * 状態は [SearchViewModel] が持ち、この画面は描画と、OS の画面（アプリ情報・設定・学習データの一覧・索引の状態・アシスタントの設定）を開く操作だけを持つ。
 * `onStart`/`onStop` は前面の通知を ViewModel に渡すだけ。設定は流れで受けるので、`onResume` で読み直さない。
 *
 * 起動のモードは singleTask で、どの起動経路から何度呼んでも画面は 1 つ。画面が残っているところへ呼び出し直されたら
 * [onNewIntent] で受け、新しく開いたときと同じ空の検索語・個人用に戻す。
 * 結果のアプリを開いたら、OS が受け付けた後にこの画面を閉じてタスクごと消す。閉じるのは、起動を受け付けた画面（Activity インスタンスの識別値 [screen]）だけ。
 * 閉じかけ・壊れかけの画面への操作は受けない（閉じる前の追加のタップで、記録と起動を重ねないため）。
 */
class SearchActivity : ComponentActivity() {
    private lateinit var viewModel: SearchViewModel
    private lateinit var entrySetup: EntrySetup

    // この画面の Activity インスタンスの識別値。作り直した画面は別の識別値になり、作り直す前の起動の完了で閉じない
    private val screen = ScreenToken()

    // 離れたとき（onPause）にキーボードが出ていたか。戻ったときに出し直すかを決める。
    // onStop では遅い（次の画面が入力フォーカスを取った時点で、OS がキーボードを閉じている）
    private var keyboardShownWhenPaused = false
    private var restoreRequests = 0

    // キーボードを出し直す合図。0 は合図なし。画面が前にある（RESUMED の）間だけ 0 以外にし、
    // 離れたら 0 に戻して、フォーカスを待っている古い合図を取り消す
    private var restoreKeyboardKey by mutableIntStateOf(0)

    // 画面を離れた（onStop の）回数。変わったら長押しのメニューを閉じる
    private var screenStops by mutableIntStateOf(0)

    override fun onCreate(savedInstanceState: Bundle?) {
        // 状態バーとナビゲーションバーの裏まで描き、余白は insets で取る
        enableEdgeToEdge()
        super.onCreate(savedInstanceState)
        val container = appContainer
        entrySetup = EntrySetup(this)
        // 構成の変更では同じ状態とセッションを使い、プロセス終了後の再起動と状態復元では検索語だけを戻す
        viewModel =
            ViewModelProvider(
                this,
                viewModelFactory { initializer { SearchViewModel(container.searchDependencies(), createSavedStateHandle()) } },
            )[SearchViewModel::class.java]
        // 止まっている（onStop の後の）元の画面も閉じるよう、作ってから壊すまで受ける
        lifecycleScope.launch {
            viewModel.finishRequests.collect { finished ->
                if (finished === screen && !isFinishing && !isDestroyed) finishAndRemoveTask()
            }
        }
        setContent {
            PiuTheme {
                val state by viewModel.uiState.collectAsState()
                // すべてのアプリを出しているときの「戻る」は、画面を閉じずに検索の結果に戻す
                BackHandler(enabled = state.showingAllApps) { if (accepting()) viewModel.showAllApps(false) }
                SearchScreen(
                    query = state.query,
                    onQueryChange = ::changeQuery,
                    content = state.content,
                    icons = container.icons,
                    onOpen = ::openApp,
                    onSearchAction = { if (accepting()) viewModel.openTopResult(screen) },
                    showingAllApps = state.showingAllApps,
                    onShowAllApps = { if (accepting()) viewModel.showAllApps(it) },
                    profileSwitch = state.profileSwitch,
                    onSelectProfile = { if (accepting()) viewModel.selectProfile(it) },
                    rowMenu = viewModel::menuFor,
                    onRowAction = ::onRowAction,
                    onboarding = if (state.onboardingShown) onboardingActions() else null,
                    focusKey = state.focusKey,
                    restoreKeyboardKey = restoreKeyboardKey,
                    menuResetKey = screenStops,
                    notices = state.notices,
                    onUndoNotice = viewModel::undo,
                    onNoticeDone = viewModel::noticeDone,
                    onRowCapacity = viewModel::onRowCapacity,
                    onScrolled = viewModel::onScrolled,
                    searchBarOnTop = state.searchBarOnTop,
                    showReasons = state.showReasons,
                    workPausedNotice = state.workPausedNotice,
                    indexNotice = state.indexNotice,
                    onIndexNotice = ::openIndexStatus,
                    openRecordFailed = state.openRecordFailed,
                    recordsRebuilt = state.recordsRebuilt,
                    onRecordsRebuiltShown = viewModel::rebuiltNoticeShown,
                    onOpenSettings = ::openSettings,
                )
            }
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        // 呼び出し直された。前の検索語やすべてのアプリの表示を残さず、新しく開いたときと同じにする（ui.md の「画面の振る舞い」）
        viewModel.reset()
    }

    override fun onStart() {
        super.onStart()
        viewModel.onScreenStarted()
    }

    override fun onResume() {
        super.onResume()
        if (keyboardShownWhenPaused) restoreKeyboardKey = ++restoreRequests
        keyboardShownWhenPaused = false
    }

    override fun onPause() {
        keyboardShownWhenPaused = ViewCompat.getRootWindowInsets(window.decorView)?.isVisible(WindowInsetsCompat.Type.ime()) == true
        restoreKeyboardKey = 0
        super.onPause()
    }

    override fun onStop() {
        // 何も開かずに画面を離れた（アプリ情報を開いた・ホームに戻った）なら、打った文字の列を残さない
        viewModel.onScreenStopped(isChangingConfigurations)
        // 長押しのメニューを開いたままホームに戻り、呼び出し直すと、同じ行が残ればメニューも開いたまま残った
        // （直す前の版でも、2026-12 に API 37 のエミュレータで確かめた）
        screenStops++
        super.onStop()
    }

    /** 結果の行を押した。閉じかけ・壊れかけの画面では受けない（閉じる前の追加のタップで、記録と起動を重ねないため）。 */
    internal fun openApp(app: AppId) {
        if (accepting()) viewModel.open(app, screen)
    }

    /** 検索語を打った・消した。閉じかけの画面では受けない（見えている一覧を並べ直さず、新しいセッションも始めないため）。 */
    internal fun changeQuery(raw: String) {
        if (accepting()) viewModel.onQueryChange(raw)
    }

    private fun accepting(): Boolean = !isFinishing && !isDestroyed

    private fun onboardingActions() =
        OnboardingActions(
            onOpenAssistantSettings = {
                if (!entrySetup.openAssistantSettings()) {
                    Toast.makeText(this, R.string.settings_open_failed, Toast.LENGTH_SHORT).show()
                }
            },
            onRequestTile = if (entrySetup.canRequestTile) entrySetup::requestAddTile else null,
            onDismiss = viewModel::dismissOnboarding,
        )

    private fun onRowAction(
        row: ResultRow,
        action: RowAction,
    ) {
        if (!accepting()) return
        when (action) {
            RowAction.APP_INFO -> {
                if (!appContainer.launcher.showDetails(row.app, this)) viewModel.appInfoFailed(row)
            }

            RowAction.SUPPRESS -> {
                viewModel.suppress(row)
            }

            RowAction.FORGET_LEARNING -> {
                viewModel.forgetLearning(row)
            }

            RowAction.MANAGE_LEARNING -> {
                // 同じタスク（履歴画面に残さない）に積む。「戻る」で検索の画面に、打っていた検索語のまま戻る
                startActivity(Intent(this, LearnedListActivity::class.java))
            }
        }
    }

    private fun openSettings() {
        if (!accepting()) return
        // 学習データの一覧と同じく、同じタスク（履歴画面に残さない）に積む。「戻る」で検索画面に戻る
        startActivity(Intent(this, SettingsActivity::class.java))
    }

    private fun openIndexStatus() {
        if (!accepting()) return
        // 設定画面と同じく、同じタスクに積む。「戻る」で検索の画面に戻る
        startActivity(Intent(this, IndexStatusActivity::class.java))
    }
}
