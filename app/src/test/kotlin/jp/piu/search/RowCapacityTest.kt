// SPDX-License-Identifier: Apache-2.0

package jp.piu.search

import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import androidx.test.ext.junit.runners.AndroidJUnit4
import jp.piu.search.core.search.AppId
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

// 学習の「見えていた」上位の件数に使う、画面に収まる行の数（learning.md の「用語の定義」）。
// 最小の行の高さで割ると、大きな文字で名前が折り返したときに多く見積もる（0.3.0 まで）。描いた行で数えることを確かめる
// 文字の大きさを本物の描画で測るため、NATIVE の描画にする
@RunWith(AndroidJUnit4::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(qualifiers = "ja-rJP-w360dp-h640dp-xhdpi")
class RowCapacityTest {
    @get:Rule
    val compose = createComposeRule()

    @Test
    fun capacityCountsTheRowsThatFitEvenWhenLargeTextWraps() {
        var fontScale by mutableFloatStateOf(1f)
        var onTop by mutableStateOf(false)
        var reported = -1
        compose.setContent {
            val density = LocalDensity.current
            CompositionLocalProvider(LocalDensity provides Density(density.density, fontScale)) {
                PiuTheme {
                    SearchScreen(
                        query = "あぷり",
                        onQueryChange = {},
                        content = SearchContent.Results(ROWS),
                        icons = NoIcons,
                        onOpen = {},
                        onSearchAction = {},
                        autoFocus = false,
                        searchBarOnTop = onTop,
                        onRowCapacity = { reported = it },
                    )
                }
            }
        }
        for (top in listOf(false, true)) {
            for (scale in listOf(1f, 2f)) {
                onTop = top
                fontScale = scale
                compose.waitForIdle()
                val what = "文字の大きさ ${scale * 100}%・検索窓を上に $top"
                val list = compose.onNodeWithTag(RESULTS_TAG).getUnclippedBoundsInRoot()
                val fitting =
                    compose
                        .onAllNodes(hasClickAction() and hasAnyAncestor(hasTestTag(RESULTS_TAG)))
                        .let { nodes -> (0 until nodes.fetchSemanticsNodes().size).map { nodes[it].getUnclippedBoundsInRoot() } }
                        .count { it.top >= list.top && it.bottom <= list.bottom }
                assertEquals(what, fitting, reported)
                if (scale == 2f) {
                    // 最小の行の高さ（56 dp）で割った数より少ない（名前が 2 行に折り返している）
                    val byMinimumHeight = ((list.bottom - list.top) / 56.dp).toInt()
                    assertTrue("$what: $reported < $byMinimumHeight", reported < byMinimumHeight)
                }
            }
        }
    }

    private object NoIcons : AppIcons {
        override fun cached(app: AppId): ImageBitmap? = null

        override suspend fun load(app: AppId): ImageBitmap? = null
    }

    private companion object {
        val ROWS =
            (1..30).map { i ->
                ResultRow(AppId("io.example.app$i", "Main", 0), "とても長い名前の試験用のアプリケーション その $i")
            }
    }
}
