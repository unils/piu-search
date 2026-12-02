// SPDX-License-Identifier: Apache-2.0

package jp.piu.search.benchmark

import android.os.SystemClock
import androidx.benchmark.macro.BaselineProfileMode
import androidx.benchmark.macro.CompilationMode
import androidx.benchmark.macro.ExperimentalMetricApi
import androidx.benchmark.macro.MacrobenchmarkScope
import androidx.benchmark.macro.StartupMode
import androidx.benchmark.macro.TraceSectionMetric
import androidx.benchmark.macro.junit4.MacrobenchmarkRule
import androidx.test.uiautomator.By
import androidx.test.uiautomator.Configurator
import androidx.test.uiautomator.Until
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.junit.runners.Parameterized
import java.util.regex.Pattern

/**
 * 呼び出した直後に検索語を入力してから、その結果が出るまでの時間。[StartupBenchmark] は検索窓に打てるまでを測るので、
 * 打てても索引の準備ができていない間の待ちは、こちらで測る。
 *
 * 指標は、アプリが置く非同期のトレース区間 `PiuFirstResult`（UserMessages.kt の LogTiming）の長さ。
 * 検索語全体を一度に入力し、アプリが入力を受け取ってから、その検索語の結果を画面の状態に当てるまでを測る。
 * 描画は区間に含めず、設定アプリの行が画面に出たことは別に確かめる。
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
                    Index.BUILD -> {
                        clearData()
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

    private fun MacrobenchmarkScope.clearData() {
        // 消去に失敗したまま進むと、読み戻しを初回作成として測ってしまう
        val result = device.executeShellCommand("pm clear $APP").trim()
        check(result == "Success") { "アプリのデータを消せない: $result" }
    }

    // 保存は結果の公開より後なので、この起動で保存したことを確認してからプロセスを止める
    private fun MacrobenchmarkScope.prime() {
        clearData()
        pressHome()
        startActivityAndWait()
        typeAndWait()
        val pid = device.executeShellCommand("pidof $APP").trim().toInt()
        val deadline = SystemClock.uptimeMillis() + TIMEOUT_MILLIS
        while (!device.executeShellCommand("logcat -d --pid=$pid -s PiuIndexSync:I").contains("索引を保存した")) {
            check(SystemClock.uptimeMillis() < deadline) { "索引の保存を確認できない" }
            SystemClock.sleep(SAVE_POLL_MILLIS)
        }
    }

    private fun MacrobenchmarkScope.typeAndWait() {
        val configurator = Configurator.getInstance()
        val idleTimeout = configurator.waitForIdleTimeout
        // 起動後の画面が落ち着くのを待つと、その間に索引の準備が終わりうる
        configurator.setWaitForIdleTimeout(0)
        try {
            val field = checkNotNull(device.wait(Until.findObject(By.res(SEARCH_FIELD)), TIMEOUT_MILLIS)) { "検索窓が出ない" }
            // キーを 1 字ずつ送ると、途中の検索語の結果でトレース区間が閉じてしまう
            field.text = QUERY
        } finally {
            configurator.setWaitForIdleTimeout(idleTimeout)
        }
        check(device.wait(Until.hasObject(By.res(SEARCH_FIELD).text(QUERY)), TIMEOUT_MILLIS)) { "「$QUERY」を入力できない" }
        val shown =
            device.wait(
                Until.hasObject(By.res(RESULTS).hasDescendant(By.text(SETTINGS_LABEL))),
                TIMEOUT_MILLIS,
            )
        check(shown) { "「$QUERY」の結果に設定アプリが出ない" }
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

        private const val SEARCH_FIELD = "search_field"
        private val SETTINGS_LABEL = Pattern.compile("Settings|設定")

        /** 初回の索引作成と結果の表示を待つ上限（ミリ秒）。 */
        const val TIMEOUT_MILLIS = 60_000L
        private const val SAVE_POLL_MILLIS = 200L

        /** 索引の状態。 */
        @JvmStatic
        @Parameterized.Parameters(name = "{0}")
        fun parameters(): List<Array<Any>> = Index.entries.map { arrayOf(it) }
    }
}
