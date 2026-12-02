// SPDX-License-Identifier: Apache-2.0

package jp.piu.search

import android.view.View
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assert
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertTextEquals
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.test.ext.junit.runners.AndroidJUnit4
import jp.piu.search.core.search.AppId
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.annotation.Config

/** 結果を待つ間の状態の文（ui.md）。待ちが短ければ出さず、長いときだけ出し、結果が出たら準備ができた文に替える。 */
@RunWith(AndroidJUnit4::class)
@Config(qualifiers = "ja-rJP")
class WaitStatusScreenTest {
    @get:Rule val compose = createComposeRule()

    private val icons =
        object : AppIcons {
            override fun cached(app: AppId): ImageBitmap? = null

            override suspend fun load(app: AppId): ImageBitmap? = null
        }

    private var content by mutableStateOf<SearchContent>(SearchContent.Waiting(WaitReason.BUILDING_INDEX))
    private var query by mutableStateOf("のり換え")
    private var showingAllApps by mutableStateOf(false)
    private lateinit var composeView: View

    private val results = SearchContent.Results(listOf(ResultRow(AppId("com.example.transit", "Main", 0), "乗換テスト")))

    private fun show() {
        compose.mainClock.autoAdvance = false
        compose.setContent {
            composeView = LocalView.current
            PiuTheme { SearchScreen(query, {}, content, icons, {}, {}, autoFocus = false, showingAllApps = showingAllApps) }
        }
        compose.waitForIdle()
    }

    private fun advance(millis: Long) {
        compose.mainClock.advanceTimeBy(millis)
        compose.waitForIdle()
    }

    // 状態を変えた後に、描き直し・効果の起動・効果が変えた状態の描き直しを進める。自動で時計を進めないので、フレームを 1 枚ずつ進める
    private fun frames() {
        repeat(FRAMES) {
            compose.mainClock.advanceTimeByFrame()
            compose.waitForIdle()
        }
    }

    @Test
    fun aShortWaitShowsNothing() {
        show()
        advance(WAIT_STATUS_DELAY_MILLIS - 200)
        assertStatus("")
        compose.runOnIdle { content = results }
        frames()
        assertStatus("")
        advance(READY_STATUS_MILLIS)
        assertStatus("")
        compose.onNodeWithText("乗換テスト").assertIsDisplayed()
    }

    @Test
    fun aLongWaitShowsTheStatusThenTheReadyText() {
        show()
        advance(WAIT_STATUS_DELAY_MILLIS + 100)
        compose.onNodeWithText("アプリの一覧を準備しています。初回は数秒かかります").assertIsDisplayed()
        // 待つものが替わっても、待ちは続いているので文だけ替える
        compose.runOnIdle { content = SearchContent.Waiting(WaitReason.LOADING_INDEX) }
        frames()
        compose.onNodeWithText("アプリの一覧を読み込んでいます…").assertIsDisplayed()

        compose.runOnIdle { content = results }
        frames()
        compose.onNodeWithText("検索の準備ができました").assertIsDisplayed()
        compose.onNodeWithText("乗換テスト").assertIsDisplayed()
        advance(READY_STATUS_MILLIS + 100)
        assertStatus("")
    }

    @Test
    fun theSameLiveRegionIsVisibleToAndroidBeforeDuringAndAfterTheWait() {
        show()
        val id = assertStatus("")
        advance(WAIT_STATUS_DELAY_MILLIS + 100)
        assertEquals(id, assertStatus("アプリの一覧を準備しています。初回は数秒かかります"))
        compose.runOnIdle { content = results }
        frames()
        assertEquals(id, assertStatus("検索の準備ができました"))
        advance(READY_STATUS_MILLIS + 100)
        assertEquals(id, assertStatus(""))
    }

    @Test
    fun aFailureClearsTheStatusWithoutTheReadyText() {
        show()
        advance(WAIT_STATUS_DELAY_MILLIS + 100)
        compose.onNodeWithTag(WAIT_STATUS_TAG).assertIsDisplayed()
        // 作れなかったことは索引に関する通知が出すので、ここでは何も出さない
        compose.runOnIdle { content = SearchContent.IndexUnavailable }
        frames()
        assertStatus("")
    }

    @Test
    fun buildingTheIndexCompletesWhenSuggestionsAppear() {
        query = ""
        show()
        advance(WAIT_STATUS_DELAY_MILLIS + 100)
        compose.runOnIdle { content = SearchContent.Suggestions(emptyList(), emptyList()) }
        frames()
        assertStatus("検索の準備ができました")
    }

    @Test
    fun buildingTheIndexCompletesWhenAllAppsAppear() {
        showingAllApps = true
        show()
        advance(WAIT_STATUS_DELAY_MILLIS + 100)
        compose.runOnIdle { content = SearchContent.AllApps(emptyList(), emptyList()) }
        frames()
        assertStatus("検索の準備ができました")
    }

    @Test
    fun completingTheReadingShowsReadyForTheSameQuery() {
        showReadingWait()
        compose.runOnIdle { content = SearchContent.NoMatch() }
        frames()
        assertStatus("検索の準備ができました")
    }

    @Test
    fun clearingTheQueryWhileWaitingForReadingClearsTheStatus() {
        showReadingWait()
        compose.runOnIdle {
            query = ""
            content = SearchContent.Suggestions(emptyList(), emptyList())
        }
        frames()
        compose.onNodeWithText("検索の準備ができました").assertDoesNotExist()
        assertStatus("")
    }

    @Test
    fun switchingToAllAppsWhileWaitingForReadingClearsTheStatus() {
        showReadingWait()
        compose.runOnIdle {
            showingAllApps = true
            content = SearchContent.AllApps(emptyList(), emptyList())
        }
        frames()
        compose.onNodeWithText("検索の準備ができました").assertDoesNotExist()
        assertStatus("")
    }

    @Test
    fun showingResultsForADifferentQueryClearsTheReadingStatus() {
        showReadingWait()
        compose.runOnIdle {
            query = "のりかえ"
            content = results
        }
        frames()
        compose.onNodeWithText("検索の準備ができました").assertDoesNotExist()
        assertStatus("")
    }

    private fun showReadingWait() {
        content = SearchContent.Waiting(WaitReason.READING)
        show()
        advance(WAIT_STATUS_DELAY_MILLIS + 100)
        compose.onNodeWithTag(WAIT_STATUS_TAG).assertIsDisplayed()
    }

    private fun assertStatus(text: String): Int {
        val node =
            compose
                .onNodeWithTag(WAIT_STATUS_TAG)
                .assert(liveRegion)
                .assertTextEquals(text)
                .fetchSemanticsNode()
        // Compose のテスト用ツリーに加え、TalkBack が読む Android のノードにも同じ文があることを確かめる
        compose.runOnIdle {
            val info = composeView.accessibilityNodeProvider?.createAccessibilityNodeInfo(node.id)
            assertNotNull(info)
            assertTrue(info!!.isVisibleToUser)
            assertEquals(View.ACCESSIBILITY_LIVE_REGION_POLITE, info.liveRegion)
            assertEquals(text, info.text.toString())
        }
        return node.id
    }

    private companion object {
        const val FRAMES = 3
    }

    private val liveRegion = SemanticsMatcher.expectValue(SemanticsProperties.LiveRegion, LiveRegionMode.Polite)
}
