// SPDX-License-Identifier: Apache-2.0

package jp.piu.search

import android.util.Log
import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import jp.piu.search.core.reading.ReadingAnalyzer
import jp.piu.search.core.search.AppId
import jp.piu.search.core.search.IndexedApp
import jp.piu.search.core.search.LaunchHistory
import jp.piu.search.core.search.LearnedMemory
import jp.piu.search.core.search.LearnedPair
import jp.piu.search.core.search.LearningConfig
import jp.piu.search.core.search.LearningDecision
import jp.piu.search.core.search.SearchEngine
import jp.piu.search.core.search.SearchIndex
import jp.piu.search.core.search.SearchKeyKind
import jp.piu.search.core.search.SearchQuery
import jp.piu.search.core.search.SearchResult
import jp.piu.search.core.state.RecordsFailure
import jp.piu.search.core.state.RecordsRequest
import jp.piu.search.core.state.RecordsResult
import jp.piu.search.core.state.RecordsState
import jp.piu.search.core.state.RescueNotice
import jp.piu.search.data.Profiles
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.mapLatest
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * [SearchViewModel] が使う部品。プロセス存続中の部品（[AppContainer]）が作り、テストでは偽物を入れる。
 *
 * @property index 索引のアクター
 * @property records 記録のアクター
 * @property profiles プロファイルの状態
 * @property refreshProfiles プロファイルの読み直しをリクエストする（前面への復帰）
 * @property settings 設定
 * @property dismissOnboarding 初回の案内を閉じたことを覚える
 * @property openRecordFailed 前にアプリを開いたときの記録の保存に失敗したか。開くと画面は閉じるので、次の画面にも出すためプロセス存続中の部品に置く
 * @property searchForeground 検索画面が前面か。プロファイルのブロードキャストの後に同期するかの判断に使う
 * @property launcher OS への起動
 * @property messages 画面が閉じても出す通知
 * @property analyzer 漢字の検索語に読みを付ける形態素解析器
 * @property appScope プロセス存続中の `CoroutineScope`。受理した起動と、結果を画面の寿命に結び付けないリクエストをここで動かす（メインスレッドの Dispatcher）
 * @property readingDispatcher 読みを付ける 1 本のバックグラウンドスレッド
 * @property derivedDispatcher 派生インデックスを作る 1 本のバックグラウンドスレッド
 * @property clock 今の時刻（エポックからのミリ秒）。起動の記録の新しさと、学習の出来事の時刻
 * @property timing 計測の記録
 */
class SearchDependencies(
    val index: IndexPort,
    val records: RecordsPort,
    val profiles: StateFlow<Profiles>,
    val refreshProfiles: () -> Unit,
    val settings: StateFlow<Settings>,
    val dismissOnboarding: () -> Unit,
    val openRecordFailed: MutableStateFlow<Boolean>,
    val searchForeground: MutableStateFlow<Boolean>,
    val launcher: Launcher,
    val messages: UserMessages,
    val analyzer: ReadingAnalyzer,
    val appScope: CoroutineScope,
    val readingDispatcher: CoroutineDispatcher,
    val derivedDispatcher: CoroutineDispatcher,
    val clock: () -> Long = System::currentTimeMillis,
    val timing: SearchTiming,
)

/**
 * 検索の画面の状態とセッションを構成の変更の間も保つ ViewModel。
 *
 * 索引・記録・プロファイル・設定の流れと、自分の持つ検索語・タブ・全アプリの表示から [uiState] を作る。
 * 入力の流れはメインスレッドで受け、変化のたびに 1 か所（[refresh]）で作り直す。宣言的な `combine` にしないのは、
 * 作り直すたびに学習のセッションへ「見えていた上位」を送るので、計算の回数とスレッドを決めておく必要があるため。
 * 索引の準備状態が変わると照合し直す。通知だけの変化は画面に反映し、照合はやり直さない（[publish]）。
 *
 * 照合は軽い（アプリ 500 個で 0.2 ms ほど）ので、入力のたびにメインスレッドで行う。
 * 漢字の検索語は、まず表記のままで結果を出し、[SearchDependencies.readingDispatcher] で読みを付けてから出し直す（matching.md の「検索語の扱い」）。
 * 読みは検索語だけで確かめ、当てるときは最新の索引・学習・タブ・表示で照合し直す。
 *
 * 派生インデックス（[IndexDeriver]）はバックグラウンドで作り、採る直前に今の入力と比べる。完成を待つ間も、今のプロファイルと設定で出す行と起動の受付を絞る
 * （消えたプロファイルや「出さない」にした仕事用のアプリを、完成の前から出さない・開かない）。
 *
 * アプリを開く流れ（[open]）は、記録の保存と OS への要求をプロセス存続中の `CoroutineScope` で最後まで行う。画面が閉じても、受理した起動は続ける。
 * 検索中か、起動処理中か、離れているかは [SessionState] の 1 つの値で持つ。アプリを選んでから画面が見えなくなるまでは、届いた記録を並びに反映しない（[adoptRecords]）。
 * [savedState] には今の検索語だけを置き、セッションの入力の列と状態は保存しない。
 */
@OptIn(ExperimentalCoroutinesApi::class)
class SearchViewModel(
    private val deps: SearchDependencies,
    private val savedState: SavedStateHandle,
    private val tracker: SessionTracker = SessionTracker(),
    private val learningConfig: LearningConfig = LearningConfig.DEFAULT,
) : ViewModel() {
    private val records get() = deps.records

    // 以下はメインスレッドだけで読み書きする
    private var query: String = savedState.get<String>(KEY_QUERY).orEmpty()
    private var showingAllApps = false
    private var profileTab = ProfileTab.PERSONAL
    private var session: SessionState = SessionState.Searching
    private var screenStarted = false
    private var cleared = false
    private var rowCapacity = 0
    private var focusKey = 0
    private var noticesDeferred = false
    private val undoing = HashSet<Long>()
    private val dismissed = HashSet<Long>()
    private var rebuiltShown = false

    private var reading: Pair<String, SearchQuery>? = null
    private var readingFor: String? = null
    private var readingJob: Job? = null
    private var wantedReading: Pair<String, SearchQuery>? = null

    private var profiles: Profiles = deps.profiles.value
    private var settings: Settings = deps.settings.value
    private var recordsState: RecordsState = records.state.value

    // 並びと候補に使う学習と起動の記録。並びを止めている間は、最新の recordsState より古い（adoptRecords で追い付く）
    private var learning: LearnedMemory = learningOf(recordsState)
    private var history: LaunchHistory = historyOf(recordsState)

    private val deriver = IndexDeriver()
    private val derivationInputs = MutableStateFlow(currentInput())
    private var derived: DerivedIndexes? = null
    private var personalEngine = SearchEngine(SearchIndex.EMPTY)
    private var workEngine = SearchEngine(SearchIndex.EMPTY)
    private var nameOrderCache: Pair<SearchIndex, SearchContent.AllApps>? = null
    private var content: SearchContent = SearchContent.Waiting(WaitReason.LOADING_INDEX)

    // 索引の準備ができていないときに結果の代わりに出すもの（indexWaitOf）。使えるなら null
    private var indexWait: SearchContent? = content

    private val state = MutableStateFlow(SearchUiState())

    /** 画面に出すものすべて。 */
    val uiState: StateFlow<SearchUiState> = state.asStateFlow()

    private val finishes = MutableSharedFlow<ScreenToken>(extraBufferCapacity = 1)

    /** 受理した起動を OS が受け付けた後に、閉じる画面。自分の Activity インスタンスの識別値のときだけ閉じる（回転で作り直した画面は閉じない）。 */
    val finishRequests: SharedFlow<ScreenToken> = finishes.asSharedFlow()

    init {
        refresh()
        viewModelScope.launch {
            derivationInputs
                .mapLatest { input -> withContext(deps.derivedDispatcher) { deriver.build(input) } }
                .collect(::applyDerived)
        }
        viewModelScope.launch { deps.index.searchIndex.collect { requestDerivation() } }
        viewModelScope.launch { deps.index.status.collect { onIndexState() } }
        viewModelScope.launch { deps.index.snapshot.collect { onIndexState() } }
        viewModelScope.launch { records.state.collect(::onRecords) }
        viewModelScope.launch {
            records.rebuiltAfterCorruption.collect { rebuilt ->
                if (rebuilt && !rebuiltShown) {
                    rebuiltShown = true
                    publish()
                }
            }
        }
        viewModelScope.launch { deps.openRecordFailed.collect { publish() } }
        viewModelScope.launch { deps.profiles.collect(::onProfiles) }
        viewModelScope.launch { deps.settings.collect(::onSettings) }
    }

    /** 検索語を [raw] にする。すべてのアプリを出していたら、検索の結果に戻る（ui.md）。 */
    fun onQueryChange(raw: String) {
        // 閉じる直前の画面に打った文字では、受理した起動を取り消さず、セッションも始めない
        if (session !is SessionState.Opening) enter(SessionState.Searching)
        query = raw
        savedState[KEY_QUERY] = raw
        showingAllApps = false
        // 作り直しの通知は、その画面で打ち始めるまで出す
        if (raw.isNotEmpty()) {
            rebuiltShown = false
            deps.timing.queryTyped()
        }
        refresh(typed = true)
    }

    /** すべてのアプリを出すか（[show]）。検索語は残す。 */
    fun showAllApps(show: Boolean) {
        if (showingAllApps == show) return
        showingAllApps = show
        if (show && searching) tracker.allAppsShown(deps.clock())
        refresh()
    }

    /** 検索の対象を [tab] にする。切り替えを出していなければ個人用のまま。 */
    fun selectProfile(tab: ProfileTab) {
        val next = if (!showsProfileSwitch) ProfileTab.PERSONAL else tab
        if (profileTab == next) return
        profileTab = next
        refresh()
    }

    /**
     * 新しく呼び出されたときの状態に戻す: 空の検索語・個人用・検索の結果（ui.md の「画面の振る舞い」「仕事用プロファイル」）。
     * 画面が残っているところへ呼び出し直されたとき（`onNewIntent`）に使う。起動処理中でも検索中に戻す（古い完了で新しい検索を閉じないため）。
     */
    fun reset() {
        tracker.closed()
        enter(SessionState.Searching)
        noticesDeferred = false
        query = ""
        savedState[KEY_QUERY] = query
        showingAllApps = false
        profileTab = ProfileTab.PERSONAL
        focusKey++
        refresh()
    }

    /**
     * 結果の一覧の先頭から [rows] 行が収まる。一覧を描くたびに画面から呼ぶ。
     * 描いた後に届くので、今の結果の「見えていた」上位を置き換える（入力の時刻は進めない）。
     */
    fun onRowCapacity(rows: Int) {
        if (rows == rowCapacity) return
        rowCapacity = rows
        recordShown(content, typed = false)
    }

    /** 結果をスクロールした。 */
    fun onScrolled() {
        if (searching) tracker.scrolled(deps.clock())
    }

    /**
     * 検索画面が前に出た（`onStart`）。前面の通知をアクターに送り、記録の読み直しと期限切れデータの自動削除（R5、180 日）をリクエストし、プロファイルを読み直す。
     * 回転でも呼ぶ（0.2.0 と同じく、開くたびに一覧を観測する）。
     */
    fun onScreenStarted() {
        screenStarted = true
        deps.searchForeground.value = true
        deps.index.setForeground(true)
        deps.refreshProfiles()
        deps.appScope.launch {
            records.refresh().await()
            if (records.state.value.loadFailure != null) {
                deps.messages.show(UserMessage.RecordsFailed(RecordsFailure.NOT_LOADED))
            } else {
                report(records.request(RecordsRequest.Forget(deps.clock())))
            }
        }
        when (session) {
            SessionState.Away -> startSession()

            // 回転で作り直した画面。離れていないので、検索中のセッションも、受理した起動も、止めている並びも続ける
            SessionState.Searching, is SessionState.Opening, SessionState.Opened -> Unit
        }
    }

    /** 検索画面がバックグラウンドに回った（`onStop`）。構成の変更でなければ、打った文字の列を残さない。 */
    fun onScreenStopped(changingConfigurations: Boolean) {
        screenStarted = false
        deps.searchForeground.value = false
        deps.index.setForeground(false)
        if (changingConfigurations) return
        when (session) {
            // 受理した起動は続け、終わったときに次の状態を決める（settle）
            is SessionState.Opening -> Unit

            SessionState.Searching, SessionState.Opened, SessionState.Away -> leave()
        }
    }

    /** 長押しのメニューに出す項目。上から並べる順（ui.md）。検索語との組がない一覧（空の検索語・すべてのアプリ）には学習の項目を出さない。 */
    fun menuFor(row: ResultRow): List<RowAction> {
        if (content !is SearchContent.Results) return listOf(RowAction.APP_INFO, RowAction.MANAGE_LEARNING)
        return listOfNotNull(
            RowAction.APP_INFO,
            RowAction.SUPPRESS,
            RowAction.FORGET_LEARNING.takeIf { row.reason?.keyKind == SearchKeyKind.LEARNED },
            RowAction.MANAGE_LEARNING,
        )
    }

    /** [row] に非表示設定（「この検索語では表示しない」）を付ける（今の検索語の厳密形と、行のアプリ）。 */
    fun suppress(row: ResultRow) {
        changeLearning(RecordsRequest.Suppress(suppressionOf(row), deps.clock()))
    }

    /** [row] を出した学習の組を消す。学習のキーで出ていなければ何もしない。 */
    fun forgetLearning(row: ResultRow) {
        changeLearning(RecordsRequest.Remove(learnedPairOf(row) ?: return))
    }

    private fun changeLearning(request: RecordsRequest) {
        // 起動の後も閉じずに残った画面での操作は、検索の続き。並びを止めたままだと、選んだことが行に表れない
        if (session == SessionState.Opened) startSession()
        deps.appScope.launch { report(records.request(request)) }
    }

    /** 自動学習（R2）の通知 [notice] を取り消す。保存に失敗したら通知を残し、もう一度取り消せる。 */
    fun undo(notice: RescueNotice) {
        undoing += notice.id
        deps.appScope.launch {
            report(records.request(RecordsRequest.Undo(notice.id)))
            undoing -= notice.id
            dismissed -= notice.id
            publish()
        }
    }

    /** [notice] を出し終えた（押した・時間が過ぎた・打ち始めた）。取り消しの保存中なら消費しない（取り消し用の変更前データを保つため）。 */
    fun noticeDone(notice: RescueNotice) {
        dismissed += notice.id
        if (notice.id !in undoing) records.consumeNotice(notice.id)
        publish()
    }

    /** 初回の案内を閉じた。 */
    fun dismissOnboarding() {
        deps.dismissOnboarding()
    }

    /** 記録の DB を作り直した通知を出した。アクターのフラグを下ろす（この画面では打ち始めるまで出し続ける）。 */
    fun rebuiltNoticeShown() {
        records.acknowledgeRebuilt()
    }

    /** [row] のアプリ情報を開けなかった。索引が古い見込みなので同期をリクエストする。 */
    fun appInfoFailed(row: ResultRow) {
        deps.messages.show(UserMessage.AppInfoFailed(row.label))
        deps.index.requestSync()
    }

    /** 確定キー（IME の「検索」）。検索窓の直上の結果を開く。 */
    fun openTopResult(screen: ScreenToken) {
        state.value.topResult?.let { open(it, screen) }
    }

    /**
     * [app] を開く（architecture.md の「起動」）。画面 [screen] が出していた行から経路と学習の組を決める。
     *
     * 選んだ時点で表示名・時刻・学習の判断を固定し、起動処理中（[SessionState.Opening]）に移る。記録の保存（学習と起動の記録の 1 つのリクエスト）→
     * OS への要求はプロセス存続中の `CoroutineScope` で最後まで行う。保存に失敗してもアプリは開き、自動学習（R2）の Toast は保存の成功と OS の受付の両方の後にだけ出す。
     * 一時停止中の仕事用アプリへの要求は、学習にも起動の記録にも数えない（OS の再開の確認で取り消されたかが分からないため）。
     * 終わったら、成否によらず次の状態に移る（[settle]）。閉じるのは元の画面だけで、呼び直しの後の画面は古い完了で閉じない。
     */
    fun open(
        app: AppId,
        screen: ScreenToken,
    ) {
        if (cleared) return
        when (session) {
            SessionState.Searching, SessionState.Opened -> Unit

            // 受理した起動の途中の連打と、画面を離れた後に届いた選択は受け付けない
            is SessionState.Opening, SessionState.Away -> return
        }
        // 派生インデックスを待つ間に消えた・隠したプロファイルのアプリは開かない
        if (app.profileSerial !in visibleSerials()) return
        val accepted = deps.timing.now()
        val request = openRequest(app)
        val label = labelOf(app) ?: app.packageName
        val at = deps.clock()
        val decision = decide(request)
        val opening = SessionState.Opening(screen)
        enter(opening)
        invalidateReading()
        // 今出している前の通知は、この画面で出し終えたものとして消費する。保留に入ると画面から消え、閉じたときにも消費されないため。
        // 今回の起動で生じる通知だけを、次の検索に残す
        state.value.notices.filter { it.id !in undoing }.forEach {
            dismissed += it.id
            records.consumeNotice(it.id)
        }
        noticesDeferred = true
        publish()
        val prepared = deps.launcher.prepare(app)
        deps.appScope.launch {
            val result =
                if (prepared.recordsChoice) {
                    val labels = decision.rescues.associateWith { label }
                    records.submit(RecordsRequest.Open(decision, app, at, labels)).await()
                } else {
                    null
                }
            // 一時停止中の要求は保存しないので、前の失敗の通知を変えない
            if (prepared.recordsChoice) deps.openRecordFailed.value = result !is RecordsResult.Success
            deps.timing.launchRequested(accepted, recorded = prepared.recordsChoice)
            val launched = prepared.launch()
            if (launched) {
                (result as? RecordsResult.Success)?.notices?.lastOrNull()?.let {
                    deps.messages.show(UserMessage.RescueLearned(it.pair.query.value, it.label))
                }
            } else {
                // 保存済みの選択は残す。後の選択や消去を、失敗の巻き戻しで上書きしないため
                deps.messages.show(UserMessage.LaunchFailed(label))
                deps.index.requestSync()
            }
            settle(opening, launched)
        }
    }

    // 受理した起動 [opening] が終わった。OS へ渡す最中にも呼び直されうるので、まだ同じ起動の途中かを、移る直前に確かめる
    private fun settle(
        opening: SessionState.Opening,
        launched: Boolean,
    ) {
        if (session !== opening) return
        when {
            // 非表示中はセッションを始めず、復帰時の onScreenStarted で入力と読みの要求を再開する
            !screenStarted -> leave()

            launched -> enter(SessionState.Opened)

            else -> startSession()
        }
        if (launched) finishes.tryEmit(opening.screen)
    }

    override fun onCleared() {
        cleared = true
        session = SessionState.Away
        tracker.closed()
        readingJob?.cancel()
        // 画面を閉じたら、出しかけの通知を消費する（作り直しではないので、次の画面に持ち越さない）
        state.value.notices
            .filter { it.id !in undoing }
            .forEach { records.consumeNotice(it.id) }
    }

    /** 今出している行のうち [app] の表示名。出していなければ null。 */
    internal fun labelOf(app: AppId): String? =
        when (val shown = content) {
            is SearchContent.Results -> shown.rows
            is SearchContent.Suggestions -> shown.recent + shown.frequent
            is SearchContent.AllApps -> shown.rows
            else -> emptyList()
        }.firstOrNull { it.app == app }?.label

    /** [app] を開くリクエスト。今出しているものから経路と、行を出した学習の組を決める。 */
    internal fun openRequest(app: AppId): OpenRequest {
        val route =
            when (content) {
                is SearchContent.AllApps -> OpenRoute.ALL_APPS
                is SearchContent.Suggestions -> OpenRoute.SUGGESTION
                else -> OpenRoute.SEARCH_RESULT
            }
        val learned = (content as? SearchContent.Results)?.rows?.firstOrNull { it.app == app }?.let(::learnedPairOf)
        return OpenRequest(app, route, query, learnedPair = learned)
    }

    /** [row] に「この検索語では表示しない」を選んだときの組: 今の検索語の厳密形と、行のアプリ（R4 の非表示設定は厳密形が等しいときだけ効く）。 */
    internal fun suppressionOf(row: ResultRow): LearnedPair = LearnedPair(SearchQuery.of(query).strict, row.app)

    /** [row] を出した学習の組。学習のキーで出ていなければ null。今の検索語でなく、当たった学習の語（前方一致なら長いほう）を消す。 */
    internal fun learnedPairOf(row: ResultRow): LearnedPair? =
        row.reason?.takeIf { it.keyKind == SearchKeyKind.LEARNED }?.let { LearnedPair(it.matchedText, row.app) }

    // 選んだ時点で判定を固定する。使った学習の組（前方一致・ローマ字で当たった元の語）は、判定にない情報なので押した行から足す
    private fun decide(request: OpenRequest): LearningDecision =
        tracker
            .opened(deps.clock(), request.app, request.route.learning, request.query)
            .copy(used = request.learnedPair)

    private val searching: Boolean get() = session == SessionState.Searching

    // 状態を移す。並びを止めていた間に届いた記録は、ここで反映する。反映したら true（出し直しは呼び出し側が 1 回だけ行う）
    private fun enter(next: SessionState): Boolean {
        session = next
        return adoptRecords()
    }

    private fun leave() {
        tracker.closed()
        invalidateReading()
        if (enter(SessionState.Away)) refresh()
    }

    private fun startSession() {
        enter(SessionState.Searching)
        if (showingAllApps) tracker.allAppsShown(deps.clock())
        refresh()
    }

    private fun report(result: RecordsResult) {
        if (result is RecordsResult.Failure) deps.messages.show(UserMessage.RecordsFailed(result.reason))
    }

    private fun onRecords(next: RecordsState) {
        recordsState = next
        if (adoptRecords()) refresh() else publish()
    }

    // 最新の記録を並びと候補に反映する。並びを止めている間は何もせず、止めない状態に移るとき（enter）に改めて呼ぶ。変わったら true
    private fun adoptRecords(): Boolean {
        if (session.holdsOrder) return false
        val nextLearning = learningOf(recordsState)
        val nextHistory = historyOf(recordsState)
        val learningChanged = nextLearning.records != learning.records
        val historyChanged = nextHistory.records != history.records
        learning = nextLearning
        history = nextHistory
        // 順位の信号は学習も使うので、派生の完成を待たずに今の学習で作り直す
        if (learningChanged || historyChanged) updateSignals()
        // 起動の記録だけの変化では、派生インデックスを作り直さない
        if (learningChanged) requestDerivation()
        return learningChanged || historyChanged
    }

    private fun onProfiles(next: Profiles) {
        if (next == profiles) return
        val workChanged = next.work != profiles.work || next.own != profiles.own
        profiles = next
        if (workChanged) {
            if (!showsProfileSwitch) profileTab = ProfileTab.PERSONAL
            requestDerivation()
            refresh()
        } else {
            publish()
        }
    }

    private fun onSettings(next: Settings) {
        if (next == settings) return
        val modeChanged = next.search.workProfileMode != settings.search.workProfileMode
        settings = next
        if (modeChanged) {
            if (next.search.workProfileMode != WorkProfileMode.SWITCH) profileTab = ProfileTab.PERSONAL
            requestDerivation()
            refresh()
        } else {
            publish()
        }
    }

    // アクターの状態とスナップショットだけの変化では照合をやり直さない。準備の状態が変わったときだけ出し直す
    private fun onIndexState() {
        if (nextIndexWait() != indexWait) refresh() else publish()
    }

    private fun nextIndexWait(): SearchContent? {
        val status = deps.index.status.value
        val next = indexWaitOf(status, deps.index.snapshot.value, hasIndex, profiles.own, workProfileMode)
        // 最初の作成で公開したスナップショットから照合の索引を作る間は、「作っています」のまま出す（結果の直前に文が一瞬替わらないため）
        val building = SearchContent.Waiting(WaitReason.BUILDING_INDEX)
        val stillBuilding = status.loaded && indexWait == building && next == SearchContent.Waiting(WaitReason.LOADING_INDEX)
        return if (stillBuilding) building else next
    }

    private fun currentInput(): DerivationInput =
        DerivationInput(deps.index.searchIndex.value, learning, profiles.own, profiles.work, workProfileMode)

    private fun requestDerivation() {
        derivationInputs.value = currentInput()
    }

    private fun applyDerived(built: DerivedIndexes) {
        // 届くまでの間に入力が変わっていたら、古い結果を採らない（次の完成を待つ）
        if (cleared || built.input != currentInput()) return
        derived = built
        updateSignals()
        refresh()
        if (built.input.index.size > 0) deps.timing.searchReady()
    }

    private fun updateSignals() {
        val built = derived ?: return
        val signals = history.asRankingSignals(deps.clock(), learning)
        personalEngine = SearchEngine(built.personal, signals = signals)
        workEngine = SearchEngine(built.work, signals = signals)
    }

    private val workProfileMode: WorkProfileMode get() = settings.search.workProfileMode

    private val showsProfileSwitch: Boolean get() = profiles.work.isNotEmpty() && workProfileMode == WorkProfileMode.SWITCH

    private val workPausedVisible: Boolean get() =
        profiles.workPaused &&
            when (workProfileMode) {
                WorkProfileMode.SWITCH -> profileTab == ProfileTab.WORK
                WorkProfileMode.MIXED -> profiles.work.isNotEmpty()
                WorkProfileMode.HIDDEN -> false
            }

    private val hasIndex: Boolean get() = (derived?.input?.index?.size ?: 0) > 0

    // 今のプロファイルと設定で出してよい番号。派生インデックスの完成を待たずに、行と起動の受付に効かせる
    private fun visibleSerials(): Set<Long> =
        if (profileTab == ProfileTab.WORK && showsProfileSwitch) {
            profiles.work
        } else {
            IndexDeriver.personalSerials(profiles.own, profiles.work, workProfileMode)
        }

    private val selectedIndex: SearchIndex get() =
        derived?.let { if (profileTab == ProfileTab.WORK) it.work else it.personal } ?: SearchIndex.EMPTY

    private val selectedEngine: SearchEngine get() = if (profileTab == ProfileTab.WORK) workEngine else personalEngine

    // 「仕事用に N 件」を数える照合。切り替えを出していて、個人用を見ているときだけ
    private val hintEngine: SearchEngine? get() = workEngine.takeIf { profileTab == ProfileTab.PERSONAL && showsProfileSwitch }

    // typed: 検索語を打ったときだけ true。索引・記録・タブ・読みの更新による出し直しは、学習の入力の時刻を進めない
    private fun refresh(typed: Boolean = false) {
        if (cleared) return
        wantedReading = null
        content = computeContent(typed)
        publish()
        if (query.isNotEmpty() && (content is SearchContent.Results || content is SearchContent.NoMatch)) deps.timing.firstResultShown()
        // 出してから読みをリクエストする（読みがすぐ終わる Dispatcher でも、表記だけの結果で読みの結果を上書きしないため）
        wantedReading?.let { (raw, searchQuery) -> startReading(raw, searchQuery) }
    }

    private fun computeContent(typed: Boolean): SearchContent {
        val wait = nextIndexWait().also { indexWait = it }
        if (showingAllApps) return wait ?: allApps()
        val raw = query
        val searchQuery = SearchQuery.of(raw)
        if (searchQuery.isEmpty) return (wait ?: suggestions()).also { recordShown(it, typed) }
        val hint = hintEngine
        // どちらの照合対象にもアプリがなければ、読みを付けても一致は増えない
        if (wait == null && selectedIndex.size == 0 && (hint == null || (derived?.work?.size ?: 0) == 0)) {
            return SearchContent.NoMatch().also { recordShown(it, typed) }
        }
        val refined = reading?.takeIf { it.first == raw }?.second
        // 検索中でなければ読みを調べないので、待っているとも言わない
        val waiting = searching && searchQuery.needsReading && refined == null
        val shown = contentOf(selectedEngine.search(refined ?: searchQuery), hint, refined ?: searchQuery, waiting, wait)
        recordShown(shown, typed)
        if (waiting) wantedReading = raw to searchQuery
        return shown
    }

    // 読みは検索語だけの関数なので、検索語で確かめれば足りる。当てるときは refresh が最新の入力で照合し直す
    private fun startReading(
        raw: String,
        searchQuery: SearchQuery,
    ) {
        if (readingFor == raw && readingJob?.isActive == true) return
        readingJob?.cancel()
        readingFor = raw
        readingJob =
            viewModelScope.launch {
                val refined =
                    withContext(deps.readingDispatcher) {
                        try {
                            searchQuery.withReading(deps.analyzer)
                        } catch (e: RuntimeException) {
                            // 辞書が読めなくても、表記のままの結果を出す
                            Log.w(TAG, "検索語に読みを付けられなかった: ${e.javaClass.simpleName}")
                            searchQuery
                        }
                    }
                // 待つ間に検索語が変わった・セッションが終わったなら当てない
                if (query != raw || !searching || cleared) return@launch
                reading = raw to refined
                refresh()
            }
    }

    private fun invalidateReading() {
        readingJob?.cancel()
        readingJob = null
        readingFor = null
    }

    // 今の検索語と、上位の「見えていた」分を学習のセッションに送る。すべてのアプリの一覧は検索語の結果でないので送らない
    private fun recordShown(
        shown: SearchContent,
        typed: Boolean,
    ) {
        if (!searching || shown is SearchContent.AllApps) return
        val visible =
            (shown as? SearchContent.Results)
                ?.rows
                .orEmpty()
                .take(learningConfig.visibleCount(rowCapacity))
                .map { it.app }
        if (typed) tracker.queryShown(deps.clock(), query, visible) else tracker.resultsShown(deps.clock(), query, visible)
    }

    private fun contentOf(
        results: List<SearchResult>,
        hint: SearchEngine?,
        searchQuery: SearchQuery,
        waitingForReading: Boolean,
        indexWait: SearchContent?,
    ): SearchContent {
        val allowed = visibleSerials()
        val rows = results.filter { it.app.profileSerial in allowed }.map { it.toRow() }
        return when {
            rows.isNotEmpty() -> {
                SearchContent.Results(rows)
            }

            indexWait != null -> {
                indexWait
            }

            waitingForReading -> {
                SearchContent.Waiting(WaitReason.READING)
            }

            else -> {
                val work = profiles.work
                SearchContent.NoMatch(workMatches = hint?.search(searchQuery)?.count { it.app.profileSerial in work } ?: 0)
            }
        }
    }

    private fun suggestions(): SearchContent {
        val allowed = visibleSerials()
        val suggestions = history.suggestions(selectedIndex)
        return SearchContent.Suggestions(
            suggestions.recent.filter { it.id.profileSerial in allowed }.map { it.toRow() },
            suggestions.frequent.filter { it.id.profileSerial in allowed }.map { it.toRow() },
        )
    }

    private fun allApps(): SearchContent {
        val target = selectedIndex
        val allowed = visibleSerials()
        val list =
            nameOrderCache?.takeIf { it.first === target }?.second ?: run {
                val ordered = target.inNameOrder()
                val sections = ArrayList<AllAppsSection>()
                ordered.forEachIndexed { row, entry ->
                    if (sections.lastOrNull()?.label != entry.section) sections += AllAppsSection(entry.section, row)
                }
                SearchContent.AllApps(ordered.map { it.app.toRow() }, sections).also { nameOrderCache = target to it }
            }
        if (list.rows.all { it.app.profileSerial in allowed }) return list
        // 派生インデックスの完成を待つ間だけ、出してはいけない行を除いて頭文字インデックスを作り直す
        val rows = list.rows.filter { it.app.profileSerial in allowed }
        val sections = ArrayList<AllAppsSection>()
        val sectionOf = list.sectionOfRows()
        rows.forEachIndexed { row, item ->
            val label = sectionOf.getValue(item.app)
            if (sections.lastOrNull()?.label != label) sections += AllAppsSection(label, row)
        }
        return SearchContent.AllApps(rows, sections)
    }

    private fun SearchContent.AllApps.sectionOfRows(): Map<AppId, String> {
        val result = HashMap<AppId, String>()
        sections.forEachIndexed { i, section ->
            val end = sections.getOrNull(i + 1)?.firstRow ?: rows.size
            for (row in section.firstRow until end) result[rows[row].app] = section.label
        }
        return result
    }

    private fun publish() {
        if (cleared) return
        val notices =
            if (noticesDeferred) {
                emptyList()
            } else {
                recordsState.notices.filter { it.id !in undoing && it.id !in dismissed }
            }
        val status = deps.index.status.value
        val snapshot = deps.index.snapshot.value
        state.value =
            SearchUiState(
                query = query,
                content = content,
                showingAllApps = showingAllApps,
                profileSwitch = if (showsProfileSwitch) ProfileSwitch(profileTab, profiles.workPaused) else null,
                workPausedNotice = workPausedVisible,
                searchBarOnTop = settings.search.searchBarPosition == SearchBarPosition.TOP,
                showReasons = settings.search.showReasons,
                onboardingShown = !settings.onboardingDismissed,
                notices = notices,
                indexNotice =
                    IndexNotice.of(
                        status,
                        snapshot.listings,
                        deps.index.searchIndex.value.size > 0,
                        profiles.own,
                        workProfileMode,
                    ),
                openRecordFailed = deps.openRecordFailed.value,
                recordsRebuilt = rebuiltShown,
                focusKey = focusKey,
            )
    }

    // 混ぜて出すときだけ、仕事用の行にフラグを付ける。切り替えで仕事用を選んでいる間は全部が仕事用なので、読み上げを冗長にしない
    private fun isMixedWork(app: AppId): Boolean = workProfileMode == WorkProfileMode.MIXED && app.profileSerial in profiles.work

    private fun SearchResult.toRow(): ResultRow =
        ResultRow(app, label, reason.takeUnless { it.keyKind == SearchKeyKind.NAME }, isMixedWork(app))

    private fun IndexedApp.toRow(): ResultRow = ResultRow(id, label, isWork = isMixedWork(id))

    private companion object {
        const val TAG = "PiuSearch"
        const val KEY_QUERY = "query"

        fun learningOf(state: RecordsState): LearnedMemory = state.records?.learned ?: LearnedMemory.EMPTY

        fun historyOf(state: RecordsState): LaunchHistory = state.records?.launches ?: LaunchHistory.EMPTY
    }
}
