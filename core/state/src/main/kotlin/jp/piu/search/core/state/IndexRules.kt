// SPDX-License-Identifier: Apache-2.0

package jp.piu.search.core.state

import jp.piu.search.core.search.AppEntry
import jp.piu.search.core.search.AppId
import jp.piu.search.core.search.GenreId
import jp.piu.search.core.search.KeyForm
import jp.piu.search.core.search.SearchKey
import jp.piu.search.core.search.SearchKeyKind
import jp.piu.search.core.text.TextNormalizer
import java.text.Normalizer

/**
 * 索引の同期の規則（変更検知キーによるメモ化）。端末に触れず、渡された観測情報と結果だけで決める純粋な関数。
 *
 * 同期 1 回は次の順に進む。端末からの情報取得と検索キー生成は呼ぶ側が工程の間で行う。
 * 1. [plan]: 以前のスナップショット・観測情報・環境・未適用のパッケージ変更通知から、作り直すプロファイル別パッケージ・検索キーだけを再生成するもの・削除するものを決める。→ アプリ情報とジャンルを取得する
 * 2. [prepare]: 取得結果を受け、生成器にリクエストする起動用 Activity（[PreparedSync.jobs]）を決める。→ 検索キーを生成する
 * 3. [apply]: [prepare] の結果と生成結果から次のスナップショットを作る
 *
 * プロファイル別パッケージ単位で全工程成功時のみ更新する。アプリ情報の取得と検索キーの生成がすべて成功したものだけ、現在の有効データ（[Current]）を置き換える。
 * 実際の失敗が 1 つでもあれば、現在の有効データは以前の値を丸ごと保持し、直近の試行記録（[Attempt]）にだけ現在の変更検知キーと取得・生成エラーを書く。
 * 処理工程ごとに取得できた分だけを採用すると、失敗した工程の古いデータと新しいデータが混ざる組み合わせが増え、不整合が残ったため。
 *
 * 更新と不在による削除は、一覧とアプリ情報の両方が有効なプロファイルにだけ適用する。ほかのプロファイルのプロファイル別パッケージは以前のスナップショットのまま保持し、
 * 変更検知キーが古いまま残るので、取得可能になった同期で [plan] が拾う。
 */
public object IndexRules {
    /**
     * 同期 1 回の計画を作る。
     *
     * @param previous 以前のスナップショット
     * @param observation 一覧取得時点の観測情報
     * @param env 現在の環境
     * @param notices 未適用のパッケージ変更通知（同期を始めた時点の分）
     * @param userSerials 通知元のユーザーの識別子 → シリアル番号。受信時点で番号が分からなかったパッケージ変更通知の解決に使う
     */
    public fun plan(
        previous: IndexSnapshot,
        observation: DeviceObservation,
        env: Environment,
        notices: Collection<Notice> = emptyList(),
        userSerials: Map<Int, Long> = emptyMap(),
    ): SyncPlan {
        // スナップショットは作った後に変えないので、呼ぶ側のコレクションを入れ子までコピーする。呼ぶ側が後で中身を変えても、公開したスナップショットと次の計画は変わらない
        val frozen = observation.frozen()
        val noticeTargets =
            notices.associate { notice ->
                notice.seq to (notice.profileSerial ?: userSerials[notice.userHandle])?.let { PackageKey(it, notice.packageName) }
            }
        val noticed = noticeTargets.values.filterNotNullTo(HashSet())
        val reads = LinkedHashMap<PackageKey, MaterialJob>()
        val keys = LinkedHashSet<PackageKey>()
        val genreTargets = ArrayList<AppId>()
        val removals = previous.packages.keys.filterTo(HashSet()) { it.profileSerial in frozen.removedProfiles }
        for ((serial, listing) in frozen.profiles.toSortedMap()) {
            if (serial in frozen.removedProfiles || listing.status != ListingStatus.COMPLETE) continue
            for ((name, observed) in listing.packages.toSortedMap()) {
                val key = PackageKey(serial, name)
                observed.entries.sorted().mapTo(genreTargets) { AppId(name, it, serial) }
                val attempt = previous.packages[key]?.attempt
                val reasons = readReasons(attempt, observed, env, key in noticed)
                if (reasons.isNotEmpty()) {
                    reads[key] = MaterialJob(key, reasons, auxiliary = !observed.archived)
                } else if (checkNotNull(attempt).derivedKey != DerivedKey.of(env)) {
                    keys += key
                }
            }
            previous.packages.keys.filterTo(removals) { it.profileSerial == serial && it.packageName !in listing.packages }
        }
        val profileReads = reads.values.groupBy { it.key.profileSerial }.mapValues { (serial, jobs) -> ProfileReadRequest(serial, jobs) }
        return SyncPlan(reads, profileReads, keys, removals, GenreRequest(genreTargets), noticeTargets, previous, frozen, env)
    }

    /**
     * アプリ情報の取得結果を受け、検索キー生成を待つ形にする。生成器にリクエストする起動用 Activity は [PreparedSync.jobs]。
     *
     * 作り直すプロファイル別パッケージは、取得が成功したならすべての起動用 Activity を生成器にリクエストし、実際の失敗なら何もリクエストしない（以前の状態を保持するため）。
     * 読み取り前後で変更検知キーが変わったものは `ENTRY` の [Failure.CHANGED_DURING_READ] とする。検索キーだけを再生成するものは、現在の有効データのアプリ情報から生成する。
     * 適用対象外のプロファイルのプロファイル別パッケージは扱わない。
     *
     * 結果は、プロファイルとプロファイル別パッケージが計画のリクエストとちょうど一致するものだけを受ける。リクエストしなかったプロファイルの結果・同じプロファイルの結果の重複・
     * プロファイル別パッケージの結果の不足・追加のアプリ情報をリクエストしていないものへの追加のアプリ情報・一覧の起動用 Activity の分そろわない表示名は、呼ぶ側の誤りとして [IllegalArgumentException] で止める。
     *
     * @param plan [plan] の結果
     * @param reads アプリ情報の取得結果。[SyncPlan.profileReads] のリクエストごとにちょうど 1 つ（読めなかった結果もリクエストを持つ）
     * @param today 取得・生成エラーの日付（UTC の `YYYY-MM-DD`）
     */
    public fun prepare(
        plan: SyncPlan,
        reads: Collection<ProfileReads>,
        today: String,
    ): PreparedSync {
        val requests = plan.profileReads.values
        require(reads.size == requests.size && reads.map { it.request.serial }.toSet() == plan.profileReads.keys) { "取得結果がリクエストと一致しない" }
        val frozenReads = reads.associate { it.request.serial to it.frozen() }
        // プロファイル別パッケージ → 結果。読めたプロファイルは、リクエストした分がちょうどそろう
        val byKey = HashMap<PackageKey, MaterialRead>()
        for (profile in frozenReads.values) {
            if (!profile.complete) continue
            val asked =
                plan.profileReads
                    .getValue(profile.request.serial)
                    .jobs
                    .map { it.key }
            require(
                profile.packages.size == asked.size && profile.packages.keys
                    .map { it.key }
                    .toSet() == asked.toSet(),
            ) {
                "アプリ情報の取得結果がリクエストと一致しない: プロファイル ${profile.request.serial}"
            }
            profile.packages.forEach { (job, read) -> byKey[job.key] = read }
        }
        val statuses = statuses(plan, frozenReads)
        val applicable = { key: PackageKey -> statuses[key.profileSerial] == ListingStatus.COMPLETE }
        val packages = LinkedHashMap<PackageKey, PreparedPackage>()
        for ((key, job) in plan.reads) {
            if (!applicable(key)) continue
            packages[key] = rebuild(key, observed(plan, key), job, byKey.getValue(key), plan.env)
        }
        for (key in plan.keys) {
            if (!applicable(key)) continue
            val current = checkNotNull(plan.previous.packages[key]?.current) { "現在の有効データがないプロファイル別パッケージの検索キーだけを生成しようとした: $key" }
            val materials = Materials(current.materialKey, current.labels, current.localized, current.signerDns)
            packages[key] = PreparedPackage(key, observed(plan, key), read = false, retryOnly = false, materials, null, emptyMap())
        }
        return PreparedSync(plan, statuses, today, packages)
    }

    /**
     * 次のスナップショットを作る。
     *
     * @param prepared [prepare] の結果
     * @param genres ジャンルの問い合わせ結果。リクエストした起動用 Activity（[SyncPlan.genres]）以外のジャンルがあれば止まる
     * @param built 生成器の結果。[PreparedSync.jobs] のすべての起動用 Activity の分がちょうどそろう
     */
    public fun apply(
        prepared: PreparedSync,
        genres: GenreResult,
        built: Map<KeyJob, KeyOutcome>,
    ): SyncOutcome {
        require(
            built.keys == prepared.jobs.toSet(),
        ) { "検索キー生成の結果がリクエストと一致しない: ${built.keys - prepared.jobs.toSet()} ${prepared.jobs - built.keys}" }
        val plan = prepared.plan
        val genreResult = genres.frozen()
        if (genreResult is GenreResult.Found) {
            require(plan.genres.targets.containsAll(genreResult.byEntry.keys)) { "リクエストしていない起動用 Activity のジャンル" }
        }
        val previous = plan.previous
        val observation = plan.observation
        val statuses = prepared.statuses
        val valid = prepared.appliedProfiles
        val outcomes = built.frozen()
        val removed = observation.removedProfiles
        val next = LinkedHashMap(previous.packages)
        val staleIcons = HashSet<PackageKey>()
        for (key in plan.removals) {
            if (key.profileSerial in removed || key.profileSerial in valid) {
                next.remove(key)
                staleIcons += key
            }
        }
        for (serial in valid.sorted()) {
            for ((name, observed) in checkNotNull(observation.profiles[serial]).packages) {
                val key = PackageKey(serial, name)
                val prev = previous.packages[key]
                val pkg = prepared.packages[key]
                if (pkg?.read == true) staleIcons += key
                val state =
                    pkg?.let { settle(it, prev, outcomes, plan.env, prepared.today) } ?: checkNotNull(prev).copy(observed = observed)
                next[key] = state.copy(genres = genresOf(key, observed, prev?.genres.orEmpty(), genreResult))
            }
        }
        val listings = (previous.listings + statuses).filterKeys { it !in removed }
        val consumable =
            plan.noticeTargets
                .filterValues { it != null && (it.profileSerial in valid || it.profileSerial in removed) }
                .keys
        return SyncOutcome(IndexSnapshot(next, listings), valid, consumable, staleIcons)
    }

    // プロファイルごとの判定（消えたプロファイルは除く）。一覧の状態・更新・削除・パッケージ変更通知の消費は、すべてこれだけから決める。
    // 一覧が最後まで読めて、アプリ情報を取得したなら読み終えた後も読めたプロファイルだけが COMPLETE
    private fun statuses(
        plan: SyncPlan,
        reads: Map<Long, ProfileReads>,
    ): Map<Long, ListingStatus> =
        plan.observation.profiles
            .filterKeys { it !in plan.observation.removedProfiles }
            .mapValues { (serial, listing) ->
                if (listing.status == ListingStatus.COMPLETE) reads[serial]?.status ?: ListingStatus.COMPLETE else listing.status
            }

    // 比べるのは直近の試行記録の変更検知キー（現在の有効データのキーではない）。失敗しても試したキーは現在の値になるので、同じキーでは読み直さない
    private fun readReasons(
        attempt: Attempt?,
        observed: PackageObservation,
        env: Environment,
        noticed: Boolean,
    ): Set<ReadReason> {
        if (attempt == null) return setOf(ReadReason.MISSING)
        val reasons = HashSet<ReadReason>()
        val issue = attempt.issue
        if (attempt.materialKey != MaterialKey.of(observed, env)) reasons += ReadReason.KEY_CHANGED
        if (noticed) reasons += ReadReason.NOTICE
        if (attempt.retry) reasons += ReadReason.RETRY
        // バージョンが変われば、取得・生成エラーのあるプロファイル別パッケージは KEYS だけのエラーでもアプリ情報の取得からやり直す。バージョン更新はまれで、キーだけを再生成する経路を残すと規則が増えるため
        if (issue != null && issue.version != env.appVersion) reasons += ReadReason.VERSION
        if (issue != null && attempt.derivedKey != DerivedKey.of(env)) reasons += ReadReason.DERIVED_CHANGED
        // 再起動回数が取得できない端末では読み直さない。プロセスがない間の更新の見落としはパッケージ変更通知に頼る
        if (observed.keyless && env.bootCount != null && attempt.bootCount != env.bootCount) reasons += ReadReason.BOOT
        return reasons
    }

    private fun observed(
        plan: SyncPlan,
        key: PackageKey,
    ): PackageObservation =
        checkNotNull(
            plan.observation.profiles[key.profileSerial]
                ?.packages
                ?.get(key.packageName),
        ) { "一覧にないプロファイル別パッケージ: $key" }

    // 一覧取得時点で変更検知キーがなければ前後を比べない（片方がない比較では差し替わったかを判定できない）
    private fun changedDuringRead(
        observed: PackageObservation,
        read: MaterialRead,
    ): Boolean {
        val apkMoved = observed.apkKey != null && (read.before.apkKey != observed.apkKey || read.after.apkKey != observed.apkKey)
        val timeMoved =
            observed.updatedAt != null && (read.before.updatedAt != observed.updatedAt || read.after.updatedAt != observed.updatedAt)
        return apkMoved || timeMoved
    }

    private fun rebuild(
        key: PackageKey,
        observed: PackageObservation,
        job: MaterialJob,
        read: MaterialRead,
        env: Environment,
    ): PreparedPackage {
        fun failed(
            stage: Stage,
            failure: Failure,
            labels: Map<String, String>,
        ) = PreparedPackage(key, observed, read = true, job.retryOnly, null, stage to failure, labels)
        // 読み取り中に差し替わったなら、処理工程の失敗より先に扱う（差し替わった APK の同一条件エラーを確定せず、再試行するため）
        if (changedDuringRead(observed, read)) {
            val labels = (read as? MaterialRead.Read)?.labels ?: (read as MaterialRead.Failed).labels
            return failed(Stage.ENTRY, Failure(Failure.CHANGED_DURING_READ, IssueCategory.TRANSIENT), labels)
        }
        return when (read) {
            is MaterialRead.Failed -> {
                require(read.stage != Stage.KEYS) { "アプリ情報の取得失敗に KEYS の処理工程が指定された: $key" }
                failed(read.stage, read.failure, read.labels)
            }

            is MaterialRead.Read -> {
                // アーカイブ済みに追加のアプリ情報が来たら、別のリクエストの結果か読み取り処理の誤り。採用すると APK のないプロファイル別パッケージに古い提供元が付く
                require(job.auxiliary || (read.localized.isEmpty() && read.signerDns.isEmpty())) { "追加のアプリ情報をリクエストしていない対象に追加情報がある: $key" }
                // 表示名の不足した成功を受けると、パッケージ名のキーを現在の変更検知キーで確定し、次の同期で読み直さない
                require(read.labels.keys == observed.entries) { "表示名が一覧の起動用 Activity と一致しない: $key ${read.labels.keys} ${observed.entries}" }
                val localized = read.localized.filter { (entry, names) -> entry in observed.entries && names.isNotEmpty() }
                val materials = Materials(MaterialKey.of(observed, env), read.labels, localized, read.signerDns)
                PreparedPackage(key, observed, read = true, job.retryOnly, materials, null, read.labels)
            }
        }
    }

    // 全工程が成功したプロファイル別パッケージだけ現在の有効データを置き換える。失敗したものは以前の値を保持し、一覧から消えた起動用 Activity だけを削除する
    // （消えた起動用 Activity が後で戻ったとき、以前の APK の提供元などのキーを復活させないため）。有効データのない起動用 Activity はフォールバック用の表示名で出す:
    // この回に取得できた表示名、なければ一覧に残り続けた起動用 Activity の前回のフォールバック表示名、それもなければパッケージ名。直近の試行記録には現在の変更検知キーと
    // 取得・生成エラーを書く。再試行フラグは、一時的な失敗で、再試行だけがきっかけの回でなければ立てる
    private fun settle(
        pkg: PreparedPackage,
        prev: PackageState?,
        outcomes: Map<KeyJob, KeyOutcome>,
        env: Environment,
        today: String,
    ): PackageState {
        val built = pkg.jobs.mapValues { outcomes.getValue(it.value) }
        val keyFailure = built.values.firstNotNullOfOrNull { (it as? KeyOutcome.Failed)?.failure }
        val failed = pkg.failed ?: keyFailure?.let { Stage.KEYS to it }
        val materials = pkg.materials
        val entries = pkg.observed.entries
        val current =
            if (failed == null && materials != null) {
                Current(
                    materials.key,
                    DerivedKey.of(env),
                    materials.labels,
                    materials.localized,
                    materials.signerDns,
                    built.mapValues { (it.value as KeyOutcome.Built).keys },
                )
            } else {
                prev?.current?.let { c ->
                    c.copy(labels = c.labels.filterKeys { it in entries }, keysByEntry = c.keysByEntry.filterKeys { it in entries })
                }
            }
        val substitutes =
            (entries - current?.labels?.keys.orEmpty()).associateWith {
                pkg.fallbackLabels[it] ?: prev?.substitutes?.get(it) ?: pkg.key.packageName
            }
        val attempt =
            Attempt(
                materialKey = MaterialKey.of(pkg.observed, env),
                derivedKey = DerivedKey.of(env),
                bootCount = if (pkg.read) env.bootCount else checkNotNull(prev).attempt.bootCount,
                issue =
                    failed?.let { (stage, failure) ->
                        Issue(stage, failure, env.appVersion, prev?.attempt?.issue?.firstFailedOn ?: today, today)
                    },
                retry = failed?.second?.category == IssueCategory.TRANSIENT && !pkg.retryOnly,
            )
        return PackageState(pkg.key, pkg.observed, current, substitutes, attempt, prev?.genres.orEmpty())
    }

    // ジャンルは「該当データなし（正常）」と「失敗」を分ける。失敗した回は既存のジャンルを保持する（新しい起動用 Activity はジャンルなし）
    private fun genresOf(
        key: PackageKey,
        observed: PackageObservation,
        previous: Map<String, List<GenreId>>,
        genres: GenreResult,
    ): Map<String, List<GenreId>> =
        observed.entries
            .associateWith { entry ->
                when (genres) {
                    is GenreResult.Found -> genres.byEntry[AppId(key.packageName, entry, key.profileSerial)].orEmpty()
                    is GenreResult.Failed -> previous[entry].orEmpty()
                }
            }.filterValues { it.isNotEmpty() }

    private fun DeviceObservation.frozen(): DeviceObservation =
        DeviceObservation(
            profiles.mapValues { (_, listing) ->
                listing.copy(packages = listing.packages.mapValues { (_, o) -> o.copy(entries = o.entries.toSet()) })
            },
            removedProfiles.toSet(),
        )

    private fun ProfileReads.frozen(): ProfileReads =
        let { profile ->
            profile.copy(
                packages =
                    profile.packages.mapValues { (_, read) ->
                        when (read) {
                            is MaterialRead.Read -> {
                                read.copy(
                                    labels = read.labels.toMap(),
                                    localized = read.localized.mapValues { it.value.toList() },
                                    signerDns = read.signerDns.toList(),
                                )
                            }

                            is MaterialRead.Failed -> {
                                read.copy(labels = read.labels.toMap())
                            }
                        }
                    },
            )
        }

    // キーの単語境界リストまでコピーする（外側のリストだけをコピーすると、呼ぶ側の変更が公開したスナップショットに及ぶ）
    @JvmName("frozenOutcomes")
    private fun Map<KeyJob, KeyOutcome>.frozen(): Map<KeyJob, KeyOutcome> =
        mapValues { (_, outcome) ->
            when (outcome) {
                is KeyOutcome.Built -> KeyOutcome.Built(outcome.keys.map { it.copy(wordStarts = it.wordStarts.toList()) })
                is KeyOutcome.Failed -> outcome
            }
        }

    private fun GenreResult.frozen(): GenreResult =
        when (this) {
            is GenreResult.Found -> GenreResult.Found(request, byEntry.mapValues { it.value.toList() })
            is GenreResult.Failed -> this
        }
}

/** 作り直しのアプリ情報（取得できた回の値か、検索キーだけを再生成する回の現在の有効データ）。 */
internal class Materials(
    val key: MaterialKey,
    val labels: Map<String, String>,
    val localized: Map<String, List<String>>,
    val signerDns: List<String>,
)

/** 結果を待つプロファイル別パッケージ 1 つ。[materials] は取得が成功したか検索キーだけを再生成するもので、[failed] は取得の実際の失敗。 */
@Suppress("LongParameterList")
internal class PreparedPackage(
    val key: PackageKey,
    val observed: PackageObservation,
    val read: Boolean,
    val retryOnly: Boolean,
    val materials: Materials?,
    val failed: Pair<Stage, Failure>?,
    val fallbackLabels: Map<String, String>,
) {
    /** 起動用 Activity → 生成器へのリクエスト。取得が失敗したプロファイル別パッケージは空。 */
    val jobs: Map<String, KeyJob> =
        materials
            ?.labels
            ?.keys
            ?.sorted()
            ?.associateWith { entry ->
                KeyJob(
                    AppEntry(
                        AppId(key.packageName, entry, key.profileSerial),
                        materials.labels.getValue(entry),
                        localizedLabels = materials.localized[entry].orEmpty(),
                        signerNames = materials.signerDns,
                    ),
                )
            }.orEmpty()
}

/**
 * アプリ情報の取得結果を受け、検索キー生成を待つ同期 1 回（[IndexRules.prepare] の結果）。計画・アプリ情報と生成リクエストを 1 つに束ね、
 * [IndexRules.apply] がこれと生成結果だけを受け取るようにする（別々に渡すと、別の回のものを組み合わせても気づけないため）。
 */
public class PreparedSync internal constructor(
    internal val plan: SyncPlan,
    internal val statuses: Map<Long, ListingStatus>,
    internal val today: String,
    internal val packages: Map<PackageKey, PreparedPackage>,
) {
    /** 生成器にリクエストする起動用 Activity。 */
    public val jobs: List<KeyJob> = packages.values.flatMap { it.jobs.values }

    /** 一覧とアプリ情報の両方が有効で、結果を適用するプロファイル。 */
    public val appliedProfiles: Set<Long> = statuses.filterValues { it == ListingStatus.COMPLETE }.keys
}

/** 生成器を通さないフォールバック用の検索キー。読みを生成せず、表示名の厳密形と緩い形だけにする。 */
public object SubstituteKeys {
    /** 表示名 [label] のフォールバック用の検索キー。NFKC をかけてから正規化する。空なら空。 */
    public fun of(label: String): List<SearchKey> {
        val strict = TextNormalizer.strict(Normalizer.normalize(label, Normalizer.Form.NFKC))
        if (strict.isEmpty) return emptyList()
        val loose = TextNormalizer.loose(strict)
        return listOf(SearchKey(strict, SearchKeyKind.NAME)) +
            if (loose != strict) listOf(SearchKey(loose, SearchKeyKind.NAME, form = KeyForm.LOOSE)) else emptyList()
    }

    // フォールバック用の検索キー生成まで例外ならキー 0 個にする（起動用 Activity が索引にあれば再取得ループは止まる）
    internal fun orEmpty(label: String): List<SearchKey> =
        try {
            of(label)
        } catch (_: RuntimeException) {
            emptyList()
        }
}
