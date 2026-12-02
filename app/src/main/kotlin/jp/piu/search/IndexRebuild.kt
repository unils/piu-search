// SPDX-License-Identifier: Apache-2.0

package jp.piu.search

import android.app.job.JobInfo
import android.app.job.JobParameters
import android.app.job.JobScheduler
import android.app.job.JobService
import android.content.BroadcastReceiver
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.os.Build
import android.util.Log
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch

/**
 * このアプリの更新の通知（`ACTION_MY_PACKAGE_REPLACED`。OS が更新の後に、更新したアプリにだけ送る）を受け、
 * 索引の同期を [IndexRebuildJob] に登録する。キーの作り方が変わる版では最初の同期が全件の作り直しになるので、利用者が開く前に始める。
 *
 * `BroadcastReceiver` の持ち時間（約 10 秒）の中では同期しない。登録するだけにする。
 */
class PackageReplacedReceiver : BroadcastReceiver() {
    override fun onReceive(
        context: Context,
        intent: Intent,
    ) {
        // 守られたブロードキャスト（OS だけが送れる）を受ける BroadcastReceiver は、action を確かめる（lint の UnsafeProtectedBroadcastReceiver）
        if (intent.action != Intent.ACTION_MY_PACKAGE_REPLACED) return
        IndexRebuildJob.schedule(context)
    }
}

/**
 * 更新の後の索引の同期。索引のアクターに同期をリクエストし、スナップショットを公開して保存を試したら終える。
 *
 * 止められたら（[onStopJob]）待つのをやめ、登録し直さない。アクターの同期は続くことがあり、
 * 終わらずにプロセスが終わっても、次に開いたときの同期が、保存できたスナップショットから続きを読む。
 */
class IndexRebuildJob : JobService() {
    private var running: Job? = null

    override fun onStartJob(params: JobParameters): Boolean {
        val container = appContainer
        running =
            container.appScope.launch {
                // join はリクエストの取り消し（アクターが止まった）では例外を投げない。このジョブが止められたときだけ抜け、jobFinished を呼ばない
                container.indexPort.requestSync().join()
                running = null
                jobFinished(params, false)
            }
        return true
    }

    override fun onStopJob(params: JobParameters): Boolean {
        running?.cancel()
        running = null
        return false
    }

    /** 登録方法。 */
    companion object {
        /** ジョブの番号。決まった 1 つにし、何度登録しても待つジョブを 1 つにする（同じ番号で登録し直すと前のものを置き換える）。 */
        const val JOB_ID: Int = 1

        private const val TAG = "PiuUpdate"

        /**
         * 同期のジョブを登録する。Android 12 以上では優先ジョブ（expedited）にする。通常ジョブは、OS がシステムリソースの都合で後へずらしうるため。
         * 優先ジョブの実行時間割り当てを使い切って断られたら、通常ジョブで登録し直す。
         */
        fun schedule(context: Context) {
            val scheduler = context.getSystemService(JobScheduler::class.java)
            val service = ComponentName(context, IndexRebuildJob::class.java)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                val expedited = JobInfo.Builder(JOB_ID, service).setExpedited(true).build()
                if (scheduler.schedule(expedited) == JobScheduler.RESULT_SUCCESS) {
                    Log.i(TAG, "更新の後の同期を登録した: expedited=true")
                    return
                }
            }
            val builder = JobInfo.Builder(JOB_ID, service)
            // Android 9 は条件のないジョブを作れない（build が例外を投げる）。待ち時間 0 を条件にする
            if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) builder.setMinimumLatency(0)
            val result = scheduler.schedule(builder.build())
            Log.i(TAG, "更新の後の同期を登録した: expedited=false ok=${result == JobScheduler.RESULT_SUCCESS}")
        }
    }
}
