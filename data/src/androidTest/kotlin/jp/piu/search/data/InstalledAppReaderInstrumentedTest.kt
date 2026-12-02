// SPDX-License-Identifier: Apache-2.0

package jp.piu.search.data

import android.content.Context
import android.content.res.Resources
import android.os.ParcelFileDescriptor
import android.os.UserHandle
import android.util.Log
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import jp.piu.search.core.search.AppEntry
import jp.piu.search.core.search.GenreId
import jp.piu.search.core.search.PublisherWords
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import org.junit.runner.RunWith

// 本物の LauncherApps と PackageManager を相手に、テスト用のアプリ（test-apps/）から索引のアプリ情報が作れることを確かめる。
// テスト用のアプリは connectedDebugAndroidTest の前に :test-apps:installTestApps が入れる
@RunWith(AndroidJUnit4::class)
class InstalledAppReaderInstrumentedTest {
    private val context: Context = ApplicationProvider.getApplicationContext()
    private val source = AppSource(context)

    /** テスト用のアプリの起動用 Activity ごとの、日本語と英語の名前とジャンル（test-apps/ のリソースとマニフェスト）。 */
    private val expected =
        listOf(
            Expected("browser", "TestActivity", ja = "閲覧テスト", en = "Web Probe", genres = listOf("browser")),
            Expected("browsersecondary", "TestActivity", ja = "別の閲覧テスト", en = "Other Web Probe", genres = listOf("browser")),
            Expected("camera", "TestActivity", ja = "撮影テスト", en = "Lens Probe", genres = listOf("camera")),
            Expected("game", "TestActivity", ja = "将棋テスト", en = "Shogi Test", genres = listOf("game")),
            // 名前をマニフェストに直に書いた。どの言語でも同じ名前で、別の言語の名前はない
            Expected("labelinline", "TestActivity", ja = "直書きテスト", en = "直書きテスト", genres = emptyList()),
            Expected("mail", "TestActivity", ja = "テストメール", en = "Test Mail", genres = listOf("email")),
            Expected("maps", "TestActivity", ja = "テスト地図", en = "Test Map", genres = listOf("maps")),
            Expected("split", "TestActivity", ja = "Split Test", en = "Split Test", genres = emptyList()),
            Expected("transit", "TestActivity", ja = "乗換案内テスト", en = "Transit Test", genres = emptyList()),
            Expected("twolaunchers", "SecondTestActivity", ja = "入口二つテスト 設定", en = "Two Entries Test Settings", genres = emptyList()),
            Expected("twolaunchers", "TestActivity", ja = "入口二つテスト", en = "Two Entries Test", genres = emptyList()),
            Expected("yahoo", "TestActivity", ja = "Yahoo!テスト", en = "Yahoo!テスト", genres = emptyList()),
        )

    @Test
    fun testAppsAreReadWithNamesAndGenres() {
        val me = source.profiles().first()
        assertTrue(me.isCurrent)
        val entries = testEntries().filter { it.id.profileSerial == me.serial }
        entries.forEach { Log.i(TAG, "${it.id.packageName}/${it.id.activityName}: ${it.label} ${it.localizedLabels} ${it.genres}") }

        // LAUNCHER を持たない nolauncher は出ず、2 つ持つ twolaunchers は 2 件
        assertEquals((expected.map { it.key } + JA_ONLY_KEY).sorted(), entries.map { it.key }.sorted())

        // 名前が values-ja/ にだけある。日本語の名前は、表示名か別の言語の名前のどちらかで読める（英語は読めない。エラーの扱いは MaterialIssueInstrumentedTest）。
        // 日本語でない端末の表示名は OS が決める（API 37 のエミュレータでは Activity のクラス名だった。2026-11-16）
        val jaOnly = entries.single { it.key == JA_ONLY_KEY }
        Log.i(TAG, "values-ja だけの名前: 表示名 ${jaOnly.label}、別の言語 ${jaOnly.localizedLabels}")
        assertTrue(jaOnly.localizedLabels.toString(), JA_ONLY_NAME == jaOnly.label || JA_ONLY_NAME in jaOnly.localizedLabels)

        val deviceLanguage =
            Resources
                .getSystem()
                .configuration.locales[0]
                .language
        for (want in expected) {
            val entry = entries.single { it.key == want.key }
            // 表示名は端末の言語の名前。別の言語の名前は、表示名と違う方だけ
            val label = if (deviceLanguage == "ja") want.ja else want.en
            if (deviceLanguage == "ja" || deviceLanguage == "en") assertEquals(want.key, label, entry.label)
            assertEquals(want.key, setOf(want.ja, want.en) - entry.label, entry.localizedLabels.toSet())
            assertEquals(want.key, want.genres.map(::GenreId), entry.genres)
        }
    }

    @Test
    fun signerOrganizationIsReadFromTheCertificate() {
        // テスト用のアプリは debug の鍵（C=US, O=Android, CN=Android Debug）で署名してある。権限なしで組織名まで読める（M6-01）
        val me = source.profiles().first()
        val entries = testEntries().filter { it.id.profileSerial == me.serial }
        assertTrue(entries.isNotEmpty())
        for (entry in entries) {
            Log.i(TAG, "${entry.id.packageName}: ${entry.signerNames}")
            val signer = entry.signerNames.single()
            // RFC 2253 の形（X500Principal.getName()）で、組織名まで読める
            assertEquals(entry.id.packageName, listOf("Android"), organizationsOf(signer))
            assertTrue(signer, "CN=Android Debug" in signer)
            // debug の鍵は提供元を表さないので、提供元の語にはしない
            assertEquals(signer, emptyList<String>(), PublisherWords.organizations(signer))
        }
    }

    @Test
    fun signerNamesOfAppsOutsideTheTestAppsAreReadable() {
        // 端末に初めから入っているアプリ（AOSP の像では試験用の鍵）の DN も読める。中身は端末で違うので、読めることだけを見る
        val others = InstalledAppReader(context).readAll().filterNot { it.id.packageName.startsWith(PREFIX) }
        others.forEach { Log.i(TAG, "${it.id.packageName}: ${it.signerNames}") }
        assertTrue(others.isEmpty() || others.any { it.signerNames.isNotEmpty() })
        // 手元で Google Play の版の APK を入れたときだけ、本物の証明書の組織名が読めることを見る（research/package-names.md の DN）。
        // 分割なしで入るのは、API 30 以上の楽天市場（分割がない）と、API 26 の Y!乗換案内（API 26 は必須の分割を確かめない）。APK はリポジトリに入れない
        val real = others.filter { it.id.packageName in REAL_ORGANIZATIONS }
        if (real.isEmpty()) return skip("Google Play の版の APK が入っていない")
        for (app in real) {
            Log.i(TAG, "本物の APK ${app.id.packageName}（${app.label}）: ${app.signerNames}")
            assertEquals(
                app.signerNames.toString(),
                REAL_ORGANIZATIONS[app.id.packageName],
                app.signerNames.flatMap(PublisherWords::organizations),
            )
        }
    }

    // PublisherWords は debug の鍵の組織名を外すので、読めたことは DN から直に見る
    private fun organizationsOf(dn: String): List<String> =
        dn
            .split(',')
            .map { it.trim() }
            .filter { it.startsWith("O=") }
            .map { it.removePrefix("O=") }

    @Test
    fun workProfileAppsHaveAnotherSerial() {
        // 仕事用プロファイルを作った端末でだけ確かめる（作り方は docs/developer-guide.md の「仕事用プロファイル」）。
        // 前提がないときの扱いは workProfileMissing
        // 自分以外のプロファイルにはクローンなど仕事用でないものも入りうるので、管理対象プロファイル（仕事用）に絞る
        val profiles = source.profiles()
        val serials = profiles.map { it.serial }
        assertEquals(serials.distinct(), serials)
        val managed = managedUserIds()
        val work = profiles.filter { !it.isCurrent && userId(it.user) in managed }.map { it.serial }.toSet()
        if (work.isEmpty()) return workProfileMissing("仕事用プロファイルがない")

        val entries = testEntries()
        val workEntries = entries.filter { it.id.profileSerial in work }
        workEntries.forEach { Log.i(TAG, "work ${it.id}: ${it.label} ${it.localizedLabels} ${it.genres}") }
        if (workEntries.isEmpty()) return workProfileMissing("仕事用プロファイルにテスト用のアプリが入っていない")
        val personal = entries.filter { it.id.profileSerial == profiles.single { it.isCurrent }.serial }
        for (entry in workEntries) {
            val twin = personal.single { it.key == entry.key }
            assertNotEquals(twin.id, entry.id)
            // 同じ APK なので、名前とジャンルは主プロファイルと同じ
            assertEquals(twin.label, entry.label)
            assertEquals(twin.localizedLabels, entry.localizedLabels)
            assertEquals(twin.genres, entry.genres)
        }
    }

    /** `pm list users` の管理対象プロファイル（フラグの 0x20 が FLAG_MANAGED_PROFILE）の番号。app の WorkProfiles と同じ見分け方。 */
    private fun managedUserIds(): Set<Int> {
        val output =
            InstrumentationRegistry.getInstrumentation().uiAutomation.executeShellCommand("pm list users").let { descriptor ->
                ParcelFileDescriptor.AutoCloseInputStream(descriptor).bufferedReader().use { it.readText() }
            }
        return Regex("""UserInfo\{(\d+):[^:]*:([0-9a-fA-F]+)\}""")
            .findAll(output)
            .filter { it.groupValues[2].toInt(16) and FLAG_MANAGED_PROFILE != 0 }
            .map { it.groupValues[1].toInt() }
            .toSet()
    }

    // UserHandle.getIdentifier は公開されていないので、文字列の形から読む
    private fun userId(user: UserHandle): Int = Regex("""\{(\d+)\}""").find(user.toString())!!.groupValues[1].toInt()

    private fun skip(reason: String) {
        Log.w(TAG, "検査を飛ばした: $reason")
    }

    // 仕事用プロファイルの前提がない。既定では記録して戻る（Assume で飛ばすと AGP の結果の XML に failure として残り紛らわしいため）。
    // 計測用の引数 requireWorkProfile=true なら失敗にする。仕事用プロファイルを用意した枠で、前提が崩れたまま黙って通らないようにするため
    // （app の WorkProfiles と同じ。モジュールが違い、テストのコードを共有できない）
    private fun workProfileMissing(reason: String) {
        if (InstrumentationRegistry.getArguments().getString(REQUIRE_WORK_PROFILE).toBoolean()) {
            fail("仕事用プロファイルの前提がない（$REQUIRE_WORK_PROFILE=true）: $reason")
        }
        skip(reason)
    }

    private fun testEntries(): List<AppEntry> = InstalledAppReader(context).readAll().filter { it.id.packageName.startsWith(PREFIX) }

    private val AppEntry.key get() = id.packageName.removePrefix(PREFIX) + "/" + id.activityName.substringAfterLast('.')

    private class Expected(
        module: String,
        activity: String,
        val ja: String,
        val en: String,
        val genres: List<String>,
    ) {
        val key = "$module/$activity"
    }

    private companion object {
        const val JA_ONLY_KEY = "labeljaonly/TestActivity"
        const val JA_ONLY_NAME = "日本語だけテスト"

        const val PREFIX = "jp.piu.search.testapp."
        const val TAG = "InstalledAppReaderTest"

        /** 仕事用プロファイルの前提がないときに失敗にする、計測用の引数（app の WorkProfiles.REQUIRE_ARGUMENT と同じ名前）。 */
        const val REQUIRE_WORK_PROFILE = "requireWorkProfile"

        /** `UserInfo.FLAG_MANAGED_PROFILE`。 */
        const val FLAG_MANAGED_PROFILE = 0x20

        /**
         * Google Play の版の APK（2026-11-06 に取り出した）のパッケージ → どの API でも読めるはずの組織名。
         *
         * Y!乗換案内は鍵を替えていて（v3.1 の lineage）、API 32 以下の署名は Yahoo Japan Corporation、33 以上は LY Corporation。
         * API 28 以上は前の鍵も読むので、どの API でも Yahoo Japan Corporation が入る。
         */
        val REAL_ORGANIZATIONS =
            mapOf(
                "jp.co.rakuten.android" to listOf("Rakuten,Inc."),
                "jp.co.yahoo.android.apps.transit" to listOf("Yahoo Japan Corporation"),
            )
    }
}
