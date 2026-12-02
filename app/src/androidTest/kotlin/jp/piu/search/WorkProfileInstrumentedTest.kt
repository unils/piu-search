// SPDX-License-Identifier: Apache-2.0

package jp.piu.search

import android.content.pm.LauncherApps
import android.os.Build
import android.os.UserHandle
import android.os.UserManager
import android.util.Log
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.v2.createEmptyComposeRule
import androidx.compose.ui.test.longClick
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.printToLog
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import jp.piu.search.core.search.LearnedPair
import jp.piu.search.core.search.LearningDecision
import jp.piu.search.core.state.ListingStatus
import jp.piu.search.core.state.RecordsRequest
import jp.piu.search.core.text.NormalizedText
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

// 仕事用プロファイルの切り替え・「仕事用アプリに N 件」・一時停止中の仕事用アプリを開いたときの OS の確認（M3-02）、
// 一時停止から戻ったときの結果、仕事用プロファイルを消した後の索引と記録（docs/design/architecture.md の「プロファイル」）。
// 仕事用プロファイルを作った端末でだけ確かめる（作り方は docs/developer-guide.md の「仕事用プロファイル」）。
// 前提がないときの扱いは WorkProfiles（計測用の引数 requireWorkProfile）
@OptIn(ExperimentalTestApi::class)
@RunWith(AndroidJUnit4::class)
class WorkProfileInstrumentedTest {
    @get:Rule
    val compose = createEmptyComposeRule()

    private val context = InstrumentationRegistry.getInstrumentation().targetContext
    private val device = DeviceShell()
    private val records = TestRecords()
    private val query = if (DeviceShell.isJapanese) "しょうぎ" else "shogi"
    private val game = DeviceShell.label("将棋テスト", "Shogi Test")
    private var workUser: UserHandle? = null
    private var removedFromPersonal = false
    private var scenario: ActivityScenario<SearchActivity>? = null

    @After
    fun restore() {
        scenario?.close()
        // 一時停止を戻すのが失敗しても、個人用の将棋は戻す（ほかのテストの前提）
        restoreGameToPersonal()
        workUser?.let { setQuietMode(it, enabled = false) }
        device.shell("am force-stop ${DeviceShell.GAME}")
        // 検索の結果から開いた選択（R1）の学習を、ほかのテストに残さない
        records.forget(query)
        records.forget(RECORDED_QUERY)
        records.forget(SUPPRESSED_QUERY)
    }

    @Test
    fun workMatchesSwitchAndPausedLaunch() {
        val work = workWithGame() ?: return
        // 将棋のアプリを仕事用にだけ置く（個人用からは、データを残して外す）
        removeGameFromPersonal()

        scenario = ActivityScenario.launch(SearchActivity::class.java)
        compose.waitUntilAtLeastOneExists(hasTestTag(PROFILE_SWITCH_TAG), DeviceShell.TIMEOUT_MILLIS)
        compose.onNodeWithTag(SEARCH_FIELD_TAG).performTextInput(query)

        // 個人用（開いたときの選択）に一致がなく、仕事用に 1 件
        showWorkMatches()
        compose.waitUntilAtLeastOneExists(hasText(game), DeviceShell.TIMEOUT_MILLIS)

        if (!canPause()) return
        pause(work)
        // 一時停止中も起動用 Activity の一覧に出る（出なければ、同期で索引から消え、開けなくなる）
        assertTrue(context.getSystemService(LauncherApps::class.java).getActivityList(DeviceShell.GAME, work).isNotEmpty())

        compose.onNodeWithText(game).performClick()

        // OS が「仕事用アプリを再開しますか」を出す（AOSP の ActivityStartInterceptor.interceptQuietProfileIfNeeded）
        device.waitFor("OS の再開の確認が出る") { device.resumedActivityLines().any { "UnlaunchableAppActivity" in it } }
        device.shell("input keyevent KEYCODE_BACK")
    }

    @Test
    fun workResultsComeBackAfterUnpausing() {
        val work = workWithGame() ?: return
        if (!canPause()) return
        removeGameFromPersonal()

        scenario = ActivityScenario.launch(SearchActivity::class.java)
        compose.waitUntilAtLeastOneExists(hasTestTag(PROFILE_SWITCH_TAG), DeviceShell.TIMEOUT_MILLIS)
        compose.onNodeWithText(context.getString(R.string.profile_work)).performClick()
        pause(work)
        // 一時停止中の同期は、仕事用を取得できないものとして扱い、以前の索引を残す（architecture.md の「プロファイルと同期全体の失敗」）
        sync()

        setQuietMode(work, enabled = false)
        workUser = null
        compose.waitUntilDoesNotExist(hasTestTag(WORK_PAUSED_TAG), DeviceShell.TIMEOUT_MILLIS)
        sync()

        // 戻った後は、仕事用の一覧を取得できたものとして索引に持ち、仕事用の結果が出る
        val serial = serialOf(work)
        val snapshot = context.appContainer.index.snapshot.value
        assertEquals(ListingStatus.COMPLETE, snapshot.listings[serial])
        assertTrue(snapshot.packages.keys.any { it.profileSerial == serial && it.packageName == DeviceShell.GAME })
        compose.onNodeWithText(context.getString(R.string.profile_personal)).performClick()
        compose.onNodeWithTag(SEARCH_FIELD_TAG).performTextInput(query)
        showWorkMatches()
        compose.waitUntilAtLeastOneExists(hasText(game) and hasClickAction(), DeviceShell.TIMEOUT_MILLIS)
        // 仕事用のアプリを前に出すところまでは確かめない。API 37 のエミュレータでは、仕事用の Activity が前に出た後、
        // 個人用の画面でキーボードの表示の切り替え（insets のアニメーション）が終わらなくなり、後のテストの画面が潰れた（2026-12-02）
    }

    @Test
    fun workAppInfoOpensTheWorkProfileSettings() {
        val work = workWithGame() ?: return
        val workId = WorkProfiles.userId(work)
        // 個人用から外し、個人用の設定ではそのアプリのページが開けない状態にする
        removeGameFromPersonal()

        scenario = ActivityScenario.launch(SearchActivity::class.java)
        compose.waitUntilAtLeastOneExists(hasTestTag(PROFILE_SWITCH_TAG), DeviceShell.TIMEOUT_MILLIS)
        compose.onNodeWithText(context.getString(R.string.profile_work)).performClick()
        compose.onNodeWithTag(SEARCH_FIELD_TAG).performTextInput(query)
        compose.waitUntilAtLeastOneExists(hasText(game) and hasClickAction(), DeviceShell.TIMEOUT_MILLIS)

        compose.onNode(hasText(game) and hasClickAction()).performTouchInput { longClick() }
        compose.onNodeWithTag(rowActionTag(RowAction.APP_INFO)).performClick()

        // 仕事用プロファイルの設定（u<番号> の Settings）が前に出る（LauncherApps.startAppDetailsActivity）
        device.waitFor("仕事用プロファイルの設定が前に出る") {
            device.resumedActivityLines().any { "u$workId com.android.settings" in it }
        }
        device.shell("input keyevent KEYCODE_BACK")
    }

    @Test
    fun removingTheWorkProfileLeavesNoResultsOrRecords() {
        val work = workWithGame() ?: return
        val workId = WorkProfiles.userId(work)
        val serial = serialOf(work)
        removeGameFromPersonal()

        // 仕事用の将棋が検索に出ることを確かめてから、仕事用の学習と起動の記録を作る。
        // 検索の結果から開いて作らず、アプリを開いたときと同じリクエストを直に送る（理由は workResultsComeBackAfterUnpausing の末尾）
        scenario = ActivityScenario.launch(SearchActivity::class.java)
        compose.waitUntilAtLeastOneExists(hasTestTag(PROFILE_SWITCH_TAG), DeviceShell.TIMEOUT_MILLIS)
        compose.onNodeWithTag(SEARCH_FIELD_TAG).performTextInput(query)
        showWorkMatches()
        compose.waitUntilAtLeastOneExists(hasText(game) and hasClickAction(), DeviceShell.TIMEOUT_MILLIS)
        scenario?.close()
        scenario = null
        val app =
            context.appContainer.index.snapshot.value
                .apps()
                .single { it.id.profileSerial == serial && it.id.packageName == DeviceShell.GAME }
                .id
        val pair = LearnedPair(NormalizedText(RECORDED_QUERY), app)
        val now = System.currentTimeMillis()
        submit(RecordsRequest.Open(LearningDecision(selection = pair, rescues = emptyList()), launched = app, at = now))
        submit(RecordsRequest.Suppress(LearnedPair(NormalizedText(SUPPRESSED_QUERY), app), now))
        assertTrue(pair in records.learned())
        assertTrue(app in records.launches())

        // 仕事用を消す前に個人用へ戻す。仕事用にだけ置いたまま消すと、端末から消えて戻せないため
        restoreGameToPersonal()

        try {
            device.shell("pm remove-user $workId")
            device.waitFor("仕事用プロファイルが消える") { WorkProfiles.find() == null }

            // 記録: 整理（1 つのトランザクション）を終え、仕事用の学習と起動の記録が残らない
            records.settle()
            val state = context.appContainer.records.state.value
            assertEquals(emptySet<Long>(), state.pendingPrune)
            assertFalse(state.records.toString(), serial in checkNotNull(state.records).serials)

            // 索引: 次の同期で仕事用のプロファイル別パッケージと一覧状態を落とす
            sync()
            val snapshot = context.appContainer.index.snapshot.value
            assertTrue(snapshot.packages.keys.none { it.profileSerial == serial })
            assertFalse(serial in snapshot.listings)

            // 画面: 切り替えと「仕事用アプリに N 件」が出ず、個人用の将棋だけが出る
            scenario = ActivityScenario.launch(SearchActivity::class.java)
            compose.waitUntilAtLeastOneExists(hasTestTag(SEARCH_FIELD_TAG), DeviceShell.TIMEOUT_MILLIS)
            compose.onNodeWithTag(SEARCH_FIELD_TAG).performTextInput(query)
            compose.waitUntilAtLeastOneExists(hasText(game) and hasClickAction(), DeviceShell.TIMEOUT_MILLIS)
            compose.onNodeWithTag(PROFILE_SWITCH_TAG).assertDoesNotExist()
            compose.onNodeWithTag(WORK_MATCHES_TAG).assertDoesNotExist()
            assertEquals(1, compose.onAllNodes(hasText(game) and hasClickAction()).fetchSemanticsNodes().size)
        } finally {
            // ほかのテスト（data のものを含む）の前提を戻す。番号は新しくなる
            WorkProfiles.create(device)
        }
    }

    /** 仕事用プロファイルと、そこに入れた将棋のアプリ。なければ [WorkProfiles.missing] に渡して null。 */
    private fun workWithGame(): UserHandle? {
        val work = WorkProfiles.find() ?: return null.also { WorkProfiles.missing("仕事用プロファイルがない") }
        if (DeviceShell.GAME !in device.shell("pm list packages --user ${WorkProfiles.userId(work)} ${DeviceShell.GAME}")) {
            return null.also { WorkProfiles.missing("仕事用プロファイルにテスト用のアプリが入っていない") }
        }
        return work
    }

    private fun serialOf(user: UserHandle): Long = context.getSystemService(UserManager::class.java).getSerialNumberForUser(user)

    private fun removeGameFromPersonal() {
        device.shell("pm uninstall --user 0 ${DeviceShell.GAME}")
        removedFromPersonal = true
    }

    private fun restoreGameToPersonal() {
        if (removedFromPersonal) device.shell("cmd package install-existing --user 0 ${DeviceShell.GAME}")
        removedFromPersonal = false
    }

    private fun showWorkMatches() {
        val hint = context.resources.getQuantityString(R.plurals.work_matches, 1, 1)
        compose.waitUntilAtLeastOneExists(hasTestTag(WORK_MATCHES_TAG) and hasText(hint), DeviceShell.TIMEOUT_MILLIS)
        compose.onNodeWithTag(WORK_MATCHES_TAG).performClick()
    }

    // 一時停止の操作（requestQuietModeEnabled）は既定のホームアプリか shell にしか許されず、shell の権限を借りる
    // adoptShellPermissionIdentity は API 29 から。API 28 では一時停止を確かめられないので、記録して戻る。
    // 仕事用プロファイルの前提の欠けではないので、requireWorkProfile でも失敗にしない
    private fun canPause(): Boolean {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) return true
        Log.w(TAG, "一時停止の検査を飛ばした: API ${Build.VERSION.SDK_INT} では shell の権限を借りられない")
        return false
    }

    private fun pause(work: UserHandle) {
        workUser = work
        setQuietMode(work, enabled = true)
        compose.waitUntilAtLeastOneExists(hasTestTag(WORK_PAUSED_TAG), DeviceShell.TIMEOUT_MILLIS)
    }

    private fun sync() {
        runBlocking {
            withTimeout(DeviceShell.TIMEOUT_MILLIS) {
                context.appContainer.index
                    .requestSync()
                    .await()
            }
        }
    }

    private fun submit(request: RecordsRequest) {
        runBlocking { withTimeout(DeviceShell.TIMEOUT_MILLIS) { context.appContainer.records.request(request) } }
    }

    private fun setQuietMode(
        user: UserHandle,
        enabled: Boolean,
    ) {
        val automation = InstrumentationRegistry.getInstrumentation().uiAutomation
        automation.adoptShellPermissionIdentity()
        try {
            context.getSystemService(UserManager::class.java).requestQuietModeEnabled(enabled, user)
        } finally {
            automation.dropShellPermissionIdentity()
        }
        device.waitFor(if (enabled) "仕事用プロファイルが止まる" else "仕事用プロファイルが動く") {
            context.getSystemService(UserManager::class.java).isQuietModeEnabled(user) == enabled
        }
    }

    private companion object {
        const val TAG = "WorkProfileTest"
        const val RECORDED_QUERY = "しごと"
        const val SUPPRESSED_QUERY = "かいしゃ"
    }
}
