// SPDX-License-Identifier: Apache-2.0

package jp.piu.search.data.records

import android.content.Context
import android.util.Log
import jp.piu.search.core.search.LearnedRecord
import jp.piu.search.core.state.ProfileCheck
import jp.piu.search.core.state.RecordsChange
import jp.piu.search.core.state.RecordsFailure
import jp.piu.search.core.state.RecordsRequest
import jp.piu.search.core.state.RecordsResult
import jp.piu.search.core.state.RecordsRules
import jp.piu.search.core.state.RecordsState
import jp.piu.search.core.state.UserRecords
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlin.coroutines.CoroutineContext

/**
 * 記録（学習と起動の記録）の唯一のアクター。1 本のコルーチンが [Channel] からリクエストを届いた順に 1 つずつ処理する。
 * 作るのは [open] だけで、同じ DB のアクターは同時に 1 つしか作れない（2 つのアクターがそれぞれのスナップショットから書くと、起動回数などの増分を失うため）。
 * アプリの寿命の所有者が 1 つだけ作り、画面ごとの ViewModel には同じものを渡す。
 *
 * 1 つのリクエストの処理（[RecordsRules] と同じ順）:
 * 1. その場で OS にプロファイルを問い合わせ（[ProfileProbe]）、読めていなければ読み直す（最初の読み込みの前に端末間移行の整理）。
 *    今ないと確かめた番号への書き込みは拒み、その番号の記録を整理の対象にして、書き込みの前に [state] に流す（削除は整理を待たずに画面に効かせる）
 * 2. 規則で変更を計算し、1 つのトランザクションで DB に書く
 * 3. 書けたときだけスナップショットを差し替えて流す（法則 6）。終わっていない整理（プロファイルの削除）を試し、流してから結果を返す
 *
 * 処理の途中で DB を待っても、次のリクエストはその処理が終わるまで始めない。順序は 1 本のコルーチンで守り、単一スレッドの Dispatcher には頼らない。
 * リクエストは受け付けた時点でキューに入り、リクエストした側が待つのをやめても最後まで処理する（受理した起動の記録を、画面の寿命で失わないため）。
 * 保存の失敗はそのリクエスト 1 つの失敗（[RecordsFailure.WRITE_FAILED] など）として返す。アクターが止まった（scope を取り消した）ときだけ、
 * 返す [Deferred] が取り消しになる。
 */
public class RecordsActor internal constructor(
    scope: CoroutineScope,
    private val storage: RecordsStorage,
    private val profiles: ProfileProbe,
    context: CoroutineContext,
    onStopped: () -> Unit = {},
) {
    private val inbox = Channel<Message<*>>(Channel.UNLIMITED) { it.cancel() }
    private val published = MutableStateFlow(RecordsState.INITIAL)

    // アクターのコルーチンの中だけで読み書きする
    private var current = RecordsState.INITIAL

    /**
     * 公開用のスナップショット。記録は書けたときだけ変わる。画面に出す記録は [RecordsState.records]（削除を確かめたプロファイルの記録を、整理の前から除く）。
     * 読み込み中は記録も失敗の理由もなく、読み込みに失敗したら [RecordsState.loadFailure] が理由を持つ。
     */
    public val state: StateFlow<RecordsState> = published.asStateFlow()

    private val rebuiltFlow = MutableStateFlow(false)

    /**
     * SQLite が破損を通知し、記録 DB を消して空から作り直したか。画面は 1 回だけ通知を出し、[acknowledgeRebuilt] で消す。
     * フラグはファイルに残すので、通知する前にプロセスが終わっても次の起動で出る。
     */
    public val rebuiltAfterCorruption: StateFlow<Boolean> = rebuiltFlow.asStateFlow()

    internal val job: Job =
        scope.launch(context) {
            // リクエストを待たずに読み込み、消えたプロファイルの整理まで試す。リクエストは読み込みが終わってから処理する（Loading の間のリクエストは待つ）
            load(probe())
            publish()
            prune()
            publish()
            for (message in inbox) {
                // 要素のある Channel は止まらずに次を返すので、始める前にアクターの取り消しを確かめる。始めたリクエストは結果まで処理する
                if (!isActive) {
                    message.cancel()
                    break
                }
                handle(message)
            }
        }

    init {
        job.invokeOnCompletion {
            inbox.cancel()
            onStopped()
        }
    }

    /** [request] をキューに入れる。結果は、書けたスナップショットを [state] に流した後に返す。アクターが止まっていれば取り消した [Deferred] を返す。 */
    public fun submit(request: RecordsRequest): Deferred<RecordsResult> = send(Message.Request(request))

    /** [request] を処理し、結果を待つ。待つのをやめても、リクエストは最後まで処理する。 */
    public suspend fun request(request: RecordsRequest): RecordsResult = submit(request).await()

    /**
     * フォアグラウンド復帰とプロファイル変化の通知。その場で問い合わせて適用し、読めていなければ読み直し、終わっていない整理を試す。
     * 整理の再試行を集合の変化の通知だけに頼らないため（同じ集合は [StateFlow] が配らない）。
     */
    public fun refresh(): Deferred<Unit> = send(Message.Refresh())

    /** 作り直したことを利用者に通知した。[rebuiltAfterCorruption] を下ろす。 */
    public fun acknowledgeRebuilt() {
        send(Message.AcknowledgeRebuilt())
    }

    /** 通知 [id] を出し終えた。取り消し用の変更前データは保つ。 */
    public fun consumeNotice(id: Long) {
        send(Message.Consume(id))
    }

    /**
     * 記録を書き出す。それまでにリクエストした変更を適用したスナップショットをキューの中で受け取り、[write]（ファイルへの出力）はキューの外の呼ぶ側のコルーチンで行う。
     * 遅い保存先への出力で、ほかのリクエストを止めないため。読めなければ [write] を呼ばずに null を返す。
     *
     * スナップショットは画面に出すものと同じで、削除を確かめたプロファイルの記録を含まない。
     */
    public suspend fun <T> export(write: suspend (UserRecords) -> T): T? {
        val records = send(Message.Snapshot()).await() ?: return null
        return write(records)
    }

    /**
     * 書き出した学習を読み込んで合わせる。[read]（ファイルの読み取りと解析）はキューの外の呼ぶ側のコルーチンで行い、読めた記録だけをキューに入れる。
     * 受け入れ先の確認（削除を確かめたプロファイルの記録を受けない）と、最新の記録との合わせはキューの中で行う。
     * [read] の例外はそのまま呼ぶ側に返す（記録は変えない）。
     */
    public suspend fun import(
        at: Long,
        read: suspend () -> List<LearnedRecord>,
    ): RecordsResult = request(RecordsRequest.Import(read(), at))

    private fun <T> send(message: Message<T>): Deferred<T> {
        if (inbox.trySend(message).isFailure) message.cancel()
        return message.reply
    }

    private fun handle(message: Message<*>) {
        try {
            when (message) {
                is Message.Request -> {
                    message.reply.complete(process(message.request))
                }

                is Message.Refresh -> {
                    ensureChecked(probe())
                    prune()
                    publish()
                    message.reply.complete(Unit)
                }

                is Message.Consume -> {
                    current = RecordsRules.consumeNotice(current, message.id)
                    publish()
                    message.reply.complete(Unit)
                }

                is Message.AcknowledgeRebuilt -> {
                    storage.clearRebuilt()
                    noticeRebuilt()
                    message.reply.complete(Unit)
                }

                is Message.Snapshot -> {
                    ensureChecked(probe())
                    prune()
                    publish()
                    message.reply.complete(current.records)
                }
            }
        } finally {
            // 処理の途中でアクターが止まったら、待つ側を残さない
            message.cancel()
        }
    }

    private fun process(request: RecordsRequest): RecordsResult {
        val check = probe()
        // 読み込みに失敗していれば読み直す。また失敗したら、規則が計算も書き込みもせずに失敗を返す（空のスナップショットから書かない）
        if (current.records == null) load(check)
        val change = RecordsRules.change(current, request, check)
        // 確かめた不在を、書き込みを待たずに流す（base はリクエストの前の記録に確認だけを適用したもので、書けなくてもここに戻る）
        current = change.base
        publish()
        val written = written(change)
        current = RecordsRules.commit(change, written)
        publish()
        prune()
        publish()
        return RecordsRules.resultOf(change, written)
    }

    // 読めていなければ読み直し、読めていれば確認を適用して流す
    private fun ensureChecked(check: ProfileCheck) {
        if (current.records == null) {
            load(check)
        } else {
            current = RecordsRules.checked(current, check)
        }
        publish()
    }

    // 終わっていない整理を試す。失敗したら対象を残し、次のリクエストとフォアグラウンド復帰で再試行する
    private fun prune() {
        val change = RecordsRules.pruneChange(current) ?: return
        current = RecordsRules.commit(change, written(change))
    }

    private fun load(check: ProfileCheck) {
        current =
            try {
                val stored = storage.load()
                RecordsRules.loaded(current, stored.records, stored.storedSerials, check)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                // 型を理由に残す。失敗を空の記録に置き換えない（空から保存すると、保存済みの記録を上書きするため）
                Log.w(TAG, "記録を読めない: ${e.javaClass.name}")
                RecordsRules.loadFailed(current, e.javaClass.name)
            }
        noticeRebuilt()
    }

    // 破損は DB に触れたときに通知されるので、読み書きのたびにフラグを見る
    private fun noticeRebuilt() {
        rebuiltFlow.value = storage.rebuiltAfterCorruption()
    }

    // 書くものがなければ書けたとみなす（規則の commit と resultOf も、書くものがなければ書き込みの成否を見ない）
    private fun written(change: RecordsChange): Boolean {
        val write = change.write ?: return true
        return try {
            storage.write(write)
            true
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            // SQLite の失敗（容量・入出力・制約）の RuntimeException と、保存先の IOException。トランザクションは戻っている
            Log.w(TAG, "記録を保存できない: ${e.javaClass.name}")
            false
        } finally {
            noticeRebuilt()
        }
    }

    private fun probe(): ProfileCheck =
        try {
            profiles.check()
        } catch (e: RuntimeException) {
            Log.w(TAG, "プロファイルを問い合わせられない: ${e.javaClass.name}")
            ProfileCheck.Unknown
        }

    private fun publish() {
        published.value = current
    }

    private sealed class Message<T> {
        val reply = CompletableDeferred<T>()

        fun cancel() {
            reply.cancel()
        }

        class Request(
            val request: RecordsRequest,
        ) : Message<RecordsResult>()

        class Refresh : Message<Unit>()

        class Consume(
            val id: Long,
        ) : Message<Unit>()

        class Snapshot : Message<UserRecords?>()

        class AcknowledgeRebuilt : Message<Unit>()
    }

    /** 作り方。 */
    public companion object {
        private const val TAG = "PiuRecords"

        // DB ファイルの絶対パス → 動いているアクター
        private val writers = HashMap<String, RecordsActor>()

        /** 本番の記録 DB のファイル名。0.2.0 の DB と同じファイルで、バージョン 6 以前なら最初の読み込みでバージョン 7 へ移行する。 */
        public const val FILE_NAME: String = "piu.db"

        /**
         * アプリの `databases` の下の記録 DB（[FILE_NAME]）を開き、そのアクターを作る。
         * ファイル名は受けない（[IndexActor][jp.piu.search.data.index.IndexActor] と同じく、DB を取り違えて開かないため）。
         *
         * 同じ DB のアクターがまだ動いていれば [IllegalStateException] を投げる（同じ DB に 2 つのアクターを作らないため）。
         * [scope] を取り消してアクターが止まると、DB を閉じ、また作れるようになる。
         *
         * @param scope アクターの寿命。アプリの寿命の scope を渡す。取り消すと、始めていないリクエストは取り消しになる
         * @param profiles プロファイルの存在の問い合わせ
         * @param dispatcher アクターを動かす Dispatcher。保存先と問い合わせはここで呼ぶ（ファイルと binder に触れるので、メインスレッドにしない）
         */
        public fun open(
            context: Context,
            scope: CoroutineScope,
            profiles: ProfileProbe = DeviceProfileProbe(context),
            dispatcher: CoroutineContext = Dispatchers.IO,
        ): RecordsActor = open(context, FILE_NAME, scope, profiles, dispatcher)

        /** 名前 [name] の記録 DB で [open] する。テストだけが、本番と別の名前で使う。 */
        internal fun open(
            context: Context,
            name: String,
            scope: CoroutineScope,
            profiles: ProfileProbe = DeviceProfileProbe(context),
            dispatcher: CoroutineContext = Dispatchers.IO,
        ): RecordsActor = open(context, name, scope, profiles, dispatcher) { RecordsDatabase.open(context, name, allowMainThread = false) }

        internal fun open(
            context: Context,
            name: String,
            scope: CoroutineScope,
            profiles: ProfileProbe,
            dispatcher: CoroutineContext,
            database: () -> RecordsDatabase,
        ): RecordsActor {
            val key = context.getDatabasePath(name).absolutePath
            synchronized(writers) {
                check(writers[key]?.job?.isCompleted != false) {
                    "記録の DB $name のアクターはすでに動いている。アプリの寿命の所有者が 1 つだけ作り、同じものを渡す"
                }
                val db = database()
                // 止まったアクターの登録を外す。作る途中で止まる（scope がすでに取り消されている）こともあるので、アクターそのものは参照しない
                val actor =
                    RecordsActor(scope, db, profiles, dispatcher) {
                        db.close()
                        synchronized(writers) { if (writers[key]?.job?.isCompleted == true) writers.remove(key) }
                    }
                if (!actor.job.isCompleted) writers[key] = actor
                return actor
            }
        }
    }
}
