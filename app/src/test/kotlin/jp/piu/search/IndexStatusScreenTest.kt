// SPDX-License-Identifier: Apache-2.0

package jp.piu.search

import android.content.ClipboardManager
import android.content.Context
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.SemanticsNodeInteraction
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.junit4.v2.createEmptyComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.test.core.app.ActivityScenario
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import jp.piu.search.IndexStatusFixtures.MIXED_APPS
import jp.piu.search.IndexStatusFixtures.MIXED_ISSUES
import jp.piu.search.IndexStatusFixtures.NOT_FOUND
import jp.piu.search.IndexStatusFixtures.PERSONAL
import jp.piu.search.IndexStatusFixtures.WORK
import jp.piu.search.IndexStatusFixtures.issue
import jp.piu.search.IndexStatusFixtures.snapshot
import jp.piu.search.IndexStatusFixtures.writer
import jp.piu.search.core.state.ListingStatus.COMPLETE
import jp.piu.search.core.state.ListingStatus.FAILED
import jp.piu.search.core.state.ListingStatus.UNAVAILABLE
import jp.piu.search.core.state.Stage
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowToast

// 「索引の状態」の画面（ui.md の「索引の状態」）。中身の作り方は IndexStatusTest、文の書式は IndexReportTest
@RunWith(AndroidJUnit4::class)
@Config(qualifiers = "ja-rJP")
class IndexStatusScreenTest {
    @get:Rule val compose = createComposeRule()

    @Test
    fun eachLastSyncIsDescribedAsDesigned() {
        val personal = mapOf(PERSONAL to COMPLETE)
        val cases =
            listOf(
                IndexStatus.of(
                    snapshot(MIXED_APPS, listings = personal),
                    writer(syncFailure = "java.lang.IllegalStateException"),
                    PERSONAL,
                ) to
                    "最後の更新: 更新できませんでした",
                IndexStatus.of(snapshot(MIXED_APPS, listings = mapOf(PERSONAL to COMPLETE, WORK to FAILED)), writer(), PERSONAL) to
                    "最後の更新: 一部を更新できませんでした",
                IndexStatus.of(snapshot(MIXED_APPS, listings = personal), writer(genreFailure = "java.lang.SecurityException"), PERSONAL) to
                    "最後の更新: 一部を更新できませんでした",
                IndexStatus.of(
                    snapshot(MIXED_APPS, listOf(issue("com.example.maps", Stage.LABEL, NOT_FOUND)), personal),
                    writer(),
                    PERSONAL,
                ) to "最後の更新: 更新できました（一部の情報を読めていません）",
                IndexStatus.of(snapshot(MIXED_APPS, listings = mapOf(PERSONAL to COMPLETE, WORK to UNAVAILABLE)), writer(), PERSONAL) to
                    "最後の更新: 更新できました",
                IndexStatus.of(snapshot(MIXED_APPS, listings = personal), writer(), PERSONAL) to "最後の更新: 更新できました",
                IndexStatus.of(snapshot(MIXED_APPS, listings = personal), writer(synced = false), PERSONAL) to "最後の更新: まだ更新していません",
            )
        var status by mutableStateOf(IndexStatus())
        compose.setContent { PiuTheme { IndexStatusScreen(status, "2026/11/15 10:23", null, IndexStatusActions()) } }
        for ((next, text) in cases) {
            compose.runOnIdle { status = next }
            compose.onNodeWithText(text).assertExists()
        }
    }

    @Test
    fun aFailedSaveIsShownUntilTheNextSaveButNotWhileSaving() {
        val text = "最新の一覧を保存できませんでした。検索には使っています。次の更新で保存し直します"
        val personal = mapOf(PERSONAL to COMPLETE)
        var status by mutableStateOf(IndexStatus())
        compose.setContent { PiuTheme { IndexStatusScreen(status, "2026/11/15 10:23", null, IndexStatusActions()) } }
        val failed = writer(lastSavedAt = 1L, unsaved = true, saveFailure = "android.database.sqlite.SQLiteFullException")
        compose.runOnIdle { status = IndexStatus.of(snapshot(MIXED_APPS, listings = personal), failed, PERSONAL) }
        compose.onNodeWithText(text).assertExists()
        // 同期は終わっているので「更新できました」のままだが、保存できていないことを並べて出す
        compose.onNodeWithText("最後の更新: 更新できました").assertExists()
        compose.runOnIdle {
            status =
                IndexStatus.of(snapshot(MIXED_APPS, listings = personal), writer(lastSavedAt = 1L, unsaved = true), PERSONAL)
        }
        compose.onNodeWithText(text).assertDoesNotExist()
        compose.runOnIdle { status = IndexStatus.of(snapshot(MIXED_APPS, listings = personal), writer(lastSavedAt = 2L), PERSONAL) }
        compose.onNodeWithText(text).assertDoesNotExist()
    }

    @Test
    fun profilesAndGenresAreListed() {
        show(
            IndexStatus.of(
                snapshot(MIXED_APPS, listings = mapOf(PERSONAL to COMPLETE, WORK to UNAVAILABLE)),
                writer(genreFailure = "java.lang.SecurityException", lastSavedAt = 1L),
                PERSONAL,
            ),
        )
        compose.onNodeWithText("個人用: 4 個のアプリ").assertExists()
        compose.onNodeWithText("仕事用: 1 個のアプリ").assertExists()
        compose.onNodeWithText("個人用: 読めました").assertExists()
        compose.onNodeWithText("仕事用: 一時停止中").assertExists()
        compose.onNodeWithText("判定できませんでした（前のジャンルで検索しています）").assertExists()
        compose.onNodeWithText("うちアーカイブ済み: なし").assertExists()
        compose.onNodeWithText("最後に更新した時刻: 2026/11/15 10:23").assertExists()
    }

    @Test
    fun zeroCountsAreStillShown() {
        show(
            IndexStatus.of(snapshot(MIXED_APPS, listings = mapOf(PERSONAL to COMPLETE), archived = 2), writer(), PERSONAL),
            savedAt = null,
        )
        compose.onNodeWithText("Piu Search の不具合の疑い: なし").assertExists()
        compose.onNodeWithText("一時的に読めないもの: なし").assertExists()
        compose.onNodeWithText("読めないまま使っているもの: なし").assertExists()
        compose.onNodeWithText("判定できました").assertExists()
        // アーカイブ済みは件数だけ
        compose.onNodeWithText("うちアーカイブ済み 2 個").assertExists()
        compose.onNodeWithText("最後に更新した時刻: まだ更新していません").assertExists()
        compose.onAllNodesWithTag(INDEX_ISSUE_ROW_TAG).assertCountEquals(0)
    }

    @Test
    fun issueRowsAreOrderedAndWordedFromTheCauseAndRetryMark() {
        show(IndexStatus.of(snapshot(MIXED_APPS, MIXED_ISSUES, mapOf(PERSONAL to COMPLETE)), writer(lastSavedAt = 1L), PERSONAL))
        compose.onNodeWithText("Piu Search の不具合の疑い: 1 件").assertExists()
        compose.onNodeWithText("一時的に読めないもの: 2 件（うち次の更新で読み直す 1 件）").assertExists()
        compose.onNodeWithText("読めないまま使っているもの: 1 件").assertExists()
        val rows = compose.onAllNodesWithTag(INDEX_ISSUE_ROW_TAG)
        rows.assertCountEquals(4)
        // 1 行は 1 つの項目として、名前・パッケージ名・中身・理由の順に読まれる
        assertEquals(
            listOf(
                "仕事の予定・仕事用",
                "com.example.work",
                "検索の語の作成・Piu Search の不具合の疑い。前の情報で検索しています。新しく入れたアプリなら、名前の文字どおりでだけ出ます",
                "理由: java.lang.IllegalArgumentException・初めて読めなかった日: 2026-11-14",
            ),
            texts(rows[0]),
        )
        assertEquals("提供元（署名）・一時的に読めないもの・次の更新で読み直します。提供元の名前では出ません", texts(rows[1])[2])
        assertEquals("アプリの情報・一時的に読めないもの・読み直しても読めませんでした。前の情報で検索しています。新しく入れたアプリなら、名前でだけ出ます", texts(rows[2])[2])
        assertEquals("別の言語の名前・読めないまま使っているもの。その言語の名前では出ません", texts(rows[3])[2])
        assertEquals("地図", texts(rows[3])[0])
    }

    @Test
    fun reportDialogShowsExactlyWhatIsCopied() {
        var copied: String? = null
        var closed = false
        val report = "Piu Search index status\napp: 0.2.0 (5)"
        compose.setContent {
            PiuTheme {
                IndexStatusScreen(
                    IndexStatus(),
                    null,
                    report,
                    IndexStatusActions(onCopyReport = { copied = it }, onCloseReport = {
                        closed =
                            true
                    }),
                )
            }
        }
        compose
            .onNodeWithText(
                "アプリのパッケージ名と、端末の製造元・機種・OS の版が入ります。仕事用のアプリのパッケージ名からは、勤め先が分かることがあります。" +
                    "Piu Search はこれを送信しません。貼る前に確かめ、出したくない行は消してください",
            ).assertExists()
        assertEquals(listOf(report), texts(compose.onNodeWithTag(INDEX_REPORT_TEXT_TAG)))
        compose.onNodeWithTag(INDEX_REPORT_COPY_TAG).performClick()
        compose.runOnIdle { assertEquals(report, copied) }
        compose.onNodeWithTag(INDEX_REPORT_CLOSE_TAG).performClick()
        compose.runOnIdle { assertEquals(true, closed) }
    }

    @Test
    fun buttonsCallTheirActions() {
        var shown = 0
        var issues = 0
        compose.setContent {
            PiuTheme {
                IndexStatusScreen(
                    IndexStatus(),
                    null,
                    null,
                    IndexStatusActions(onShowReport = { shown++ }, onOpenIssues = { issues++ }),
                )
            }
        }
        compose.onNodeWithTag(INDEX_STATUS_REPORT_TAG).performScrollTo().performClick()
        compose.onNodeWithTag(INDEX_STATUS_ISSUES_TAG).performScrollTo().performClick()
        compose.onNodeWithText("報告する前に、同じ報告がないか確かめてください").assertExists()
        compose.runOnIdle {
            assertEquals(1, shown)
            assertEquals(1, issues)
        }
    }

    private fun show(
        status: IndexStatus,
        savedAt: String? = "2026/11/15 10:23",
    ) {
        compose.setContent { PiuTheme { IndexStatusScreen(status, savedAt, null, IndexStatusActions()) } }
    }

    private fun texts(node: SemanticsNodeInteraction): List<String> =
        node
            .fetchSemanticsNode()
            .config
            .getOrElse(SemanticsProperties.Text) { emptyList() }
            .map { it.text }
}

// 「索引の状態」の Activity: 報告用の文をコピーしたときの知らせと、クリップボードの中身
@RunWith(AndroidJUnit4::class)
@Config(qualifiers = "ja-rJP")
class IndexStatusActivityTest {
    @get:Rule val compose = createEmptyComposeRule()

    private val context: Context = ApplicationProvider.getApplicationContext()

    @Test
    @Config(sdk = [28, 37])
    fun copyPutsTheShownTextOnTheClipboardAndToastsOnlyBeforeAndroid13() {
        ActivityScenario.launch(IndexStatusActivity::class.java).use {
            compose.onNodeWithTag(INDEX_STATUS_REPORT_TAG).performScrollTo().performClick()
            compose.waitUntil(TIMEOUT_MILLIS) { compose.onAllNodesWithTag(INDEX_REPORT_TEXT_TAG).fetchSemanticsNodes().isNotEmpty() }
            val shown =
                compose
                    .onNodeWithTag(INDEX_REPORT_TEXT_TAG)
                    .fetchSemanticsNode()
                    .config[SemanticsProperties.Text]
                    .single()
                    .text
            compose.onNodeWithTag(INDEX_REPORT_COPY_TAG).performClick()
            compose.waitForIdle()
            val clip = context.getSystemService(ClipboardManager::class.java).primaryClip
            assertEquals(shown, clip?.getItemAt(0)?.text?.toString())
            assertEquals("Piu Search index status", shown.lines().first())
            if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.TIRAMISU) {
                assertNull("OS が知らせるので自分では出さない", ShadowToast.getTextOfLatestToast())
            } else {
                assertEquals("コピーしました", ShadowToast.getTextOfLatestToast())
            }
        }
    }

    private companion object {
        const val TIMEOUT_MILLIS = 10_000L
    }
}
