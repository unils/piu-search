// SPDX-License-Identifier: Apache-2.0

package jp.piu.search

import android.content.pm.LauncherApps
import android.os.Process
import android.os.UserHandle
import android.util.Log
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assert.fail

/**
 * インストルメンテーションテストの、仕事用プロファイルの前提（仕事用プロファイルと、そこに入れたテスト用のアプリ）の扱い。
 *
 * 前提がないとき、既定では記録して戻る（手元の端末や、仕事用プロファイルを用意しない CI の枠）。
 * Assume で飛ばすと AGP の結果の XML に failure として残り紛らわしいため。
 * 計測用の引数 [REQUIRE_ARGUMENT] が `true` なら失敗にする。仕事用プロファイルを用意した枠で、前提が崩れたまま黙って通らないようにするため。
 */
object WorkProfiles {
    /** 前提がないときに失敗にする、計測用の引数（`-Pandroid.testInstrumentationRunnerArguments.requireWorkProfile=true`）。 */
    const val REQUIRE_ARGUMENT = "requireWorkProfile"

    private const val TAG = "WorkProfiles"

    /** 前提がないときに失敗にするか。 */
    val required: Boolean
        get() = InstrumentationRegistry.getArguments().getString(REQUIRE_ARGUMENT).toBoolean()

    /** 前提がない。[required] なら失敗にし、そうでなければ記録して戻る。 */
    fun missing(reason: String) {
        if (required) fail("仕事用プロファイルの前提がない（$REQUIRE_ARGUMENT=true）: $reason")
        Log.w(TAG, "仕事用プロファイルの検査を飛ばした: $reason")
    }

    /** 自分以外のプロファイル（アプリの `ProfileWatcher` と同じく仕事用とみなす）。なければ null。 */
    fun find(): UserHandle? =
        InstrumentationRegistry
            .getInstrumentation()
            .targetContext
            .getSystemService(LauncherApps::class.java)
            .profiles
            .firstOrNull { it != Process.myUserHandle() }

    /** OS のユーザーの番号（`UserHandle.getIdentifier` は公開されていないので、文字列の形から読む）。 */
    fun userId(user: UserHandle): Int = Regex("""\{(\d+)\}""").find(user.toString())!!.groupValues[1].toInt()

    /**
     * 仕事用プロファイルを作って動かし、個人用に入っているテスト用のアプリをすべて入れる。
     *
     * テスト用の DPC（デバイスポリシーを管理するアプリ）なしでも、shell の権限で作れる（API 28 と 37 のエミュレータで確かめた。2026-12-02）。
     * API 28 の `am start-user` は `-w`（動き出すまで待つ）を受け付けないので、ユーザーの一覧で待つ。
     */
    fun create(device: DeviceShell): UserHandle {
        val output = device.shell("pm create-user --profileOf 0 --managed work")
        val id =
            Regex("""created user id (\d+)""").find(output)?.groupValues?.get(1)
                ?: throw AssertionError("仕事用プロファイルを作れなかった: $output")
        device.shell("am start-user $id")
        device.waitFor("仕事用プロファイルが動く") { Regex("""\{$id:[^}]*\} running""").containsMatchIn(device.shell("pm list users")) }
        device
            .shell("pm list packages --user 0 ${DeviceShell.TEST_APP_PREFIX}")
            .lines()
            .map { it.removePrefix("package:").trim() }
            .filter { it.isNotEmpty() }
            .forEach { device.shell("cmd package install-existing --user $id $it") }
        var work: UserHandle? = null
        device.waitFor("仕事用プロファイルが LauncherApps に見える") {
            work = find()?.takeIf { userId(it) == id.toInt() }
            work != null
        }
        return work!!
    }
}
