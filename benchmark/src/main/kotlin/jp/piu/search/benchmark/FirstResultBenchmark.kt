// SPDX-License-Identifier: Apache-2.0

package jp.piu.search.benchmark

import androidx.benchmark.macro.BaselineProfileMode
import androidx.benchmark.macro.CompilationMode
import androidx.benchmark.macro.ExperimentalMetricApi
import androidx.benchmark.macro.MacrobenchmarkScope
import androidx.benchmark.macro.StartupMode
import androidx.benchmark.macro.TraceSectionMetric
import androidx.benchmark.macro.junit4.MacrobenchmarkRule
import androidx.test.uiautomator.By
import androidx.test.uiautomator.Until
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.junit.runners.Parameterized

/**
 * 呼び出した直後に検索語を打ってから、その結果が出るまでの時間。[StartupBenchmark] は検索窓に打てるまでを測るので、
 * 打てても索引の準備ができていない間の待ちは、こちらで測る。
 *
 * 指標は、アプリが置く非同期のトレース区間 `PiuFirstResult`（UserMessages.kt の LogTiming）の長さ。
 * 打った時点（検索語を空でなくした）から、その検索語の結果を画面の状態に当てた時点までで、描画は含まない。
 *
 * - [Index.BUILD]: データを消してから開く（新しく入れたときと同じく、索引を全部作る）
 * - [Index.RESTORE]: 保存した索引があり、プロセスがない状態から開く（読み戻してから照合の索引を作る）
 *
 * エミュレータの値で、比べるのは同じエミュレータの前後だけにする。
 */
@OptIn(ExperimentalMetricApi::class)
@RunWith(Parameterized::class)
class FirstResultBenchmark(
    private val index: Index,
) {
    @get:Rule
    val rule = MacrobenchmarkRule()

    /** 開く前の索引の状態。 */
    enum class Index {
        /** 索引がない（アプリのデータを消した）。 */
        BUILD,

        /** 保存した索引がある。 */
        RESTORE,
    }

    private var primed = false

    @Test
    fun firstResult() =
        rule.measureRepeated(
            packageName = APP,
            metrics = listOf(TraceSectionMetric(SECTION, TraceSectionMetric.Mode.First)),
            compilationMode = CompilationMode.Partial(BaselineProfileMode.Require),
            startupMode = StartupMode.COLD,
            iterations = ITERATIONS,
            setupBlock = {
                when (index) {
                    // pm clear はプロセスも止める
                    Index.BUILD -> {
                        device.executeShellCommand("pm clear $APP")
                    }

                    Index.RESTORE -> {
                        if (!primed) {
                            prime()
                            primed = true
                        }
                        killProcess()
                    }
                }
                pressHome()
            },
        ) {
            startActivityAndWait()
            typeAndWait()
        }

    // 索引を作って保存させる。保存は結果を出した後に続くので、少し待ってから止める
    private fun MacrobenchmarkScope.prime() {
        pressHome()
        startActivityAndWait()
        typeAndWait()
        Thread.sleep(SAVE_WAIT_MILLIS)
    }

    // 最初の描画の直後に打つ。UiAutomator で検索窓を探してから打つと、それだけで数百ミリ秒かかり、
    // エミュレータの少ないアプリでは索引の準備が先に終わって待ちが測れない（2026-12 に API 37 で確かめた）。
    // input text はフォーカスのあるウィンドウにキーを送り、検索窓は開くと入力フォーカスを取る
    private fun MacrobenchmarkScope.typeAndWait() {
        device.executeShellCommand("input text $QUERY")
        val shown = device.wait(Until.hasObject(By.res(RESULTS).hasDescendant(By.clickable(true))), TIMEOUT_MILLIS)
        check(shown) { "「$QUERY」の結果が出ない" }
    }

    /** 組み合わせ。 */
    companion object {
        /** 1 つの組み合わせで測る回数。最初の作成は 1 回に数秒かかるので、[StartupBenchmark] より少なくする。 */
        const val ITERATIONS = 10

        /** アプリが置くトレース区間の名前（UserMessages.kt の LogTiming）。 */
        const val SECTION = "PiuFirstResult"

        /** 結果の一覧の testTag（app の SearchScreen.kt）。 */
        const val RESULTS = "results"

        /** 打つ検索語。エミュレータの OS の設定アプリに当たる（英語の端末なら名前、日本語の端末なら別の言語の名前で一致する）。 */
        const val QUERY = "settings"

        const val TIMEOUT_MILLIS = 60_000L
        const val SAVE_WAIT_MILLIS = 5_000L

        /** 索引の状態。 */
        @JvmStatic
        @Parameterized.Parameters(name = "{0}")
        fun parameters(): List<Array<Any>> = Index.entries.map { arrayOf(it) }
    }
}
