// SPDX-License-Identifier: Apache-2.0

package jp.piu.search

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assert
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.hasAnyDescendant
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.test.ext.junit.runners.AndroidJUnit4
import jp.piu.search.core.search.AppId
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

    private val results = SearchContent.Results(listOf(ResultRow(AppId("com.example.transit", "Main", 0), "乗換テスト")))

    private fun show() {
        compose.mainClock.autoAdvance = false
        compose.setContent { PiuTheme { SearchScreen("のりかえ", {}, content, icons, {}, {}, autoFocus = false) } }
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
        compose.onNodeWithTag(WAIT_STATUS_TAG).assertDoesNotExist()
        compose.runOnIdle { content = results }
        frames()
        compose.onNodeWithTag(WAIT_STATUS_TAG).assertDoesNotExist()
        advance(READY_STATUS_MILLIS)
        compose.onNodeWithTag(WAIT_STATUS_TAG).assertDoesNotExist()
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
        compose.onNodeWithTag(WAIT_STATUS_TAG).assertDoesNotExist()
    }

    @Test
    fun theStatusIsInALiveRegion() {
        show()
        advance(WAIT_STATUS_DELAY_MILLIS + 100)
        // 文を入れる箱がライブリージョンなので、文が出る・替わると TalkBack が読み上げる
        compose
            .onNode(hasAnyDescendant(hasTestTag(WAIT_STATUS_TAG)) and liveRegion)
            .assertIsDisplayed()
            .assert(liveRegion)
    }

    @Test
    fun aFailureClearsTheStatusWithoutTheReadyText() {
        show()
        advance(WAIT_STATUS_DELAY_MILLIS + 100)
        compose.onNodeWithTag(WAIT_STATUS_TAG).assertIsDisplayed()
        // 作れなかったことは索引に関する通知が出すので、ここでは何も出さない
        compose.runOnIdle { content = SearchContent.IndexUnavailable }
        frames()
        compose.onNodeWithTag(WAIT_STATUS_TAG).assertDoesNotExist()
    }

    private companion object {
        const val FRAMES = 3
    }

    private val liveRegion = SemanticsMatcher.expectValue(SemanticsProperties.LiveRegion, LiveRegionMode.Polite)
}
