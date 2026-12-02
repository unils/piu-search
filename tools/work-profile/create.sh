#!/usr/bin/env bash
# SPDX-License-Identifier: Apache-2.0
#
# つないだ端末（エミュレータ）にテスト用の仕事用プロファイル（名前は piu-test-work）を作ってロック解除まで動かし、
# 個人用に入っているテスト用のアプリを入れる。仕事用プロファイルのインストルメンテーションテストの前提を、CI の仕事用の枠と手元でそろえるため。
#
#   ./gradlew :test-apps:installTestApps
#   tools/work-profile/create.sh
#   ./gradlew connectedDebugAndroidTest -Pandroid.testInstrumentationRunnerArguments.requireWorkProfile=true
#
# 端末は adb の決まりで選ぶ（複数つないでいるときは ANDROID_SERIAL）。
# piu-test-work がすでにあればそれを使う。別の名前の仕事用プロファイル（利用者の本物の仕事用プロファイルかもしれない）があれば、
# テスト用のアプリを入れず、何も変えずに止める。テストはこの名前のプロファイルだけを消して作り直す。
# テスト用の DPC（デバイスポリシーを管理するアプリ）は要らない。shell の権限で作れる（API 28 と 37 のエミュレータで確かめた。2026-12-02）。
# 作ったプロファイルは AVD に残る。消すときは adb shell pm remove-user <番号>。
set -euo pipefail

name=piu-test-work
prefix=jp.piu.search.testapp.

# 管理対象のプロファイルの「番号 名前」（pm list users の行の 3 つ目の値がフラグ。0x20 が FLAG_MANAGED_PROFILE）
managed() {
  adb shell pm list users | tr -d '\r' | sed -n 's/.*UserInfo{\([0-9]*\):\([^:]*\):\([0-9a-fA-F]*\)}.*/\1 \3 \2/p' |
    while read -r id flags user_name; do
      if (( 0x$flags & 0x20 )); then echo "$id $user_name"; fi
    done
}

packages=$(adb shell pm list packages --user 0 "$prefix" | tr -d '\r' | sed 's/^package://')
[[ -n $packages ]] || { echo "個人用にテスト用のアプリがない（先に :test-apps:installTestApps）" >&2; exit 1; }

id=
while read -r existing user_name; do
  [[ -n $existing ]] || continue
  if [[ $user_name != "$name" ]]; then
    echo "テスト用でない仕事用プロファイル（$existing: $user_name）がある。使わずに止める" >&2
    exit 1
  fi
  id=$existing
done < <(managed)

created=
cleanup() {
  if [[ -n $created ]]; then
    echo "途中で失敗したので、作った仕事用プロファイル $created を消す" >&2
    adb shell pm remove-user "$created" >/dev/null || true
  fi
}
trap cleanup ERR

if [[ -z $id ]]; then
  out=$(adb shell pm create-user --profileOf 0 --managed "$name" | tr -d '\r')
  id=$(sed -n 's/.*created user id \([0-9]*\).*/\1/p' <<<"$out")
  [[ -n $id ]] || { echo "仕事用プロファイルを作れなかった: $out" >&2; exit 1; }
  created=$id
fi

# 読み取り処理はロック解除まで仕事用を読まないので、running ではなく RUNNING_UNLOCKED まで待つ。
# API 28 の am start-user は -w（動き出すまで待つ）を受け付けない
adb shell am start-user "$id" >/dev/null
unlocked() { adb shell am get-started-user-state "$id" | grep -q RUNNING_UNLOCKED; }
for _ in $(seq 60); do
  unlocked && break
  sleep 1
done
unlocked || { echo "仕事用プロファイル $id のロックが解けない" >&2; false; }

for package in $packages; do
  result=$(adb shell cmd package install-existing --user "$id" "$package" 2>&1 | tr -d '\r' || true)
  [[ $result == *"installed for user"* ]] || { echo "$package を入れられない: $result" >&2; false; }
done
trap - ERR
echo "仕事用プロファイル $id にテスト用のアプリを $(wc -w <<<"$packages") 個入れた"
