// SPDX-License-Identifier: Apache-2.0

package jp.piu.search.data.index

import android.content.Context
import android.os.UserHandle
import android.util.Log
import jp.piu.search.core.reading.ReadingAnalyzer
import jp.piu.search.core.state.Environment
import jp.piu.search.core.state.GenreResult
import jp.piu.search.core.state.IndexRules
import jp.piu.search.core.state.IndexSnapshot
import jp.piu.search.core.state.Notice
import jp.piu.search.core.state.PackageKey
import jp.piu.search.data.MaterialCauses
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import java.time.Instant
import java.time.ZoneOffset
import kotlin.coroutines.CoroutineContext

/**
 * 索引のアクターの状態。索引のスナップショット（[IndexActor.snapshot]）とは別に流す。
 *
 * @property loaded 保存した索引の読み戻しを終えた（読めなかった場合を含む）
 * @property loadFailure 読み戻しの失敗の理由。空から全件を作り直す
 * @property running 同期の途中
 * @property syncFailure 最後の同期が全体で失敗した理由（観測の例外・規則の誤り）。次に終わった同期で消える
 * @property genreFailure 最後に終わった同期のジャンルの問い合わせの失敗の理由。成功なら null（既存のジャンルを保った）
 * @property unsaved 公開したスナップショットを、まだ保存できていない（未保存フラグ）。保存の途中も立つ
 * @property saveFailure 最後の保存の失敗の理由。次に保存できたら消える。保存の途中も前の失敗を残す（保存し直すたびに通知が消えて出るのを避ける）
 * @property lastSavedAt 最後に保存できた時刻（ミリ秒）。保存したことがなければ null
 * @property lastSync このプロセスで最後に終わった同期（全体で失敗した回を含む）。まだなければ null。
 *   保存したスナップショットの一覧の状態は前のプロセスの結果を含むので、「このプロセスの同期の結果」を出すときはこれで見分ける
 */
public data class IndexStatus(
    val loaded: Boolean = false,
    val loadFailure: String? = null,
    val running: Boolean = false,
    val syncFailure: String? = null,
    val genreFailure: String? = null,
    val unsaved: Boolean = false,
    val saveFailure: String? = null,
    val lastSavedAt: Long? = null,
    val lastSync: SyncSummary? = null,
)

/**
 * 同期 1 回の要約。診断情報と計測に使い、判断には使わない。
 *
 * @property finishedAt 終わった時刻（ミリ秒）
 * @property millis 観測の始めからスナップショットの公開まで（ミリ秒）。保存は含まない
 * @property materialsRead アプリ情報を読んだプロファイル別パッケージの数
 * @property keysBuilt 検索キーを作った起動用 Activity の数
 * @property removed スナップショットから消したプロファイル別パッケージの数
 * @property failed 同期全体が失敗した（スナップショットは前のまま）
 */
public data class SyncSummary(
    val finishedAt: Long,
    val millis: Long,
    val materialsRead: Int,
    val keysBuilt: Int,
    val removed: Int,
    val failed: Boolean,
)

/**
 * 索引スナップショットの唯一のアクター。1 本のコルーチンが [Channel] からリクエスト（同期・パッケージ変更通知・フォアグラウンド状態・保存の再試行）を
 * 届いた順に 1 つずつ処理する。作るのは [open] だけで、同じ DB のアクターは同時に 1 つしか作れない。
 *
 * 同期 1 回（[IndexRules] の plan → prepare → apply）:
 * 1. 一覧を観測し、未適用のパッケージ変更通知と前のスナップショットから、作り直すプロファイル別パッケージを決める
 * 2. 端末からアプリ情報とジャンルを読み、検索キーを作る。この間、スナップショットは変わらない（アクターはこのキューだけで、処理の途中に次のリクエストを始めないため）
 * 3. 次のスナップショットを公開してから index.db に書く（索引は消えてよいので、保存を待たずに検索に使う）
 *
 * 保存に失敗したら未保存フラグを立てたまま、次の機会（次の同期・フォアグラウンド復帰・[retrySave]）に今のスナップショットを丸ごと書き直す。
 * アプリ情報は読み直さない（公開したスナップショットの直近の試行記録の変更検知キーが今の値なので、同じ入力の同期は何も読まない）。成功したときだけフラグを下ろす。
 *
 * パッケージ変更通知は、届いた時点で「未適用」に入れ、それを適用したスナップショットを公開したら「保存待ち」に移し、そのスナップショットを保存できたら消す。
 * 同期の途中に届いた通知は、その同期の後にキューから取り出すので、その同期では消えない。通知で同期するかは、同期を始める直前のフォアグラウンド状態で決め、
 * フォアグラウンドなら続く同期を 1 回起こし、バックグラウンドなら溜めるだけにする。フォアグラウンドになったら、通知の有無によらず同期する（プロセスがない間の変更を一覧観測で拾うため）。
 * 続けて届いたリクエスト（フォアグラウンド復帰・同期リクエスト・パッケージ変更通知）は 1 回の同期にまとめる（通知の対象は落とさない）。
 *
 * 作り直そうとしたプロファイル別パッケージと消したプロファイル別パッケージは [staleIcons] に流す。スナップショットが前と同じ回でも流す（アイコンだけが替わった更新を、画面のアイコンキャッシュから落とすため）。
 */
public class IndexActor internal constructor(
    scope: CoroutineScope,
    private val storage: IndexStorage,
    private val reader: DeviceReader,
    private val keys: KeyFactory,
    private val appVersion: Int,
    context: CoroutineContext,
    private val clock: () -> Long = System::currentTimeMillis,
    private val monotonic: () -> Long = { System.nanoTime() / NANOS_PER_MILLI },
    onStopped: () -> Unit = {},
) {
    private val inbox = Channel<Message>(Channel.UNLIMITED) { it.cancel() }
    private val published = MutableStateFlow(IndexSnapshot.EMPTY)
    private val statusFlow = MutableStateFlow(IndexStatus())

    /** 索引のスナップショット。保存した索引を読み戻すまでは空。 */
    public val snapshot: StateFlow<IndexSnapshot> = published.asStateFlow()

    /** アクターの状態。 */
    public val status: StateFlow<IndexStatus> = statusFlow.asStateFlow()

    // 購読していない間の分は捨てる（アイコンキャッシュを持つ側は、アクターと同じ寿命で購読し続ける）
    private val staleFlow = MutableSharedFlow<Set<PackageKey>>(extraBufferCapacity = Int.MAX_VALUE)

    /** アイコンを失効させるプロファイル別パッケージ（同期で作り直そうとしたものと消したもの）。空の回は流さない。 */
    public val staleIcons: SharedFlow<Set<PackageKey>> = staleFlow.asSharedFlow()

    // 以下はアクターのコルーチンの中だけで読み書きする
    private var current = IndexSnapshot.EMPTY

    // 最後に保存できた（か、読み戻した）スナップショット。読み戻せなかったら null（何を保存したか分からないので、次のスナップショットは必ず書く）
    private var saved: IndexSnapshot? = null
    private var unsaved = false
    private var foreground = false
    private var syncWanted = false
    private var noticed = false
    private var nextSeq = 0L
    private val unapplied = LinkedHashMap<Long, Notice>()
    private val awaitingSave = LinkedHashMap<Long, Notice>()
    private val users = LinkedHashMap<UserHandle, Int>()
    private val waiting = ArrayList<CompletableDeferred<Unit>>()

    internal val job: Job =
        scope.launch(context) {
            load()
            for (message in inbox) {
                if (!isActive) {
                    message.cancel()
                    break
                }
                handle(message)
                // 続けて届いているリクエストを先に受け、同期を 1 回にまとめる
                while (isActive) handle(inbox.tryReceive().getOrNull() ?: break)
                // パッケージ変更通知による同期は、始める直前のフォアグラウンド状態で決める（通知の後にバックグラウンドへ回ったなら溜めるだけ）
                if ((syncWanted || (noticed && foreground)) && isActive) {
                    syncWanted = false
                    noticed = false
                    val replies = waiting.toList()
                    waiting.clear()
                    try {
                        sync()
                        replies.forEach { it.complete(Unit) }
                    } finally {
                        // 処理の途中でアクターが止まったら、待つ側を残さない（終わった返信には効かない）
                        replies.forEach { it.cancel() }
                    }
                }
            }
        }

    init {
        job.invokeOnCompletion {
            inbox.cancel()
            waiting.forEach { it.cancel() }
            onStopped()
        }
    }

    /** 同期をリクエストする。返す [Deferred] は、このリクエストを含む同期のスナップショットを公開し、保存を試した後に終わる。アクターが止まっていれば取り消しになる。 */
    public fun requestSync(): Deferred<Unit> {
        val reply = CompletableDeferred<Unit>()
        if (inbox.trySend(Message.Sync(reply)).isFailure) reply.cancel()
        return reply
    }

    /**
     * パッケージの追加・変更・削除のパッケージ変更通知（`LauncherApps.Callback`）。通知元のシリアル番号は、ここで分かれば持ち、
     * 分からなければ同期のときに解決する。フォアグラウンドなら同期を起こし、バックグラウンドなら溜めるだけにする。
     */
    public fun packagesChanged(
        packageNames: Collection<String>,
        user: UserHandle,
    ) {
        val serial =
            try {
                reader.serialOf(user)
            } catch (_: RuntimeException) {
                // 番号が取れなくても通知は捨てず、同期のときに通知元から解決し直す
                null
            }
        inbox.trySend(Message.Noticed(packageNames.toList(), user, serial))
    }

    /**
     * 検索画面がフォアグラウンドか。フォアグラウンドになったら同期する（一覧観測は毎回行い、未保存のスナップショットがあれば保存も試す）。
     * 続けて [requestSync] を送っても、まとめて 1 回の同期にする。バックグラウンドの間は、パッケージ変更通知を溜めるだけにする。
     */
    public fun setForeground(visible: Boolean) {
        inbox.trySend(Message.Foreground(visible))
    }

    /** 未保存のスナップショットがあれば、アプリ情報を読まずに丸ごと書き直す。 */
    public fun retrySave(): Deferred<Unit> {
        val reply = CompletableDeferred<Unit>()
        if (inbox.trySend(Message.RetrySave(reply)).isFailure) reply.cancel()
        return reply
    }

    /** まだ消していないパッケージ変更通知の数（未適用のもの、適用して保存を待つもの）。テストで消し方を確かめる。 */
    internal suspend fun pendingNotices(): Pair<Int, Int> {
        val reply = CompletableDeferred<Pair<Int, Int>>()
        inbox.send(Message.Inspect(reply))
        return reply.await()
    }

    private fun handle(message: Message) {
        when (message) {
            is Message.Sync -> {
                waiting += message.reply
                syncWanted = true
            }

            is Message.Noticed -> {
                val handle = users.getOrPut(message.user) { users.size }
                message.packageNames.forEach {
                    val notice = Notice(nextSeq++, it, message.serial, handle)
                    unapplied[notice.seq] = notice
                }
                noticed = true
            }

            is Message.Foreground -> {
                foreground = message.visible
                // 同期は最後に保存も試すので、未保存のスナップショットもここで書き直す
                if (foreground) syncWanted = true
            }

            is Message.RetrySave -> {
                try {
                    save()
                    message.reply.complete(Unit)
                } finally {
                    message.cancel()
                }
            }

            is Message.Inspect -> {
                message.reply.complete(unapplied.size to awaitingSave.size)
            }
        }
    }

    private fun load() {
        val next =
            try {
                val stored = storage.load()
                current = stored.snapshot
                saved = stored.snapshot
                IndexStatus(loaded = true, lastSavedAt = stored.savedAt)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                // 読めなければ空から全件を作り直す。ファイルは消さない（一時的な失敗なら、次の保存で丸ごと書き直す）
                Log.w(TAG, "保存した索引を読めない: ${e.javaClass.name}")
                IndexStatus(loaded = true, loadFailure = MaterialCauses.causeOf(e))
            }
        published.value = current
        statusFlow.value = next
    }

    private fun sync() {
        statusFlow.value = statusFlow.value.copy(running = true)
        var failure: String? = null
        val started = monotonic()
        var counts = Counts(0, 0, 0)
        var finished = false
        try {
            counts = syncOnce()
            finished = true
        } catch (e: CancellationException) {
            throw e
        } catch (e: RuntimeException) {
            // 同期全体の失敗。スナップショットとパッケージ変更通知は前のまま保ち、次のリクエストでやり直す
            Log.w(TAG, "索引の同期に失敗した: ${MaterialCauses.causeOf(e)}")
            failure = MaterialCauses.causeOf(e)
            finished = true
        } finally {
            // 取り消しで抜けても「同期の途中」を残さない。取り消しの回は終わった同期に数えない
            val summary =
                if (finished) {
                    SyncSummary(clock(), monotonic() - started, counts.read, counts.built, counts.removed, failure != null)
                } else {
                    statusFlow.value.lastSync
                }
            statusFlow.value = statusFlow.value.copy(running = false, syncFailure = failure, lastSync = summary)
            // 識別子は出さず、件数と時間だけを残す（release-test と計測が読む）
            if (finished && summary != null) {
                Log.i(
                    SYNC_TAG,
                    "索引を同期した: read=${summary.materialsRead} built=${summary.keysBuilt} removed=${summary.removed} " +
                        "failed=${summary.failed} millis=${summary.millis}",
                )
            }
        }
        save()
    }

    private class Counts(
        val read: Int,
        val built: Int,
        val removed: Int,
    )

    private fun syncOnce(): Counts {
        val device = reader.environment()
        val env =
            Environment(
                device.locale,
                device.osBuild,
                reader.readerVersion,
                keys.generatorVersion,
                keys.brandTableHash,
                appVersion,
                device.bootCount,
            )
        val known = current.packages.keys.mapTo(HashSet()) { it.profileSerial } + current.listings.keys
        val observation = reader.observe(known)
        val notices = unapplied.values.toList()
        val previous = current.packages.keys
        val plan = IndexRules.plan(current, observation, env, notices, userSerials(notices))
        val reads = plan.profileReads.values.map(reader::readMaterials)
        val prepared = IndexRules.prepare(plan, reads, utcDay(clock()))
        val built = if (prepared.jobs.isEmpty()) emptyMap() else keys.build(prepared.jobs)
        val genres = reader.genres(plan.genres)
        val outcome = IndexRules.apply(prepared, genres, built)
        statusFlow.value = statusFlow.value.copy(genreFailure = (genres as? GenreResult.Failed)?.cause)
        current = outcome.snapshot
        published.value = current
        outcome.consumableNotices.forEach { seq -> unapplied.remove(seq)?.let { awaitingSave[seq] = it } }
        if (outcome.staleIcons.isNotEmpty()) staleFlow.tryEmit(outcome.staleIcons)
        if (current != saved) unsaved = true
        return Counts(
            plan.profileReads.values.sumOf { it.jobs.size },
            prepared.jobs.size,
            previous.count { it !in current.packages },
        )
    }

    // 受けた時点で番号の分からなかったパッケージ変更通知の通知元を、今の番号に解決する。解決できなければ通知は残る
    private fun userSerials(notices: List<Notice>): Map<Int, Long> {
        val asked = notices.filter { it.profileSerial == null }.mapTo(HashSet()) { it.userHandle }
        return users.entries
            .filter { it.value in asked }
            .mapNotNull { (user, handle) ->
                try {
                    reader.serialOf(user)?.let { handle to it }
                } catch (_: RuntimeException) {
                    null
                }
            }.toMap()
    }

    // 未保存フラグが立っていれば、今のスナップショットを丸ごと書く。差分にしないのは、失敗した回の変更を取りこぼさないため。
    // フラグがなければ今のスナップショットは保存済みと同じなので、適用したパッケージ変更通知はもう消してよい
    private fun save() {
        if (!unsaved) {
            awaitingSave.clear()
            return
        }
        val snapshot = current
        val now = clock()
        // 保存の途中も、公開したスナップショットがまだ保存されていないことを見せる。成功したときだけ下ろす
        statusFlow.value = statusFlow.value.copy(unsaved = true)
        try {
            storage.save(snapshot, now)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.w(TAG, "索引を保存できない: ${e.javaClass.name}")
            statusFlow.value = statusFlow.value.copy(saveFailure = MaterialCauses.causeOf(e))
            return
        }
        unsaved = false
        saved = snapshot
        awaitingSave.clear()
        statusFlow.value = statusFlow.value.copy(unsaved = false, saveFailure = null, lastSavedAt = now)
        // 保存を観測できるようにする（release-test がプロセスを止める前に待つ）。件数も識別子も出さない
        Log.i(SYNC_TAG, "索引を保存した")
    }

    private sealed class Message {
        open fun cancel() {}

        class Sync(
            val reply: CompletableDeferred<Unit>,
        ) : Message() {
            override fun cancel() {
                reply.cancel()
            }
        }

        class Noticed(
            val packageNames: List<String>,
            val user: UserHandle,
            val serial: Long?,
        ) : Message()

        class Foreground(
            val visible: Boolean,
        ) : Message()

        class RetrySave(
            val reply: CompletableDeferred<Unit>,
        ) : Message() {
            override fun cancel() {
                reply.cancel()
            }
        }

        class Inspect(
            val reply: CompletableDeferred<Pair<Int, Int>>,
        ) : Message() {
            override fun cancel() {
                reply.cancel()
            }
        }
    }

    /** 作り方。 */
    public companion object {
        private const val TAG = "PiuIndex"

        // 0.2.0 の同期と同じタグ。release-test と計測が logcat で読む
        private const val SYNC_TAG = "PiuIndexSync"
        private const val NANOS_PER_MILLI = 1_000_000L

        /** 本番の索引 DB のファイル名。バックアップと端末間移行から外す（app の backup の規則）。 */
        public const val FILE_NAME: String = "index.db"

        // DB ファイルの絶対パス → 動いているアクター
        private val writers = HashMap<String, IndexActor>()

        /**
         * アプリの `databases` の下の索引 DB（[FILE_NAME]）を開き、そのアクターを作る。アクターは最初に保存した索引を読み戻す。
         * 同じ DB のアクターがまだ動いていれば [IllegalStateException] を投げる。[scope] を取り消してアクターが止まると、DB を閉じる。
         *
         * ファイル名は受けない。索引 DB は構造が変われば中身を破棄するので、記録 DB（`piu.db`）を取り違えて開くと記録が消えるため。
         *
         * @param scope アクターの寿命。アプリの寿命の scope を渡す
         * @param appVersion このアプリの `versionCode`。エラーを記録したバージョンと比べ、違えばエラーのあるプロファイル別パッケージを読み直す
         * @param analyzer 検索キーの生成に使う形態素解析器。漢字の検索語に読みを付ける側（画面）と共有してよい
         * @param dispatcher アクターを動かす Dispatcher。端末の読み取り・検索キーの生成・保存はここで行う（メインスレッドにしない）
         */
        public fun open(
            context: Context,
            scope: CoroutineScope,
            appVersion: Int,
            analyzer: ReadingAnalyzer,
            dispatcher: CoroutineContext = Dispatchers.IO,
        ): IndexActor = openNamed(context, FILE_NAME, scope, appVersion, analyzer, dispatcher)

        /** 名前 [name] の索引 DB で [open] する。インストルメンテーションテストだけが、本番と別の名前で使う。 */
        internal fun openNamed(
            context: Context,
            name: String,
            scope: CoroutineScope,
            appVersion: Int,
            analyzer: ReadingAnalyzer,
            dispatcher: CoroutineContext = Dispatchers.IO,
        ): IndexActor =
            open(context, name, scope, appVersion, DeviceAppsReader(context), GeneratorKeyFactory(analyzer), dispatcher) {
                IndexDatabase.open(context, name)
            }

        @Suppress("LongParameterList")
        internal fun open(
            context: Context,
            name: String,
            scope: CoroutineScope,
            appVersion: Int,
            reader: DeviceReader,
            keys: KeyFactory,
            dispatcher: CoroutineContext,
            database: () -> IndexDatabase,
        ): IndexActor {
            val key = context.getDatabasePath(name).absolutePath
            synchronized(writers) {
                check(writers[key]?.job?.isCompleted != false) { "索引の DB $name のアクターはすでに動いている" }
                val db = database()
                val actor =
                    IndexActor(scope, db, reader, keys, appVersion, dispatcher) {
                        db.close()
                        synchronized(writers) { if (writers[key]?.job?.isCompleted == true) writers.remove(key) }
                    }
                if (!actor.job.isCompleted) writers[key] = actor
                return actor
            }
        }

        private fun utcDay(millis: Long): String =
            Instant
                .ofEpochMilli(millis)
                .atZone(ZoneOffset.UTC)
                .toLocalDate()
                .toString()
    }
}
