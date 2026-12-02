// SPDX-License-Identifier: Apache-2.0

package jp.piu.search

import android.content.Context
import android.os.Build
import android.os.Process
import android.os.SystemClock
import android.os.Trace
import android.util.Log
import android.widget.Toast
import androidx.core.content.ContextCompat
import jp.piu.search.core.state.RecordsFailure

/** 画面が閉じても出す短い通知（Toast）。 */
sealed interface UserMessage {
    /**
     * 記録の読み込みか保存に失敗した（検索画面での非表示設定・削除・取り消し・開いたときの読み込みと期限切れデータの自動削除）。
     *
     * @property failure 理由
     */
    data class RecordsFailed(
        val failure: RecordsFailure,
    ) : UserMessage

    /**
     * OS がアプリを開かなかった。
     *
     * @property label アプリの表示名
     */
    data class LaunchFailed(
        val label: String,
    ) : UserMessage

    /**
     * アプリ情報を開けなかった。
     *
     * @property label アプリの表示名
     */
    data class AppInfoFailed(
        val label: String,
    ) : UserMessage

    /**
     * 自動学習（R2）で覚えた（開いたアプリの上に出す）。
     *
     * @property query 検索語
     * @property label アプリの表示名
     */
    data class RescueLearned(
        val query: String,
        val label: String,
    ) : UserMessage
}

/** 通知を出す口。テストでは偽物を渡す。 */
fun interface UserMessages {
    /** [message] を出す。どのスレッドから呼んでもよい。 */
    fun show(message: UserMessage)
}

/** アプリの [Context] で Toast を出す。画面（Activity）を握らないので、画面を閉じた後に終わった操作の通知も出せる。 */
class ToastMessages(
    context: Context,
) : UserMessages {
    private val context = context.applicationContext

    override fun show(message: UserMessage) {
        ContextCompat.getMainExecutor(context).execute {
            val (text, length) =
                when (message) {
                    is UserMessage.RecordsFailed -> {
                        val id =
                            when (message.failure) {
                                RecordsFailure.NOT_LOADED -> R.string.search_record_load_failed
                                RecordsFailure.WRITE_FAILED -> R.string.search_record_failed
                            }
                        context.getString(id) to Toast.LENGTH_SHORT
                    }

                    is UserMessage.LaunchFailed -> {
                        context.getString(R.string.launch_failed, message.label) to Toast.LENGTH_SHORT
                    }

                    is UserMessage.AppInfoFailed -> {
                        context.getString(R.string.app_info_failed, message.label) to Toast.LENGTH_SHORT
                    }

                    is UserMessage.RescueLearned -> {
                        context.getString(R.string.rescue_learned, message.query, message.label) to Toast.LENGTH_LONG
                    }
                }
            Toast.makeText(context, text, length).show()
        }
    }
}

/**
 * 計測ログを logcat（タグ `PiuTiming`、情報の水準）に出す。識別子は出さず、時間だけを残す。時刻はすべて `SystemClock.uptimeMillis()`。
 *
 * - `searchReady ms=<整数>`: プロセスの開始（`Process.getStartUptimeMillis()`）から、このプロセスで初めて空でない索引を検索の画面の状態に当てたときまで。
 *   プロセスに 1 回だけ出す
 * - `launchRequested ms=<整数> recorded=<true|false>`: 行を押して起動を受け付けたときから、`LauncherApps.startMainActivity` を呼ぶ直前まで。
 *   recorded は記録の保存を待ったか（一時停止中の仕事用アプリへの要求では待たない）
 * - `firstResult ms=<整数>`: このプロセスで初めて検索語を打ったときから、その検索語の結果（一致する行か「見つかりません」）を画面の状態に当てたときまで。
 *   索引の読み戻しや最初の作成を待った分を含む。プロセスに 1 回だけ出す。同じ区間を、非同期のトレース区間 `PiuFirstResult` にも置く
 *   （起動の計測（`:benchmark` の FirstResultBenchmark）が読む。非同期の区間は Android 10 以上だけ）
 *
 * 索引の同期の時間は、data の索引のアクターが `PiuIndexSync` に出す。
 */
class LogTiming : SearchTiming {
    @Volatile private var readyLogged = false

    // 以下はメインスレッドだけで読み書きする。typedAt は打った時刻で、まだ打っていなければ 0
    private var typedAt = 0L
    private var firstResultLogged = false

    override fun now(): Long = SystemClock.uptimeMillis()

    override fun searchReady() {
        if (readyLogged) return
        readyLogged = true
        Log.i(TAG, "searchReady ms=${now() - Process.getStartUptimeMillis()}")
    }

    override fun queryTyped() {
        if (typedAt != 0L || firstResultLogged) return
        typedAt = now()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) Trace.beginAsyncSection(FIRST_RESULT_SECTION, 0)
    }

    override fun firstResultShown() {
        if (typedAt == 0L || firstResultLogged) return
        firstResultLogged = true
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) Trace.endAsyncSection(FIRST_RESULT_SECTION, 0)
        Log.i(TAG, "firstResult ms=${now() - typedAt}")
    }

    override fun launchRequested(
        acceptedAt: Long,
        recorded: Boolean,
    ) {
        Log.i(TAG, "launchRequested ms=${now() - acceptedAt} recorded=$recorded")
    }

    private companion object {
        const val TAG = "PiuTiming"

        // 打ってから結果までは複数のコールバックにまたがり、同期の区間（beginSection）では入れ子にできないので、非同期の区間にする
        const val FIRST_RESULT_SECTION = "PiuFirstResult"
    }
}
