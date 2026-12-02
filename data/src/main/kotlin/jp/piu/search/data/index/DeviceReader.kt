// SPDX-License-Identifier: Apache-2.0

package jp.piu.search.data.index

import android.content.Context
import android.content.pm.PackageManager
import android.content.res.Resources
import android.os.Build
import android.os.UserHandle
import jp.piu.search.core.search.AppId
import jp.piu.search.core.state.DeviceObservation
import jp.piu.search.core.state.Failure
import jp.piu.search.core.state.GenreRequest
import jp.piu.search.core.state.GenreResult
import jp.piu.search.core.state.KeyObservation
import jp.piu.search.core.state.ListingStatus
import jp.piu.search.core.state.MaterialJob
import jp.piu.search.core.state.MaterialRead
import jp.piu.search.core.state.PackageKey
import jp.piu.search.core.state.PackageObservation
import jp.piu.search.core.state.ProfileListing
import jp.piu.search.core.state.ProfileReadRequest
import jp.piu.search.core.state.ProfileReads
import jp.piu.search.core.state.Stage
import jp.piu.search.data.ActivityStamp
import jp.piu.search.data.AndroidDeviceApps
import jp.piu.search.data.DeviceApps
import jp.piu.search.data.ExistingProfiles
import jp.piu.search.data.MaterialCauses
import jp.piu.search.data.MaterialStage
import jp.piu.search.data.PackageRead
import jp.piu.search.data.ProfileRead
import jp.piu.search.data.ProfileReadStatus
import jp.piu.search.data.ReadFailure
import jp.piu.search.core.state.IssueCategory as StateCategory
import jp.piu.search.data.PackageKey as StoredKey

/**
 * 同期 1 回の、読み取り処理が観測する環境。
 *
 * @property locale 端末の言語（`LocaleList.toLanguageTags` の形）
 * @property osBuild OS のビルド
 * @property bootCount 再起動の回数（`Settings.Global.BOOT_COUNT`）。取れなければ null
 */
public data class DeviceEnvironment(
    val locale: String,
    val osBuild: String,
    val bootCount: Int?,
)

/**
 * 索引のアクター（[IndexActor]）が端末に問い合わせること。結果は同期規則（`IndexRules`）の入力の形で返し、
 * 一覧・アプリ情報・ジャンルの失敗は例外でなく結果の値で伝える（失敗の単位はプロファイル・プロファイル別パッケージ・同期 1 回のジャンル）。
 *
 * アクターが 1 本のキューから順に呼ぶ。[readMaterials] と [genres] は、直前の [observe] の一覧を使う。
 */
public interface DeviceReader {
    /** 読み取り処理のバージョン。何を・どう読むかを変えたら上げる（`MaterialKey` に入り、上げると全件を読み直す）。 */
    public val readerVersion: Int

    /** 今の言語・OS のビルド・再起動の回数。 */
    public fun environment(): DeviceEnvironment

    /**
     * パッケージ観測情報の取得。[known] はスナップショットにあるプロファイルの番号で、それと今回の一覧に現れた番号のうち、存在しないと確かめられたものを
     * [DeviceObservation.removedProfiles] に入れる（問い合わせが失敗したら空）。
     */
    public fun observe(known: Set<Long>): DeviceObservation

    /** パッケージ変更通知の通知元 [user] のシリアル番号。分からなければ null（次の同期で解決し直す）。 */
    public fun serialOf(user: UserHandle): Long?

    /** [request] のプロファイル別パッケージのアプリ情報を読む。リクエスト対象の分をちょうど返す（読めないプロファイルなら結果なし）。 */
    public fun readMaterials(request: ProfileReadRequest): ProfileReads

    /** [request] の起動用 Activity のジャンル。 */
    public fun genres(request: GenreRequest): GenreResult
}

/**
 * 0.2.0 の読み取り処理（[DeviceApps]: `AppSource`・`InstalledAppReader`・`LocalizedLabelReader`・`SignerReader`・`GenreResolver`）を包む [DeviceReader]。
 * 何を・どう読むかは変えず、結果の形だけを同期規則の入力に変える。
 *
 * 該当データなし・取得対象外（正常）となるケース（その言語に表示名のリソースがない `Resources.NotFoundException`・署名がない `NO_SIGNERS`・
 * API 30 以下で仕事用プロファイルにしかないアプリの別の言語の名前）は、失敗でなく空の値で読めたとする。
 * 名前がリソース参照でない・アーカイブ済みは、もとから読み取り処理が失敗にしない。
 * それ以外の工程の失敗は、工程の順（ENTRY・LABEL・SIGNER）で最初のものをプロファイル別パッケージの失敗にする。
 *
 * @param existingProfiles 存在するプロファイルの番号。問い合わせが失敗したら null
 * @param sdkInt 端末の API レベル。テストで差し替える
 * @param visibleToOwnProfile パッケージ名が自分のプロファイルの `PackageManager` から見えるか。問い合わせが失敗したら null
 */
internal class DeviceAppsReader(
    private val apps: DeviceApps,
    private val existingProfiles: () -> Set<Long>?,
    private val sdkInt: Int = Build.VERSION.SDK_INT,
    private val visibleToOwnProfile: (String) -> Boolean? = { null },
) : DeviceReader {
    constructor(context: Context) : this(context, null)

    /** 再起動の回数を [bootCountOverride] に差し替えて作る。インストルメンテーションテストが、再起動の代わりに回数を変える。 */
    constructor(context: Context, bootCountOverride: (() -> Int?)?) : this(
        AndroidDeviceApps(context.applicationContext, bootCountOverride = bootCountOverride),
        ExistingProfiles(context)::serials,
        visibleToOwnProfile = { packageName -> visibleTo(context.packageManager, packageName) },
    )

    override val readerVersion: Int = READER_VERSION

    // アクターのキューの中でだけ読み書きする。直前の一覧の起動用 Activity で、アプリ情報とジャンルを読む
    private var stamps: Map<PackageKey, List<ActivityStamp>> = emptyMap()
    private var stampById: Map<AppId, ActivityStamp> = emptyMap()

    override fun environment(): DeviceEnvironment = DeviceEnvironment(apps.locales(), apps.buildFingerprint(), apps.bootCount())

    override fun serialOf(user: UserHandle): Long? = apps.profileSerial(user)

    override fun observe(known: Set<Long>): DeviceObservation {
        // 個人用のプロファイル別パッケージも更新時刻を毎回引く（変更検知キーに入れ、0.2.0 の全件見直しと同じ検出の範囲を保つ）
        val listing = apps.stampProfiles(withUpdateTime = true)
        val complete = listing.values.filter { it.status == ProfileReadStatus.COMPLETE }.flatMap { it.items }
        stamps = complete.groupBy { PackageKey(it.id.profileSerial, it.id.packageName) }
        stampById = complete.associateBy { it.id }
        val existing =
            try {
                existingProfiles()
            } catch (_: RuntimeException) {
                // 存在を確かめられない回は、どのプロファイルも消さない
                null
            }
        return DeviceObservation(
            listing.mapValues { (serial, read) -> listingOf(serial, read) },
            // 一覧に現れた番号も照らす。削除を確かめた後も LauncherApps の一覧が古いまま返すと、スナップショットから落としたプロファイル別パッケージが次の同期で戻るため
            if (existing == null) emptySet() else (known + listing.keys) - existing,
        )
    }

    private fun listingOf(
        serial: Long,
        read: ProfileRead<ActivityStamp>,
    ): ProfileListing =
        when (read.status) {
            ProfileReadStatus.COMPLETE -> {
                ProfileListing(
                    ListingStatus.COMPLETE,
                    stamps
                        .filterKeys { it.profileSerial == serial }
                        .entries
                        .associate { (key, entries) ->
                            // 時刻と変更検知キーはパッケージの値なので、どの起動用 Activity から取っても同じ
                            val first = entries.first()
                            key.packageName to
                                PackageObservation(
                                    entries.mapTo(HashSet()) { it.id.activityName },
                                    entries.any { it.isArchived },
                                    first.apkFingerprint,
                                    first.packageUpdatedAt,
                                )
                        },
                )
            }

            ProfileReadStatus.UNAVAILABLE -> {
                ProfileListing(ListingStatus.UNAVAILABLE)
            }

            ProfileReadStatus.FAILED -> {
                ProfileListing(ListingStatus.FAILED)
            }
        }

    override fun readMaterials(request: ProfileReadRequest): ProfileReads =
        try {
            val targets = request.jobs.associate { StoredKey(it.key.profileSerial, it.key.packageName) to stamps.getValue(it.key) }
            val profile = apps.readPackages(targets)[request.serial] ?: ProfileRead(ProfileReadStatus.UNAVAILABLE)
            if (profile.status == ProfileReadStatus.COMPLETE) {
                val byKey = profile.items.associateBy { it.key }
                ProfileReads(
                    request,
                    ListingStatus.COMPLETE,
                    request.jobs.associateWith { job ->
                        materialOf(job, byKey.getValue(StoredKey(job.key.profileSerial, job.key.packageName)))
                    },
                )
            } else {
                ProfileReads(request, statusOf(profile.status), failure = profile.failure)
            }
        } catch (e: RuntimeException) {
            // 読み取り処理の中の例外（プロファイル別パッケージの工程の境界の外）。プロファイル単位の失敗にして、プロファイル別パッケージを前のスナップショットのまま保つ
            ProfileReads(request, ListingStatus.FAILED, failure = MaterialCauses.causeOf(e))
        }

    private fun materialOf(
        job: MaterialJob,
        read: PackageRead,
    ): MaterialRead {
        val before = KeyObservation(read.before.fingerprint, read.before.updatedAt)
        val after = KeyObservation(read.after.fingerprint, read.after.updatedAt)
        val labels =
            read.labels.entries
                .mapNotNull { (id, label) -> label?.let { id.activityName to it } }
                .toMap()
        read.entryFailure?.let { return MaterialRead.Failed(Stage.ENTRY, failureOf(MaterialStage.ENTRY, it), before, after, labels) }
        if (!job.auxiliary) return MaterialRead.Read(labels, before, after)
        // 言語・起動用 Activity ごとの失敗から、該当データなし（正常）のものを除いた最初の 1 つをプロファイル別パッケージの失敗にする。
        // 最初の失敗だけを見ると、先の言語のリソースがないことが、後の言語の一時的な失敗を隠し、該当データなし（正常）として再試行されなくなる
        read.labelFailures.firstOrNull { it.cause != NOT_FOUND && !absentFromOwnProfile(job, it) }?.let {
            return MaterialRead.Failed(Stage.LABEL, failureOf(MaterialStage.LABEL, it), before, after, labels)
        }
        read.signerFailure?.takeUnless { it.cause == MaterialCauses.NO_SIGNERS }?.let {
            return MaterialRead.Failed(Stage.SIGNER, failureOf(MaterialStage.SIGNER, it), before, after, labels)
        }
        return MaterialRead.Read(
            labels,
            before,
            after,
            localized = read.localized.mapKeys { it.key.activityName },
            signerDns = read.signers,
        )
    }

    // API 30 以下は、別の言語の名前を自分のプロファイルのパッケージのリソースから読む（LocalizedLabelReader）。仕事用にしかないアプリでは
    // createPackageContext が NameNotFoundException になり、APK が替わるまで同じ。読めた表示名と署名まで捨ててフォールバック用の検索キーにしないため、
    // 別の言語の名前だけがないとする。自分のプロファイルから見えないと確かめられたときだけで、見える・確かめられないなら失敗のまま
    // （一覧の後に消えた・別の理由を隠さないため）。API 31 以上の NameNotFoundException は一覧の後に消えたことなので、一時的な失敗のまま
    private fun absentFromOwnProfile(
        job: MaterialJob,
        failure: ReadFailure,
    ): Boolean =
        sdkInt < Build.VERSION_CODES.S &&
            failure.cause == NAME_NOT_FOUND &&
            stamps[job.key]?.firstOrNull()?.isCurrentProfile == false &&
            visibleToOwnProfile(job.key.packageName) == false

    override fun genres(request: GenreRequest): GenreResult =
        try {
            val targets = request.targets.toSet()
            val found = apps.genres(request.targets.mapNotNull { stampById[it] })
            GenreResult.Found(request, found.filterKeys { it in targets })
        } catch (e: RuntimeException) {
            // 失敗の単位は同期 1 回のジャンルの問い合わせ。規則が既存のジャンルを保つ
            GenreResult.Failed(request, MaterialCauses.causeOf(e))
        }

    companion object {
        /**
         * 読み取り処理のバージョン。
         *
         * 2: 別の言語の名前で、ある言語のリソースがないことが後の言語の失敗を隠さないようにした。1 でエラーなしと保存したプロファイル別パッケージにも、
         * 隠れた一時的な失敗がありうるので、全件を 1 度読み直す（2026-11-29）。
         */
        const val READER_VERSION = 2

        // その言語に表示名のリソースがない（values-ja だけにある名前など）。該当データなし（正常）なので空で成功とする
        private val NOT_FOUND: String = Resources.NotFoundException::class.java.name
        private val NAME_NOT_FOUND: String = PackageManager.NameNotFoundException::class.java.name

        // API 30 以下でだけ呼ぶので、flags を Int で渡す古い形を使う
        @Suppress("DEPRECATION")
        private fun visibleTo(
            packageManager: PackageManager,
            packageName: String,
        ): Boolean? =
            try {
                packageManager.getApplicationInfo(packageName, 0)
                true
            } catch (_: PackageManager.NameNotFoundException) {
                false
            } catch (_: RuntimeException) {
                null
            }

        private fun statusOf(status: ProfileReadStatus): ListingStatus =
            when (status) {
                ProfileReadStatus.COMPLETE -> ListingStatus.COMPLETE
                ProfileReadStatus.UNAVAILABLE -> ListingStatus.UNAVAILABLE
                ProfileReadStatus.FAILED -> ListingStatus.FAILED
            }

        // 区分は 0.2.0 と同じく理由と処理工程から引き、名前で変換する（2 つの列挙は同じ並び）
        fun failureOf(
            stage: MaterialStage,
            failure: ReadFailure,
        ): Failure =
            Failure(
                failure.cause,
                StateCategory.valueOf(MaterialCauses.categoryOf(stage, failure.cause).name),
                failure.frames(stage),
            )
    }
}
