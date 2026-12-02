// SPDX-License-Identifier: Apache-2.0

pluginManagement {
    // 自前の Gradle プラグイン（マニフェストの検査など）
    includeBuild("build-logic")
    repositories {
        google {
            content {
                includeGroupByRegex("com\\.android.*")
                includeGroupByRegex("com\\.google.*")
                includeGroupByRegex("androidx.*")
            }
        }
        mavenCentral()
        gradlePluginPortal()
    }
}

plugins {
    // PC に JRE しかなくても、コンパイルとテストに使う JDK を Gradle が取得できるようにする。
    // settings のプラグインにはバージョン一覧を使えないので、バージョンをここに書く
    id("org.gradle.toolchains.foojay-resolver-convention") version "1.0.0"
}

dependencyResolutionManagement {
    repositoriesMode.set(RepositoriesMode.FAIL_ON_PROJECT_REPOS)
    repositories {
        google {
            content {
                includeGroupByRegex("com\\.android.*")
                includeGroupByRegex("com\\.google.*")
                includeGroupByRegex("androidx.*")
            }
        }
        mavenCentral()
    }
}

rootProject.name = "piu-search"

include(
    ":core:text",
    ":core:reading",
    ":core:search",
    // 索引と記録のスナップショットと、同期・記録の規則（data の記録のアクターから使う。app からはまだ使わない）
    ":core:state",
    ":data",
    ":app",
    // R8 を通した版（app の benchmarkRelease）を外から試すインストルメンテーションテスト（APK に入らない）
    ":release-test",
    // 起動の速さの計測と Baseline Profile の生成（APK に入らない。check に入れない）
    ":benchmark",
    // 辞書リソースの検査（APK に入らない）
    ":tools:dict",
    // インストルメンテーションテストで端末に入れるテスト用のアプリ（APK に入らない）。確かめることは各アプリの AndroidManifest.xml の冒頭
    ":test-apps:common",
    ":test-apps:transit",
    ":test-apps:maps",
    ":test-apps:browser",
    ":test-apps:browser-secondary",
    ":test-apps:camera",
    ":test-apps:mail",
    ":test-apps:game",
    ":test-apps:yahoo",
    ":test-apps:no-launcher",
    ":test-apps:two-launchers",
    ":test-apps:label-ja-only",
    ":test-apps:label-inline",
    ":test-apps:split",
    ":test-apps:split:feature",
)
