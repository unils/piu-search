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

    /**
     * テストのために作った仕事用プロファイルの名前（`tools/work-profile/create.sh` と同じ）。
     * 消すのはこの名前のプロファイルだけにする。利用者の本物の仕事用プロファイルを消さないため。
     */
    const val TEST_PROFILE_NAME = "piu-test-work"

    private const val TAG = "WorkProfiles"

    /** `UserInfo.FLAG_MANAGED_PROFILE`。`pm list users` はフラグを 16 進で出す。 */
    private const val FLAG_MANAGED_PROFILE = 0x20

    /** 前提がないときに失敗にするか。 */
    val required: Boolean
        get() = InstrumentationRegistry.getArguments().getString(REQUIRE_ARGUMENT).toBoolean()

    /** 前提がない。[required] なら失敗にし、そうでなければ記録して戻る。 */
    fun missing(reason: String) {
        if (required) fail("仕事用プロファイルの前提がない（$REQUIRE_ARGUMENT=true）: $reason")
        Log.w(TAG, "仕事用プロファイルの検査を飛ばした: $reason")
    }

    /** 端末の仕事用プロファイル。[handle] はこのアプリから見える `UserHandle`。 */
    class WorkProfile(
        val id: Int,
        val name: String,
        val handle: UserHandle,
    ) {
        /** テストのために作ったプロファイルか。 */
        val isTestProfile: Boolean get() = name == TEST_PROFILE_NAME
    }

    /**
     * 自分のプロファイルグループの管理対象プロファイル（仕事用）。なければ null。
     *
     * `LauncherApps.getProfiles` の自分以外には、クローンなど仕事用でないプロファイルも入りうるので、
     * `pm list users` の FLAG_MANAGED_PROFILE で仕事用に絞る（UserManager の判定は自分のユーザーについてしか公開されていない）。
     */
    fun find(device: DeviceShell): WorkProfile? {
        val visible =
            InstrumentationRegistry
                .getInstrumentation()
                .targetContext
                .getSystemService(LauncherApps::class.java)
                .profiles
                .filter { it != Process.myUserHandle() }
                .associateBy(::userId)
        return managedUsers(device).firstNotNullOfOrNull { (id, name) -> visible[id]?.let { WorkProfile(id, name, it) } }
    }

    /** OS のユーザーの番号（`UserHandle.getIdentifier` は公開されていないので、文字列の形から読む）。 */
    fun userId(user: UserHandle): Int = Regex("""\{(\d+)\}""").find(user.toString())!!.groupValues[1].toInt()

    /** `pm list users` の管理対象プロファイルの番号と名前。 */
    private fun managedUsers(device: DeviceShell): List<Pair<Int, String>> =
        Regex("""UserInfo\{(\d+):([^:]*):([0-9a-fA-F]+)\}""")
            .findAll(device.shell("pm list users"))
            .filter { it.groupValues[3].toInt(16) and FLAG_MANAGED_PROFILE != 0 }
            .map { it.groupValues[1].toInt() to it.groupValues[2] }
            .toList()

    /**
     * テストで作った仕事用プロファイル [profile] を消す。消す直前に、番号と名前をもう一度確かめる。
     */
    fun remove(
        device: DeviceShell,
        profile: WorkProfile,
    ) {
        check(profile.isTestProfile) { "テストで作ったのでない仕事用プロファイル（${profile.name}）は消さない" }
        check((profile.id to TEST_PROFILE_NAME) in managedUsers(device)) { "消す直前に仕事用プロファイル ${profile.id} を確かめられない" }
        device.shell("pm remove-user ${profile.id}")
    }

    /**
     * テスト用の仕事用プロファイルを作ってロック解除まで動かし、個人用に入っているテスト用のアプリをすべて入れる。
     *
     * テスト用の DPC（デバイスポリシーを管理するアプリ）なしでも、shell の権限で作れる（API 28 と 37 のエミュレータで確かめた。2026-12-02）。
     * 読み取り処理はロック解除まで仕事用を読まないので、`running` ではなく `RUNNING_UNLOCKED` まで待つ。
     */
    fun create(device: DeviceShell): WorkProfile {
        val packages =
            device
                .shell("pm list packages --user 0 ${DeviceShell.TEST_APP_PREFIX}")
                .lines()
                .map { it.removePrefix("package:").trim() }
                .filter { it.isNotEmpty() }
        check(packages.isNotEmpty()) { "個人用にテスト用のアプリがない" }
        val output = device.shell("pm create-user --profileOf 0 --managed $TEST_PROFILE_NAME")
        val id =
            Regex("""created user id (\d+)""")
                .find(output)
                ?.groupValues
                ?.get(1)
                ?.toInt()
                ?: throw AssertionError("仕事用プロファイルを作れなかった: $output")
        // API 28 の am start-user は -w（動き出すまで待つ）を受け付けない
        device.shell("am start-user $id")
        device.waitFor("仕事用プロファイルのロックが解ける") { "RUNNING_UNLOCKED" in device.shell("am get-started-user-state $id") }
        for (packageName in packages) {
            val result = device.shell("cmd package install-existing --user $id $packageName")
            check("installed for user" in result) { "$packageName を仕事用プロファイルに入れられない: $result" }
        }
        var work: WorkProfile? = null
        device.waitFor("仕事用プロファイルが LauncherApps に見える") {
            work = find(device)?.takeIf { it.id == id }
            work != null
        }
        return work!!
    }
}
