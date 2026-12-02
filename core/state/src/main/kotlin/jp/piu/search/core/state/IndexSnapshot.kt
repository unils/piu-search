// SPDX-License-Identifier: Apache-2.0

package jp.piu.search.core.state

import jp.piu.search.core.search.AppId
import jp.piu.search.core.search.GenreId
import jp.piu.search.core.search.IndexedApp
import jp.piu.search.core.search.SearchIndex
import jp.piu.search.core.search.SearchKey
import jp.piu.search.core.search.SearchKeyKind
import jp.piu.search.core.text.NormalizedText

/**
 * プロファイル別パッケージ: プロファイル（のシリアル番号）とパッケージ名の対。索引を作り直す単位。
 *
 * @property profileSerial プロファイルのシリアル番号
 * @property packageName パッケージ名
 */
public data class PackageKey(
    val profileSerial: Long,
    val packageName: String,
)

/**
 * 一覧取得時点のプロファイル別パッケージ 1 つの観測情報。同期のたびに取得する軽量な値で、すべて [MaterialKey] に入る。
 *
 * @property entries 起動用 Activity の名前の集合
 * @property archived アーカイブ済みか
 * @property apkKey base と split の APK のパス・更新時刻・サイズから作る値。作れなければ null（失敗ではない）
 * @property updatedAt パッケージの最終更新時刻（ミリ秒）。問い合わせなかった・作れなければ null。0 は有効な時刻
 */
public data class PackageObservation(
    val entries: Set<String>,
    val archived: Boolean,
    val apkKey: String?,
    val updatedAt: Long?,
) {
    /**
     * 変化を変更検知キーで拾えないプロファイル別パッケージか。APK の属性も更新時刻もない場合だけで、どちらかがあれば変更検知キーの比較で拾える。
     * 片方だけの場合まで再起動のたびに読み直すと、個人用のプロファイル別パッケージ（更新時刻は必ずある）を毎回の起動で読み直してしまう。
     */
    val keyless: Boolean get() = apkKey == null && updatedAt == null
}

/**
 * 同期時の環境。言語・OS・処理のバージョンは変更検知キーに入り、変われば作り直す。
 *
 * @property locale 端末の言語（`LocaleList.toLanguageTags` の形式）
 * @property osBuild OS のビルド
 * @property readerVersion アプリ情報の取得処理のバージョン。読み取り方を変えたら上げる
 * @property generatorVersion 検索キー生成規則のバージョン。辞書・正規化・読みの補足辞書を含む（`SearchIndexVersion` が対象にする範囲）
 * @property brandTableHash ブランド名辞書の内容ハッシュ
 * @property appVersion このアプリの `versionCode`。取得・生成エラーを記録したバージョンと比べる
 * @property bootCount 再起動回数（`Settings.Global.BOOT_COUNT`）。取得できなければ null
 */
public data class Environment(
    val locale: String,
    val osBuild: String,
    val readerVersion: Int,
    val generatorVersion: Int,
    val brandTableHash: String,
    val appVersion: Int,
    val bootCount: Int?,
)

/**
 * アプリ情報を何から取得したかの変更検知キー。現在の環境と観測情報から作った値と違えば、アプリ情報を読み直す。
 *
 * 起動用 Activity はハッシュにせず集合のまま持つ。ハッシュの衝突で起動用 Activity の変化を見逃さないため。
 *
 * @property apkKey [PackageObservation.apkKey]
 * @property updatedAt [PackageObservation.updatedAt]
 * @property entries [PackageObservation.entries]
 * @property archived [PackageObservation.archived]
 * @property locale [Environment.locale]
 * @property osBuild [Environment.osBuild]
 * @property readerVersion [Environment.readerVersion]
 */
public data class MaterialKey(
    val apkKey: String?,
    val updatedAt: Long?,
    val entries: Set<String>,
    val archived: Boolean,
    val locale: String,
    val osBuild: String,
    val readerVersion: Int,
) {
    /** 変更検知キーの作り方。 */
    public companion object {
        /** パッケージ観測情報 [observed] と環境 [env] から作る現在の変更検知キー。 */
        public fun of(
            observed: PackageObservation,
            env: Environment,
        ): MaterialKey =
            MaterialKey(
                observed.apkKey,
                observed.updatedAt,
                observed.entries,
                observed.archived,
                env.locale,
                env.osBuild,
                env.readerVersion,
            )
    }
}

/**
 * 検索キーを何から生成したかの変更検知キー（[MaterialKey] 以外の分）。現在の値と違えば検索キーを再生成する。
 *
 * アプリ情報の世代は持たない。アプリ情報を読み直して成功した回は、同じ回に検索キーも再生成するため。
 *
 * @property generatorVersion [Environment.generatorVersion]
 * @property brandTableHash [Environment.brandTableHash]
 */
public data class DerivedKey(
    val generatorVersion: Int,
    val brandTableHash: String,
) {
    /** 変更検知キーの作り方。 */
    public companion object {
        /** 環境 [env] から作る現在の変更検知キー。 */
        public fun of(env: Environment): DerivedKey = DerivedKey(env.generatorVersion, env.brandTableHash)
    }
}

/** プロファイル別パッケージの取得・生成の処理工程。取得・生成エラーの報告に使う。 */
public enum class Stage {
    /** プロファイル別パッケージ全体の詳細（表示名・起動用 Activity の変換・一覧との突き合わせ・読み取り前後の変更検知キー比較）。 */
    ENTRY,

    /** 別の言語の名前。 */
    LABEL,

    /** 署名証明書の DN。 */
    SIGNER,

    /** 検索キーの生成（このアプリの処理）。 */
    KEYS,
}

/**
 * 実際の失敗の区分。区分は読み取り処理が理由から判定して渡す（例外の型の分類は Android の型を知る側にある）。
 * ないことが決まっているもの（その言語の名前のリソースがない・署名がない・アーカイブ済みなど）は失敗にせず、該当データなし・取得対象外（正常）として空の値で渡す。
 */
public enum class IssueCategory {
    /** 読み直せば回復する見込みがある。通常のきっかけに加えて 1 回だけ読み直す。 */
    TRANSIENT,

    /** 条件（APK・OS・言語）が変わるまで同じ結果になる。 */
    DETERMINISTIC,

    /** このアプリ側の例外か、型で判定できない例外。 */
    SUSPECTED_BUG,
}

/**
 * 処理工程 1 つの実際の失敗。例外は持たず、保存する事実だけを持つ。
 *
 * @property cause 理由（R8 で変わらないクラス名か定義済みの英字コード）
 * @property category 区分
 * @property frames 不具合の疑いのときだけ、例外の先頭のフレーム
 * @property inputSummary 検索キー生成の失敗のときだけ、処理に失敗した入力の種類と形
 */
public data class Failure(
    val cause: String,
    val category: IssueCategory,
    val frames: String? = null,
    val inputSummary: String? = null,
) {
    /** 理由のコード（定義済みの英字コード）。 */
    public companion object {
        /** 読み取りの前後で、一覧取得時点の変更検知キーと違う観測が出た。 */
        public const val CHANGED_DURING_READ: String = "CHANGED_DURING_READ"
    }
}

/**
 * プロファイル別パッケージの直近の試行記録における取得・生成エラー（プロファイル別パッケージごとに 1 つ）。「索引の状態」にはこれを表示する。
 *
 * @property stage 失敗した処理工程
 * @property failure 失敗
 * @property version 失敗した試行のこのアプリの `versionCode`。報告でフレームの出所（R8 の対応表）を示し、現在のバージョンと違えば作り直す。
 *   試行のたびに書き直すので、例外が起きたバージョンと確認したバージョンは同じ値になる
 * @property firstFailedOn 続けて失敗している間の初回失敗日（UTC の `YYYY-MM-DD`）
 * @property lastFailedOn 最終失敗日（同上）
 */
public data class Issue(
    val stage: Stage,
    val failure: Failure,
    val version: Int,
    val firstFailedOn: String,
    val lastFailedOn: String,
)

/**
 * 現在の有効データ。プロファイル別パッケージのアプリ情報と検索キーがすべて成功した回の結果だけが入り、失敗した回は以前の値を丸ごと保持する。
 * 由来の変更検知キー（[materialKey]・[derivedKey]）は、この値を作ったときの変更検知キーで、直近に試した変更検知キー（[Attempt]）とは別に持つ。
 *
 * @property materialKey アプリ情報を取得したときの変更検知キー
 * @property derivedKey 検索キーを生成したときの変更検知キー
 * @property labels 起動用 Activity ごとの表示名
 * @property localized 起動用 Activity ごとの別の言語の名前
 * @property signerDns 署名証明書の DN
 * @property keysByEntry 起動用 Activity ごとの検索キー（ジャンルのキーは含まない）
 */
public data class Current(
    val materialKey: MaterialKey,
    val derivedKey: DerivedKey,
    val labels: Map<String, String>,
    val localized: Map<String, List<String>>,
    val signerDns: List<String>,
    val keysByEntry: Map<String, List<SearchKey>>,
)

/**
 * プロファイル別パッケージの直近の試行記録。同じ変更検知キーで読み直さないかを、[Current] のキーではなくこちらのキーで決める（失敗し続けるプロファイル別パッケージを毎回読み直さないため）。
 *
 * @property materialKey 直近にアプリ情報を試した変更検知キー（一覧取得時点の観測情報と環境）
 * @property derivedKey 直近に検索キーを試した変更検知キー
 * @property bootCount 直近にアプリ情報を試したときの再起動回数
 * @property issue 直近の試行の取得・生成エラー。成功なら null
 * @property retry 次の同期で、プロファイル別パッケージを 1 回だけ作り直すか（一時的な失敗で立つ再試行フラグ）
 */
public data class Attempt(
    val materialKey: MaterialKey,
    val derivedKey: DerivedKey,
    val bootCount: Int?,
    val issue: Issue?,
    val retry: Boolean,
)

/**
 * プロファイル別パッケージ 1 つの状態。検索に使うのは [current] と [substitutes] で、[attempt] は次に読み直すかの判断と報告にだけ使う。
 *
 * 一覧の起動用 Activity は、[current] が持つ起動用 Activity か [substitutes] の起動用 Activity のどちらか一方に必ず入る（[IndexSnapshot.restore] が確かめる）。
 *
 * @property key プロファイル別パッケージ
 * @property observed 最後に適用したパッケージ観測情報。起動用 Activity の集合は、成否によらず今回の一覧に合わせる
 * @property current 最後に全工程が成功した回の有効データ。失敗した回は以前の値を保持し、一覧から消えた起動用 Activity だけを削除する
 *   （消えた起動用 Activity が後で戻ったとき、以前の APK の提供元などのキーを復活させないため）。一度も成功していなければ null
 * @property substitutes [current] にない起動用 Activity → フォールバック用の表示名。失敗した回の試行で取得できた表示名、なければ一覧に残り続けた起動用 Activity の前回の値、
 *   それもなければパッケージ名。検索キーは表示名から生成する（[SubstituteKeys]）
 * @property attempt 直近の試行記録
 * @property genres 起動用 Activity ごとのジャンル。同期のたびに問い合わせる（APK によらず変わるため）
 */
public data class PackageState(
    val key: PackageKey,
    val observed: PackageObservation,
    val current: Current?,
    val substitutes: Map<String, String>,
    val attempt: Attempt,
    val genres: Map<String, List<GenreId>>,
) {
    /** 起動用 Activity ごとの検索対象データ。フォールバック用の表示名の起動用 Activity は、フォールバック用の検索キーで出す（保存せず、ここで生成する）。 */
    public fun apps(): List<IndexedApp> =
        observed.entries.sorted().map { entry ->
            val built = current?.keysByEntry?.get(entry)
            val label = current?.labels?.get(entry) ?: substitutes.getValue(entry)
            IndexedApp(
                AppId(key.packageName, entry, key.profileSerial),
                label,
                (built ?: SubstituteKeys.orEmpty(label)) +
                    genres[entry].orEmpty().map { SearchKey(NormalizedText(it.value), SearchKeyKind.GENRE) },
            )
        }

    // 入れ子までコピーする（呼ぶ側の可変コレクションを公開したスナップショットに持ち込まない）
    internal fun frozen(): PackageState =
        PackageState(
            key,
            observed.copy(entries = observed.entries.toSet()),
            current?.let { c ->
                Current(
                    c.materialKey.copy(entries = c.materialKey.entries.toSet()),
                    c.derivedKey,
                    c.labels.toMap(),
                    c.localized.mapValues { it.value.toList() },
                    c.signerDns.toList(),
                    c.keysByEntry.mapValues { (_, keys) -> keys.map { it.copy(wordStarts = it.wordStarts.toList()) } },
                )
            },
            substitutes.toMap(),
            attempt.copy(materialKey = attempt.materialKey.copy(entries = attempt.materialKey.entries.toSet())),
            genres.mapValues { it.value.toList() },
        )

    // 現在の有効データ・直近の試行記録・パッケージ観測情報の整合。保存したスナップショットの読み戻しで、壊れた組み合わせを検索に出したまま固定しないため
    internal fun isConsistent(): Boolean {
        val c = current
        val served = c?.labels?.keys.orEmpty()
        val tried = attempt.materialKey
        val parts =
            (c == null || c.labels.keys == c.keysByEntry.keys) &&
                served.none { it in substitutes } &&
                served + substitutes.keys == observed.entries
        // 試した変更検知キーの観測成分が観測情報と違えば、どちらかが壊れている
        val observedMatches =
            tried.entries == observed.entries && tried.apkKey == observed.apkKey && tried.updatedAt == observed.updatedAt &&
                tried.archived == observed.archived
        // 成功した試行は、同じ変更検知キーの現在の有効データが全起動用 Activity を持ち、フォールバック用の表示名も再試行フラグもない
        val success =
            attempt.issue != null ||
                (c != null && c.materialKey == tried && c.derivedKey == attempt.derivedKey && substitutes.isEmpty() && !attempt.retry)
        return parts && observedMatches && success
    }
}

/** 一覧の読み取りの状態。空の一覧と、読めなかった一覧を取り違えないため。 */
public enum class ListingStatus {
    /** 最後まで読めた。空なら起動用 Activity がない。 */
    COMPLETE,

    /** 一時停止・ロックなどで今は読めない。 */
    UNAVAILABLE,

    /** 問い合わせに失敗した。 */
    FAILED,
}

/**
 * 索引のスナップショット（不変）。作るのは同期の規則（[IndexRules.apply]）か、保存したスナップショットの読み戻し（[restore]）だけ。
 *
 * @property packages プロファイル別パッケージごとの状態
 * @property listings プロファイルごとの、最後の一覧の状態
 */
public class IndexSnapshot internal constructor(
    public val packages: Map<PackageKey, PackageState>,
    public val listings: Map<Long, ListingStatus> = emptyMap(),
) {
    /** 検索対象データの一覧。プロファイル別パッケージと起動用 Activity 名の順。 */
    public fun apps(): List<IndexedApp> =
        packages.values
            .sortedWith(compareBy({ it.key.profileSerial }, { it.key.packageName }))
            .flatMap { it.apps() }

    /** 照合に使う索引。 */
    public fun toSearchIndex(): SearchIndex = apps().let { if (it.isEmpty()) SearchIndex.EMPTY else SearchIndex(it) }

    override fun equals(other: Any?): Boolean = other is IndexSnapshot && packages == other.packages && listings == other.listings

    override fun hashCode(): Int = 31 * packages.hashCode() + listings.hashCode()

    override fun toString(): String = "IndexSnapshot(packages=$packages, listings=$listings)"

    /** 作り方と定数。 */
    public companion object {
        /** 空のスナップショット。保存した索引が読めないときもここから作り直す。 */
        public val EMPTY: IndexSnapshot = IndexSnapshot(emptyMap())

        /**
         * 保存したスナップショットの読み戻し。プロファイル別パッケージを入れ子までコピーし（呼ぶ側が組み立てに使ったコレクションを後で変えても、公開したスナップショットが変わらないため）、
         * プロファイル別パッケージごとに現在の有効データ・直近の試行記録・観測情報の整合を確かめる。合わないものはスナップショットに入れず、次の同期で未登録として作り直す
         * （壊れた状態を成功のまま固定すると、同じ変更検知キーでは読み直さないため）。同じプロファイル別パッケージが 2 つあれば [IllegalArgumentException] で止める。
         *
         * @param packages プロファイル別パッケージの状態
         * @param listings プロファイルごとの最後の一覧の状態
         */
        public fun restore(
            packages: Collection<PackageState>,
            listings: Map<Long, ListingStatus>,
        ): IndexSnapshot {
            val frozen = packages.map { it.frozen() }
            require(frozen.map { it.key }.toSet().size == frozen.size) { "同じプロファイル別パッケージが 2 つある" }
            return IndexSnapshot(frozen.filter { it.isConsistent() }.associateBy { it.key }, listings.toMap())
        }
    }
}
