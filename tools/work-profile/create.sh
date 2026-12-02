#!/usr/bin/env bash
# SPDX-License-Identifier: Apache-2.0
#
# つないだ端末（エミュレータ）に仕事用プロファイルを作って動かし、個人用に入っているテスト用のアプリを入れる。
# 仕事用プロファイルのインストルメンテーションテストの前提を、CI の仕事用の枠と手元でそろえるため。
#
#   ./gradlew :test-apps:installTestApps
#   tools/work-profile/create.sh
#   ./gradlew connectedDebugAndroidTest -Pandroid.testInstrumentationRunnerArguments.requireWorkProfile=true
#
# 端末は adb の決まりで選ぶ（複数つないでいるときは ANDROID_SERIAL）。仕事用プロファイルがすでにあれば作らず、それを使う。
# テスト用の DPC（デバイスポリシーを管理するアプリ）は要らない。shell の権限で作れる（API 28 と 37 のエミュレータで確かめた。2026-12-02）。
# 作ったプロファイルは AVD に残る。消すときは adb shell pm remove-user <番号>。
set -euo pipefail

prefix=jp.piu.search.testapp.

# 管理対象のプロファイル（pm list users の行の 3 つ目の値がフラグ。0x20 が FLAG_MANAGED_PROFILE）
work_id() {
  adb shell pm list users | tr -d '\r' | sed -n 's/.*UserInfo{\([0-9]*\):[^:]*:\([0-9a-fA-F]*\)}.*/\1 \2/p' |
    while read -r id flags; do
      if (( 0x$flags & 0x20 )); then echo "$id"; break; fi
    done
}

id=$(work_id)
if [[ -z $id ]]; then
  out=$(adb shell pm create-user --profileOf 0 --managed work | tr -d '\r')
  id=$(sed -n 's/.*created user id \([0-9]*\).*/\1/p' <<<"$out")
  [[ -n $id ]] || { echo "仕事用プロファイルを作れなかった: $out" >&2; exit 1; }
fi

# API 28 の am start-user は -w（動き出すまで待つ）を受け付けないので、ユーザーの一覧で待つ
adb shell am start-user "$id" >/dev/null
for _ in $(seq 60); do
  adb shell pm list users | grep -q "{$id:.*} running" && break
  sleep 1
done
adb shell pm list users | grep -q "{$id:.*} running" || { echo "仕事用プロファイル $id が動かない" >&2; exit 1; }

packages=$(adb shell pm list packages --user 0 "$prefix" | tr -d '\r' | sed 's/^package://')
[[ -n $packages ]] || { echo "個人用にテスト用のアプリがない（先に :test-apps:installTestApps）" >&2; exit 1; }
for package in $packages; do
  adb shell cmd package install-existing --user "$id" "$package" >/dev/null
done
echo "仕事用プロファイル $id にテスト用のアプリを $(wc -w <<<"$packages") 個入れた"
