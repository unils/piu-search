// SPDX-License-Identifier: Apache-2.0

package jp.piu.search

import android.content.pm.LauncherApps
import android.database.sqlite.SQLiteDatabase
import android.os.Build
import android.os.Process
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
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.test.performTouchInput
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import jp.piu.search.core.search.AppId
import jp.piu.search.core.search.LearnedPair
import jp.piu.search.core.search.LearningDecision
import jp.piu.search.core.state.ListingStatus
import jp.piu.search.core.state.RecordsRequest
import jp.piu.search.core.text.NormalizedText
import jp.piu.search.data.records.RecordsActor
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

// 仕事用プロファイルの切り替え・「仕事用アプリに N 件」・一時停止中の仕事用アプリを開いたときの OS の確認（M3-02）、
// 一時停止から戻ったときの結果、仕事用プロファイルを消した後の画面・索引・記録（docs/design/architecture.md の「プロファイル」）。
// 仕事用プロファイルを作った端末でだけ確かめる（作り方は docs/developer-guide.md の「仕事用プロファイル」）。
// 前提がないときの扱いは WorkProfiles（計測用の引数 requireWorkProfile）。
// 一時停止は API 29 以上でだけ確かめる（API 28 では記録して戻る。canPause）。仕事用の CI の枠は API 37 で回す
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

    /** このテストが書いた学習。後片付けでは、これだけを消す（利用者や手で試した学習を消さない）。 */
    private val written = ArrayList<LearnedPair>()

    @After
    fun restore() {
        scenario?.close()
        // 一時停止を戻すのが失敗しても、個人用の将棋は戻す（ほかのテストの前提）
        restoreGameToPersonal()
        workUser?.let { setQuietMode(it, enabled = false) }
        device.shell("am force-stop ${DeviceShell.GAME}")
        if (written.isNotEmpty()) {
            runBlocking { withTimeout(DeviceShell.TIMEOUT_MILLIS) { written.forEach { records.remove(it) } } }
        }
    }

    @Test
    fun workMatchesSwitchAndPausedLaunch() {
        val work = workWithGame() ?: return
        // 将棋のアプリを仕事用にだけ置く（個人用からは、データを残して外す）
        removeGameFromPersonal()

        openAndType()
        // 個人用（開いたときの選択）に一致がなく、仕事用に 1 件
        showWorkMatches()
        compose.waitUntilAtLeastOneExists(hasText(game), DeviceShell.TIMEOUT_MILLIS)

        if (!canPause()) return
        pause(work.handle)
        // 一時停止中も起動用 Activity の一覧に出る（出なければ、同期で索引から消え、開けなくなる）
        assertTrue(context.getSystemService(LauncherApps::class.java).getActivityList(DeviceShell.GAME, work.handle).isNotEmpty())

        compose.onNodeWithText(game).performClick()

        // OS が「仕事用アプリを再開しますか」を出す（AOSP の ActivityStartInterceptor.interceptQuietProfileIfNeeded）
        device.waitFor("OS の再開の確認が出る") { device.resumedActivityLines().any { "UnlaunchableAppActivity" in it } }
        device.shell("input keyevent KEYCODE_BACK")
    }

    @Test
    fun workResultsComeBackAfterUnpausing() {
        val work = workWithGame() ?: return
        if (!canPause()) return
        val serial = serialOf(work.handle)
        removeGameFromPersonal()

        // 止める前: 個人用に一致がなく「仕事用アプリに 1 件」。押して仕事用に切り替えると将棋が出る
        openAndType()
        showWorkMatches()
        compose.waitUntilAtLeastOneExists(hasText(game) and hasClickAction(), DeviceShell.TIMEOUT_MILLIS)
        waitForListing(serial, ListingStatus.COMPLETE)

        // 止めている間: アプリ自身の同期で仕事用を取得できないものとして扱い、以前の索引と結果を残す
        // （architecture.md の「プロファイルと同期全体の失敗」）
        pause(work.handle)
        waitForListing(serial, ListingStatus.UNAVAILABLE)
        assertTrue(hasGameIn(serial))
        compose.onNodeWithText(game).assertExists()

        // 戻した後: テストからは同期をリクエストしない。アプリが再開とロック解除のブロードキャストで同期し直し、
        // 同じ画面で一時停止の表示が消えて、仕事用を取得できた状態に戻る
        setQuietMode(work.handle, enabled = false)
        workUser = null
        compose.waitUntilDoesNotExist(hasTestTag(WORK_PAUSED_TAG), DeviceShell.TIMEOUT_MILLIS)
        waitForListing(serial, ListingStatus.COMPLETE)
        assertTrue(hasGameIn(serial))
        compose.waitUntilAtLeastOneExists(hasText(game) and hasClickAction(), DeviceShell.TIMEOUT_MILLIS)
        // 仕事用のアプリを前に出すところまでは確かめない。API 37 のエミュレータでは、仕事用の Activity が前に出た後、
        // 個人用の画面でキーボードの表示の切り替え（insets のアニメーション）が終わらなくなり、後のテストの画面が潰れた（2026-12-02）
    }

    @Test
    fun workAppInfoOpensTheWorkProfileSettings() {
        val work = workWithGame() ?: return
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
            device.resumedActivityLines().any { "u${work.id} com.android.settings" in it }
        }
        device.shell("input keyevent KEYCODE_BACK")
    }

    @Test
    fun removingTheWorkProfileLeavesNoResultsOrRecords() {
        val work = workWithGame() ?: return
        // 消すのは、計測用の引数で仕事用の検査を求められ、かつテストのために作ったプロファイルのときだけ。
        // 利用者の本物の仕事用プロファイルを消さないため
        if (!WorkProfiles.required) return WorkProfiles.missing("仕事用プロファイルを消す検査は ${WorkProfiles.REQUIRE_ARGUMENT}=true のときだけ")
        if (!work.isTestProfile) return WorkProfiles.missing("仕事用プロファイルがテストで作ったもの（${WorkProfiles.TEST_PROFILE_NAME}）でない")
        val serial = serialOf(work.handle)
        val ownSerial = serialOf(Process.myUserHandle())

        // 画面を開いたまま、仕事用にだけ将棋がある状態にする。消すと将棋は端末からなくなるので、APK を控えて後で入れ直す
        val apk = device.shell("pm path --user ${work.id} ${DeviceShell.GAME}").trim().removePrefix("package:")
        device.shell("cp $apk $KEPT_APK")
        removeGameFromPersonal()
        openAndType()
        waitForWorkMatches()

        // 仕事用の学習・非表示設定・起動の記録と、個人用の学習を作る。検索の結果から開いて作らず、アプリを開いたときと同じリクエストを直に送る
        // （仕事用の Activity を前に出さない。理由は workResultsComeBackAfterUnpausing の末尾）
        val workApp = appIn(serial, DeviceShell.GAME)
        val personalApp = appIn(ownSerial, DeviceShell.TRANSIT)
        val selected = LearnedPair(NormalizedText(RECORDED_QUERY), workApp)
        val suppressed = LearnedPair(NormalizedText(SUPPRESSED_QUERY), workApp)
        val personal = LearnedPair(NormalizedText(RECORDED_QUERY), personalApp)
        written += listOf(selected, suppressed, personal)
        val now = System.currentTimeMillis()
        submit(RecordsRequest.Open(LearningDecision(selection = selected, rescues = emptyList()), launched = workApp, at = now))
        submit(RecordsRequest.Suppress(suppressed, now))
        submit(RecordsRequest.Open(LearningDecision(selection = personal, rescues = emptyList()), launched = null, at = now))
        assertTrue(savedRows(serial).toString(), savedRows(serial).all { it > 0 })

        try {
            WorkProfiles.remove(device, work)
            removedFromPersonal = false

            // 画面: 削除のブロードキャストで、開いたままの画面から切り替えと「仕事用アプリに N 件」が消える
            compose.waitUntilDoesNotExist(hasTestTag(PROFILE_SWITCH_TAG), DeviceShell.TIMEOUT_MILLIS)
            compose.waitUntilAtLeastOneExists(hasTestTag(NO_MATCH_TAG), DeviceShell.TIMEOUT_MILLIS)
            compose.onNodeWithTag(WORK_MATCHES_TAG).assertDoesNotExist()

            // 記録: テストからリクエストせず、削除のブロードキャストでの整理を待つ。保存した DB からも旧い番号の行が消え、個人用は残る
            device.waitFor("消した仕事用プロファイルの記録が整理される") {
                val state = context.appContainer.records.state.value
                state.pendingPrune.isEmpty() && state.records?.serials?.contains(serial) == false
            }
            assertEquals(listOf(0, 0, 0), savedRows(serial))
            assertTrue(savedRows(ownSerial)[0] > 0)

            // 索引: アプリ自身の同期で、仕事用のプロファイル別パッケージと一覧状態を落とす
            device.waitFor("消した仕事用プロファイルが索引から落ちる") {
                val snapshot = context.appContainer.index.snapshot.value
                snapshot.packages.keys.none { it.profileSerial == serial } && serial !in snapshot.listings
            }
        } finally {
            // ほかのテスト（data のものを含む）の前提を戻す。仕事用の番号は新しくなる
            if (DeviceShell.GAME !in device.shell("pm list packages --user 0 ${DeviceShell.GAME}")) device.shell("pm install -r $KEPT_APK")
            device.shell("rm -f $KEPT_APK")
            if (WorkProfiles.find(device) == null) WorkProfiles.create(device)
        }
    }

    /** 仕事用プロファイルと、そこに入れた将棋のアプリ。なければ [WorkProfiles.missing] に渡して null。 */
    private fun workWithGame(): WorkProfiles.WorkProfile? {
        val work = WorkProfiles.find(device) ?: return null.also { WorkProfiles.missing("仕事用プロファイルがない") }
        if (DeviceShell.GAME !in device.shell("pm list packages --user ${work.id} ${DeviceShell.GAME}")) {
            return null.also { WorkProfiles.missing("仕事用プロファイルにテスト用のアプリが入っていない") }
        }
        return work
    }

    private fun serialOf(user: UserHandle): Long = context.getSystemService(UserManager::class.java).getSerialNumberForUser(user)

    private fun appIn(
        serial: Long,
        packageName: String,
    ): AppId =
        context.appContainer.index.snapshot.value
            .apps()
            .first { it.id.profileSerial == serial && it.id.packageName == packageName }
            .id

    private fun hasGameIn(serial: Long): Boolean =
        context.appContainer.index.snapshot.value.packages.keys
            .any { it.profileSerial == serial && it.packageName == DeviceShell.GAME }

    private fun waitForListing(
        serial: Long,
        status: ListingStatus,
    ) {
        device.waitFor("仕事用の一覧状態が $status になる") { context.appContainer.index.snapshot.value.listings[serial] == status }
    }

    /**
     * 保存した記録 DB の、シリアル番号 [serial] の行数（学習・非表示設定・起動の記録の順）。
     * 画面に出すスナップショットではなく DB を直に読む（整理のトランザクションが書けたかを見るため）。
     * 記録のアクターは DB に書けてからスナップショットを差し替えるので、スナップショットを待った後に読めば書いた後の行が見える。
     * 整理のきっかけを作らないよう、ここではリクエストを送らない。
     */
    private fun savedRows(serial: Long): List<Int> {
        val file = context.getDatabasePath(RecordsActor.FILE_NAME).path
        return SQLiteDatabase.openDatabase(file, null, SQLiteDatabase.OPEN_READONLY).use { db ->
            listOf(
                "SELECT COUNT(*) FROM learned WHERE profile_serial = ? AND suppressed = 0",
                "SELECT COUNT(*) FROM learned WHERE profile_serial = ? AND suppressed = 1",
                "SELECT COUNT(*) FROM launch_stat WHERE profile_serial = ?",
            ).map { sql ->
                db.rawQuery(sql, arrayOf(serial.toString())).use {
                    it.moveToFirst()
                    it.getInt(0)
                }
            }
        }
    }

    private fun openAndType() {
        scenario = ActivityScenario.launch(SearchActivity::class.java)
        compose.waitUntilAtLeastOneExists(hasTestTag(PROFILE_SWITCH_TAG), DeviceShell.TIMEOUT_MILLIS)
        compose.onNodeWithTag(SEARCH_FIELD_TAG).performTextInput(query)
    }

    private fun removeGameFromPersonal() {
        device.shell("pm uninstall --user 0 ${DeviceShell.GAME}")
        removedFromPersonal = true
    }

    private fun restoreGameToPersonal() {
        if (removedFromPersonal) device.shell("cmd package install-existing --user 0 ${DeviceShell.GAME}")
        removedFromPersonal = false
    }

    private fun waitForWorkMatches() {
        val hint = context.resources.getQuantityString(R.plurals.work_matches, 1, 1)
        compose.waitUntilAtLeastOneExists(hasTestTag(WORK_MATCHES_TAG) and hasText(hint), DeviceShell.TIMEOUT_MILLIS)
    }

    private fun showWorkMatches() {
        waitForWorkMatches()
        compose.onNodeWithTag(WORK_MATCHES_TAG).performClick()
    }

    // 一時停止の操作（requestQuietModeEnabled）は既定のホームアプリか shell にしか許されず、shell の権限を借りる。
    // adoptShellPermissionIdentity は API 29 から。API 28 では一時停止を確かめず、記録して戻る（成功として数えられる）。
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
        const val KEPT_APK = "/data/local/tmp/piu-work-profile-game.apk"
    }
}
