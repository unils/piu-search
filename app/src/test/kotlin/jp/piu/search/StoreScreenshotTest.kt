// SPDX-License-Identifier: Apache-2.0

package jp.piu.search

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.RectF
import androidx.compose.runtime.Composable
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onRoot
import androidx.lifecycle.SavedStateHandle
import androidx.test.ext.junit.runners.AndroidJUnit4
import jp.piu.search.core.reading.KuromojiReadingAnalyzer
import jp.piu.search.core.search.AppEntry
import jp.piu.search.core.search.AppId
import jp.piu.search.core.search.BrandTable
import jp.piu.search.core.search.GenreId
import jp.piu.search.core.search.LatinWordReader
import jp.piu.search.core.search.LaunchHistory
import jp.piu.search.core.search.LearnedMemory
import jp.piu.search.core.search.SearchIndex
import jp.piu.search.core.search.SearchKeyGenerator
import jp.piu.search.data.Profiles
import jp.piu.search.data.index.IndexStatus
import jp.piu.search.data.index.SyncSummary
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import org.junit.Assume.assumeTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.io.File

// F-Droid の掲載用の画面の画像（fastlane の phoneScreenshots）を作る。check には入れない（app/build.gradle.kts で除く）。
// 作り直すのは `./gradlew :app:testDebugUnitTest -PstoreScreenshots`。画面が変わったら回して、差分を見てからコミットする。
// 架空の端末のアプリの一覧を本物の照合（Kuromoji とブランド表）に流し、結果と一致項目の文は画面が実際に出すものをそのまま撮る。
// アイコンは、他社のロゴを載せないため、名前の頭文字と色だけの偽物を使う
@RunWith(AndroidJUnit4::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class StoreScreenshotTest {
    @get:Rule
    val compose = createComposeRule()

    @Before
    fun onlyWhenRequested() {
        // IDE から全部を回したときに、掲載の画像を書き換えない
        assumeTrue(System.getProperty("piu.storeScreenshots") != null)
    }

    // 1 つのテストで setContent は 1 回だけなので、画面ごとにテストを分ける
    @Test
    @Config(qualifiers = JA)
    fun japaneseRakuten() = store("ja-JP", 1, Device(english = false), query = "らくてん")

    @Test
    @Config(qualifiers = JA)
    fun japaneseMaps() = store("ja-JP", 2, Device(english = false), query = "ちず")

    @Test
    @Config(qualifiers = JA)
    fun japaneseRecent() = store("ja-JP", 3, Device(english = false), query = "")

    @Test
    @Config(qualifiers = JA)
    fun japaneseVariants() = store("ja-JP", 4, Device(english = false), query = "ぺい")

    @Test
    @Config(qualifiers = JA)
    fun japaneseAllApps() = store("ja-JP", 5, Device(english = false), query = "", allApps = true)

    @Test
    @Config(qualifiers = EN)
    fun englishRakuten() = store("en-US", 1, Device(english = true), query = "rakuten")

    @Test
    @Config(qualifiers = EN)
    fun englishMaps() = store("en-US", 2, Device(english = true), query = "map")

    @Test
    @Config(qualifiers = EN)
    fun englishRecent() = store("en-US", 3, Device(english = true), query = "")

    @Test
    @Config(qualifiers = EN)
    fun englishVariants() = store("en-US", 4, Device(english = true), query = "tenki")

    @Test
    @Config(qualifiers = EN)
    fun englishAllApps() = store("en-US", 5, Device(english = true), query = "", allApps = true)

    private fun store(
        locale: String,
        number: Int,
        device: Device,
        query: String,
        allApps: Boolean = false,
    ) {
        val controller = device.controller()
        controller.onQueryChange(query)
        controller.showAllApps(allApps)
        val state = controller.uiState.value
        compose.setContent {
            PiuTheme {
                SearchScreen(
                    query = state.query,
                    onQueryChange = controller::onQueryChange,
                    content = state.content,
                    icons = device.icons,
                    onOpen = {},
                    onSearchAction = {},
                    showingAllApps = state.showingAllApps,
                    profileSwitch = state.profileSwitch,
                    autoFocus = false,
                    rowMenu = { _ -> emptyList() },
                    onboarding = null,
                    notices = emptyList(),
                    searchBarOnTop = false,
                    showReasons = true,
                    onOpenSettings = {},
                    indexNotice = null,
                    waitStatusDelayMillis = 0,
                )
            }
        }
        compose.waitForIdle()
        val dir = File("../fastlane/metadata/android/$locale/images/phoneScreenshots").apply { mkdirs() }
        File(dir, "$number.png").outputStream().use {
            compose
                .onRoot()
                .captureToImage()
                .asAndroidBitmap()
                .compress(Bitmap.CompressFormat.PNG, 100, it)
        }
    }

    /** 名前の頭文字と色だけのアイコン。実在のアプリのアイコンは使わない。 */
    private class LetterIcons(
        entries: List<AppEntry>,
    ) : AppIcons {
        private val colors =
            intArrayOf(
                0xFF1E88E5.toInt(),
                0xFF43A047.toInt(),
                0xFFF4511E.toInt(),
                0xFF8E24AA.toInt(),
                0xFF00897B.toInt(),
                0xFFD81B60.toInt(),
            )
        private val labels = entries.associate { it.id to it.label }
        private val made = HashMap<AppId, ImageBitmap>()

        override fun cached(app: AppId): ImageBitmap =
            made.getOrPut(app) {
                val size = 160
                val bitmap = Bitmap.createBitmap(size, size, Bitmap.Config.ARGB_8888)
                val canvas = Canvas(bitmap)
                val paint = Paint(Paint.ANTI_ALIAS_FLAG)
                paint.color = colors[Math.floorMod(app.packageName.hashCode(), colors.size)]
                canvas.drawRoundRect(RectF(0f, 0f, size.toFloat(), size.toFloat()), size * 0.28f, size * 0.28f, paint)
                paint.color = 0xFFFFFFFF.toInt()
                paint.textSize = size * 0.5f
                paint.textAlign = Paint.Align.CENTER
                val initial = labels[app]?.firstOrNull()?.uppercaseChar()?.toString() ?: "?"
                canvas.drawText(initial, size / 2f, size / 2f - (paint.ascent() + paint.descent()) / 2f, paint)
                bitmap.asImageBitmap()
            }

        override suspend fun load(app: AppId): ImageBitmap = cached(app)
    }

    /** 架空の端末。日本の端末にありそうな標準アプリと人気のアプリの組み合わせ（名前と提供元は評価セットから選んだ）。 */
    private class Device(
        english: Boolean,
    ) {
        private val apps: List<AppEntry> = APPS.map { it.entry(english) }
        val icons = LetterIcons(apps)
        private val index = SearchIndex.build(apps, SearchKeyGenerator(analyzer, LatinWordReader(BrandTable.loadDefault())))
        private val history: LaunchHistory = history(apps)

        fun controller(): SearchViewModel {
            val indexPort =
                FakeIndex().apply {
                    searchIndex.value = index
                    status.value = IndexStatus(loaded = true, lastSync = SyncSummary(0, 0, 0, 0, 0, failed = false))
                }
            val records = FakeRecords().apply { set(LearnedMemory.EMPTY, history) }
            return SearchViewModel(
                SearchDependencies(
                    index = indexPort,
                    records = records,
                    profiles = MutableStateFlow(Profiles(0, emptySet(), workPaused = false)),
                    refreshProfiles = {},
                    settings = MutableStateFlow(Settings(onboardingDismissed = true)),
                    dismissOnboarding = {},
                    openRecordFailed = MutableStateFlow(false),
                    searchForeground = MutableStateFlow(false),
                    launcher = FakeLauncher(),
                    messages = FakeMessages(),
                    analyzer = analyzer,
                    appScope = CoroutineScope(Dispatchers.Unconfined),
                    readingDispatcher = Dispatchers.Unconfined,
                    derivedDispatcher = Dispatchers.Unconfined,
                    clock = { NOW },
                    timing = FakeTiming(),
                ),
                SavedStateHandle(),
            )
        }
    }

    /** 端末のアプリ 1 個分。[english] が null でなければ英語の端末での名前。 */
    private class Fixture(
        val label: String,
        val english: String?,
        val pkg: String,
        val genres: List<String> = emptyList(),
        val signer: String? = null,
    ) {
        fun entry(englishDevice: Boolean) =
            AppEntry(
                AppId(pkg, "$pkg.Main", 0),
                if (englishDevice) english ?: label else label,
                genres = genres.map(::GenreId),
                signerNames = listOfNotNull(signer),
            )
    }

    private companion object {
        // 1080x1920 の画素になる大きさ（360 x 640 dp の 3 倍）
        const val JA = "ja-rJP-w360dp-h640dp-xxhdpi"
        const val EN = "en-rUS-w360dp-h640dp-xxhdpi"
        const val NOW = 1_800_000_000_000L
        const val DAY = 86_400_000L
        val analyzer by lazy { KuromojiReadingAnalyzer() }

        private fun f(
            label: String,
            pkg: String,
            vararg genres: String,
            english: String? = null,
            signer: String? = null,
        ) = Fixture(label, english, pkg, genres.toList(), signer)

        val APPS =
            listOf(
                f("電話", "com.google.android.dialer", "phone", english = "Phone"),
                f("メッセージ", "com.google.android.apps.messaging", "messaging", english = "Messages"),
                f("カメラ", "com.google.android.GoogleCamera", "camera", english = "Camera"),
                f("フォト", "com.google.android.apps.photos", "photos", "video", english = "Photos"),
                f("Gmail", "com.google.android.gm", "email"),
                f("Chrome", "com.android.chrome", "browser"),
                f("Google マップ", "com.google.android.apps.maps", "maps", english = "Maps"),
                f("カレンダー", "com.google.android.calendar", "calendar", english = "Calendar"),
                f("時計", "com.google.android.deskclock", "clock", english = "Clock"),
                f("電卓", "com.google.android.calculator", "calculator", english = "Calculator"),
                f("設定", "com.android.settings", english = "Settings"),
                f("YouTube", "com.google.android.youtube", "video"),
                f("Google ウォレット", "com.google.android.apps.walletnfcrel", english = "Google Wallet"),
                f("Google Home", "com.google.android.apps.chromecast.app"),
                f("Google レンズ", "com.google.ar.lens", english = "Google Lens"),
                f("Google TV", "com.google.android.videos", "video"),
                f("Yahoo!マップ", "jp.co.yahoo.android.apps.map", "maps"),
                f("Yahoo!カーナビ", "jp.co.yahoo.android.apps.navi", "maps"),
                f("NAVITIME", "com.navitime.local.navitime", "maps"),
                f("Organic Maps", "app.organicmaps", "maps"),
                f("Yahoo!天気", "jp.co.yahoo.android.weather.type1", "weather"),
                f("ウェザーニュース", "wni.WeathernewsTouch.jp", "weather"),
                f("tenki.jp", "jwa.or.jp.tenkijp3", "weather"),
                f("ジョルダン乗換案内", "jp.co.jorudan.nrkj"),
                f("モバイルSuica", "com.mobilesuica.msb.android"),
                f("PayPay", "jp.ne.paypay.android.app"),
                f("PayPay銀行", "jp.co.japannetbank.smtapp.balance"),
                f("au PAY", "jp.auone.wallet"),
                f("ファミペイ", "jp.co.family.familymart_app"),
                f("楽天ペイ", "jp.co.rakuten.pay"),
                f("楽天市場", "jp.co.rakuten.android"),
                f("楽天銀行", "jp.co.rakuten_bank.rakutenbank"),
                f("楽天トラベル", "jp.co.rakuten.travel.andro"),
                f("楽天カード", "jp.co.rakuten.kc.rakutencardapp.android"),
                f("iSPEED", "jp.co.rakuten_sec.ispeed", signer = "O=\"Rakuten Securities, Inc.\""),
                f("iSPEED FX", "jp.co.mobileit.ispeed_fx", signer = "O=\"Rakuten Securities, Inc.\""),
                f("メルカリ", "com.kouzoh.mercari"),
                f("Amazon ショッピング", "com.amazon.mShop.android.shopping", english = "Amazon Shopping"),
                f("LINE", "jp.naver.line.android", "social"),
                f("Instagram", "com.instagram.android", "social"),
                f("X", "com.twitter.android", "social"),
                f("Spotify", "com.spotify.music", "music"),
                f("Netflix", "com.netflix.mediaclient", "video"),
                f("Kindle", "com.amazon.kindle"),
                f("ヤマト運輸", "jp.co.kuronekoyamato.KuronekoyamatoOfficialApp"),
                f("食べログ", "com.kakaku.tabelog"),
            )

        /** 最近開いた 4 個と、回数の多い数個。パッケージ名で選ぶ。 */
        fun history(apps: List<AppEntry>): LaunchHistory {
            var history = LaunchHistory.EMPTY

            fun open(
                pkg: String,
                times: Int,
                at: Long,
            ) {
                val id = apps.first { it.id.packageName == pkg }.id
                repeat(times) { history = history.recorded(id, at) }
            }
            open("jp.co.jorudan.nrkj", 2, NOW - 60_000)
            open("com.google.android.apps.maps", 3, NOW - 3_600_000)
            open("jp.co.yahoo.android.weather.type1", 4, NOW - 3 * 3_600_000)
            open("com.kouzoh.mercari", 2, NOW - 6 * 3_600_000)
            open("jp.naver.line.android", 40, NOW - 2 * DAY)
            open("com.google.android.gm", 25, NOW - 3 * DAY)
            open("com.google.android.youtube", 18, NOW - 4 * DAY)
            open("com.android.chrome", 12, NOW - 5 * DAY)
            return history
        }
    }
}
