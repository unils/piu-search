# AGENTS.md

AI コーディングエージェント向けの要点。人向けの規約と詳しい手順は [CONTRIBUTING.md](CONTRIBUTING.md) にあり、こちらと食い違ったら CONTRIBUTING.md に従う。

## このリポジトリ

Android 端末に入っているアプリを、日本語の読み・表記ゆれ・ジャンルで探す検索アプリ。Kotlin と Jetpack Compose で書いている。設計は [docs/design/](docs/design/)、決定記録は [docs/decisions.md](docs/decisions.md)、リリース手順は [docs/release.md](docs/release.md)。

- `core/{text,reading,search}`: 正規化・読み・照合と学習。Android に依存しない Kotlin（JVM だけでテストする）
- `data`: 端末のアプリの索引とデータベース（Android ライブラリ）
- `app`: 画面と起動経路（Android アプリ）
- `release-test`・`benchmark`・`test-apps`: インストルメンテーションテストと計測。配布物に入らない
- `build-logic`: 自前の Gradle プラグイン（検査）

## コマンド

```bash
./gradlew spotlessApply   # 書式を整形
./gradlew check           # 書式・Lint・単体テスト・網羅率・KDoc・権限などの検査
./gradlew --console=plain --no-build-cache clean check :app:assembleDebug :app:assembleRelease assembleAndroidTest   # CI と同じ構成
./gradlew :core:search:test --tests "jp.piu.search.core.search.BrandTableTest"   # 1 つのテストだけ
./gradlew :core:search:updateEvalBaseline   # 評価セットの基準結果を更新（照合を意図して変えたときだけ。差分を Pull Request に載せる）
```

インストルメンテーションテスト（`connectedDebugAndroidTest` など）は実機かエミュレータが要る。手順は [docs/developer-guide.md](docs/developer-guide.md#インストルメンテーションテスト)。

Baseline Profile は公式の Gradle プラグイン（`androidx.baselineprofile`）で生成する。生成は `./gradlew :app:generateBaselineProfile`（API 33 以上の実機かエミュレータが要る）で、出力の `app/src/release/generated/baselineProfiles/`（`baseline-prof.txt` と起動プロファイルの `startup-prof.txt`）をコミットする。ビルドのたびには生成しない。R8 を通した版の検証と起動時間の計測は、プラグインが作る `benchmarkRelease` を対象にする（`:release-test:connectedBenchmarkReleaseAndroidTest`・`:benchmark:connectedBenchmarkReleaseAndroidTest`）。そのための build type を自前で追加しない。

## 規約

- コメント・KDoc・文書・コミットメッセージは日本語。識別子は英語。コメントは常体で、なぜそうしたかを書く
- 公開 API に KDoc を書く。新しい処理にはテストを書き、不具合を直すときは再現するテストを先に追加する
- `core:*` に Android ライブラリを入れない
- `INTERNET` と `QUERY_ALL_PACKAGES` 権限を追加しない。広告・解析・クラッシュ報告の機能やライブラリを入れず、Google Play 開発者サービスに依存しない
- 新しい権限・通信・依存ライブラリは、設計にないなら先に Issue で相談する
- 画面の文字列は `values/strings.xml`（英語）と `values-ja/strings.xml`（日本語）の両方に置く
- 秘密情報（署名鍵・パスワード・トークン）をコミットしない
- AI が書いたコミットには `Co-Authored-By:` の行を付ける
