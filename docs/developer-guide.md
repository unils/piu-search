# 開発環境と検査の手順

手元で開発環境を作り、ビルド・静的検査・インストルメンテーションテスト・起動時間の計測を行う手順をまとめる。参加方針やコード・コミットの規約は [CONTRIBUTING.md](../CONTRIBUTING.md) にある。

## ディレクトリとモジュール

| ディレクトリ | 内容 |
|---|---|
| `app/` | アプリ本体（画面と起動方法） |
| `core/text/` | 文字の正規化、かなとローマ字の変換 |
| `core/reading/` | 形態素解析（Kuromoji）による読みの付与 |
| `core/search/` | 索引、照合と並べ替え、ジャンルの語彙、学習の規則 |
| `core/state/` | 索引と利用記録のスナップショットおよび規則（同期の計画と適用、記録の操作） |
| `data/` | 端末のアプリ情報の取得とデータベース |
| `build-logic/` | 独自の Gradle プラグイン（マニフェストや依存関係などの検査） |
| `release-test/` | リリース版（R8 による最適化を通したもの）を外から操作するインストルメンテーションテスト |
| `benchmark/` | 起動時間の計測と Baseline Profile の生成 |
| `test-apps/` | インストルメンテーションテストで端末に入れる、テスト用の小さなアプリ |
| `tools/dict/` | 辞書データ（ブランド名の読み辞書など）の検査 |
| `tools/reproducible-build/` | 同じソースコードから同じ APK がビルドできるかの確認 |
| `config/detekt/` | 静的解析（detekt）の設定 |
| `docs/` | 要件・設計・調査・決定の記録と、開発・リリース手順 |
| `fastlane/metadata/` | F-Droid 向けの説明文と更新履歴 |

`core/` の 4 モジュールは Android に依存しない純粋な Kotlin で書かれており、JVM の上だけでテストできる。`release-test/`・`benchmark/`・`test-apps/`・`tools/` はテストと検査のためのもので、配布する APK には含まれない。

## 開発環境の構築

以下は Linux（Ubuntu 26.04）で確認した手順である。

### Java

Gradle 9 を動かすために、Java 17 以上の実行環境（JRE で構わない）が必要である。**JDK を別に入れる必要はない**。コンパイルとテストに使う JDK 21 は、Gradle の toolchain（指定したバージョンの JDK を探し、なければ自動で取得する機能。foojay プラグイン）が `~/.gradle/jdks/` に取得する。

```bash
java -version   # 17 以上であれば動作します
```

### Android SDK とエミュレータ

アプリが対応する端末は Android 9（API 28）以上であり、`test-apps` も同じ最小 SDK を共有する。

SDK のコンポーネントは `android sdk`（Android SDK Command-line Tools に含まれる Android CLI。[公式の文書](https://d.android.com/tools/agents/android-cli)）でインストールする。旧来の `sdkmanager` も動くが、非推奨の警告が出る。

1. Command-line Tools を取得し、`~/Android/Sdk/cmdline-tools/latest` に置く。ファイル名と SHA-256 は <https://developer.android.com/studio#command-line-tools-only> の値を使う（以下は 2026-10-27 時点の値である）。

   ```bash
   mkdir -p ~/Android/Sdk/cmdline-tools && cd ~/Android/Sdk/cmdline-tools
   curl -fLO https://dl.google.com/android/repository/commandlinetools-linux-15859902_latest.zip
   echo "4e4c464f145a7512b57d088ac6c278c03c9eea610886b35a5e0804e74eedf583  commandlinetools-linux-15859902_latest.zip" | sha256sum -c
   unzip -q commandlinetools-linux-15859902_latest.zip && mv cmdline-tools latest
   rm commandlinetools-linux-15859902_latest.zip
   ```

2. ビルドに必要なパッケージを入れる。パッケージ名は `/` で区切る（`sdkmanager` の `;` ではない）。

   ```bash
   ~/Android/Sdk/cmdline-tools/latest/bin/android --sdk="$HOME/Android/Sdk" sdk install \
       platform-tools platforms/android-37.1 build-tools/36.0.0
   ```

   コンパイルに使う Android SDK バージョン（`compileSdk`）は 37.1 である。37.1 は Android 17 のマイナー API レベル（API を追加するだけで、`targetSdk` に結び付いた挙動変更を持たないリリース）で、Compose 1.13 が要求する。バージョンは `gradle/libs.versions.toml` の `compileSdk` と `compileSdkMinor` にあり、全モジュールが同じ値を使う。`targetSdk` は 37 のままである（マイナー API レベルは `targetSdk` に指定できない）。platform が入っていなければ、AGP がビルド時に自動で取得する（ライセンスへの同意が `~/Android/Sdk/licenses/` に記録済みの場合）。

   **`android sdk install` は、パッケージのライセンスへの同意を尋ねずに自動で記録する**（`~/Android/Sdk/licenses/` に書き込む。2026-10-27 に CLI 1.1.16717390 で確認）。実行する前に、Android SDK のライセンス（<https://developer.android.com/studio/terms>）を読んでおく。

3. インストルメンテーションテスト（エミュレータや実機の上で動くテスト）を手元で実行する場合は、エミュレータとシステムイメージも入れ、仮想端末（AVD）を作る。Linux ではエミュレータの高速化に KVM が必要である（ユーザーを `kvm` グループに入れ、ログインし直す）。

   ```bash
   ~/Android/Sdk/cmdline-tools/latest/bin/android --sdk="$HOME/Android/Sdk" sdk install \
       emulator system-images/android-37.0/default/x86_64 system-images/android-28/default/x86_64
   ~/Android/Sdk/cmdline-tools/latest/bin/avdmanager create avd -n api37 \
       -k "system-images;android-37.0;default;x86_64" -d pixel_8
   ```

   エミュレータのイメージは 37.0 を使う。37.1 のイメージは Google APIs を含む 16 KB ページのものしか配られておらず、素のイメージ（`default`）がない（2026-12-01 に `sdk list` で確認）。

入れたパッケージは `android --sdk="$HOME/Android/Sdk" sdk list` で確認できる。

**Android CLI は、実行したコマンド名などの利用状況を既定で Google に送る**（[公式の文書](https://developer.android.com/tools/agents/android-cli)の「データの収集」。`sdkmanager` も内部で Android CLI を使う）。送信を止めるには、すべての実行に効く設定ファイルに書いておく。

```bash
echo '--no-metrics' >> ~/.androidrc
```

SDK の場所を Gradle に教えるには、リポジトリのルートに `local.properties` を作る（PC ごとにパスが異なるため、git の管理外である）。環境変数 `ANDROID_HOME` を設定してもよい。

```bash
echo "sdk.dir=$HOME/Android/Sdk" > local.properties
```

## ビルドと検査

デバッグ版の APK は `./gradlew :app:assembleDebug` でビルドでき、`app/build/outputs/apk/debug/` に出力される。

Pull Request を出す前に、CI と同じ構成の検査を手元で通す。

```bash
./gradlew --console=plain --no-build-cache clean check :app:assembleDebug :app:assembleRelease assembleAndroidTest
```

`:release-test` または `:benchmark` を変えたときは、続けて次のコマンドも実行する（CI の `check` は、R8 がもう 1 回走って時間がかかり、壊れるのもテストコードのコンパイル程度のため、これらをビルドしない）。上のコマンドと 1 回にまとめると、Gradle のメモリ使用量が 9 GB を超えることがある（2026-11-03 に 9 GB の制限下で停止したことを確認）。

```bash
./gradlew --console=plain --no-build-cache :release-test:assembleBenchmarkRelease :benchmark:assembleBenchmarkRelease :benchmark:assembleNonMinifiedRelease
```

`check` には次の検査が含まれる。

| 検査 | ツール | 失敗したときの対処 |
|---|---|---|
| 書式・ライセンスヘッダー | Spotless ＋ ktlint | `./gradlew spotlessApply` で自動修正する |
| Android 特有の誤り | Android Lint（警告も失敗扱い） | 修正する。抑える場合は理由を添えて `lint.xml` に書く |
| 単体テスト・評価セット・スクリーンショット | JUnit 6（`core:*`・`build-logic`）、JUnit 4 ＋ Robolectric ＋ Roborazzi（`data`・`app`） | レポートは `*/build/reports/tests/` に出る。評価セットとスクリーンショットの更新は [CONTRIBUTING.md](../CONTRIBUTING.md#テストと基準の更新) を参照 |
| 行の網羅率 | Kover（`core:*` の行カバレッジがモジュールごとに 80% 未満で失敗） | テストを追加する。数値を上げるためだけのテストは書かない |
| 公開 API の KDoc | detekt（`config/detekt/detekt.yml`） | 公開 API に KDoc を書く |
| `core:*` の依存関係 | `build-logic` の `checkCoreDependencies` | `core:*` に Android ライブラリを入れない |
| ブランド名辞書の書式 | `tools:dict` の `checkBrandTable` | 出力された行番号の箇所を直す |
| データベースのスキーマ | Room（`data/schemas/` の JSON）・`ReleasedFormatTest` | `ReleasedFormatTest` がリリース済みの形式との一致を検査する。テーブル定義を変えたら、ビルドで書き出された JSON をコミットする（CI は `git status --porcelain -- data/schemas` の結果が空であることを確かめ、差分だけでなく追加し忘れも検査する）。手順は[データベースの形式を変えるとき](#データベースの形式を変えるとき)を参照 |
| マニフェストの権限 | `build-logic` の `check<Variant>ManifestPermissions` | `INTERNET` と `QUERY_ALL_PACKAGES` を持たせない |
| 依存ライブラリのライセンス | Licensee（一覧は `app/build/reports/licensee/`） | 許可一覧（`app/build.gradle.kts`）にないライセンスの依存は入れない |

detekt が `Could not initialize class ...PluginEnabler` で落ちたときは、`./gradlew --stop` で Gradle デーモンを止めてから実行し直す（KSP を追加したときに一度発生。原因は未確認）。

### F-Droid 掲載用のスクリーンショット

F-Droid がアプリのページに表示する掲載用の画像は、`fastlane/metadata/android/ja-JP/images/phoneScreenshots/` と `en-US/images/phoneScreenshots/` の `1.png`〜`5.png`（1080×1920）に置く。F-Droid は、そのバージョンのソースに含まれる `fastlane/` の画像を使う。

画像は実機やエミュレータでは撮らず、`app` の単体テスト `StoreScreenshotTest`（Robolectric）で描画する。評価セット（`core/search/src/test/resources/eval/apps.tsv`）から選んだ架空の端末のアプリ 45 個の名前・パッケージ名・ジャンル・提供元をテストの `APPS` に写し（評価セットとの同期は自動ではない）、本物の検索索引の生成処理に流して実際の `SearchScreen` を描くため、結果の並びと一致項目は本物の照合結果になる。アイコンには名前の頭文字と色だけの簡単なものを使い、実在するアプリのアイコンや他社の商標のロゴは使わない。端末の言語は `@Config(qualifiers)` で切り替え、日本語と英語のそれぞれで次の 5 画面を書き出す。

1. 提供元で引く例（日本語「らくてん」・英語「rakuten」）
2. ジャンルで引く例（「ちず」・「map」）
3. 空の検索語の「よく使うアプリ」「最近使ったアプリ」
4. 表記ゆれ・ローマ字の例（「ぺい」・「tenki」）
5. すべてのアプリの一覧

画面が少し変わるたびに掲載用の画像の差分で検査が落ちないよう、このテストは `check` には入れない。Gradle プロパティ `-PstoreScreenshots` を付けない場合は `app` の単体テストから除外され、付けたときだけテスト対象に入って Roborazzi の比較（verify）を通さずに画像を書き込む。画面を変えたときは、リリースの前に次のコマンドで画像を作り直し、差分を確認してからコミットする。

```bash
./gradlew :app:testDebugUnitTest -PstoreScreenshots --tests 'jp.piu.search.StoreScreenshotTest'
```

## データベースの形式を変えるとき

利用者の端末には過去にリリースしたどのバージョンの DB が残っているか分からず、複数のバージョンを飛ばして更新されることもある。Room（AndroidX の SQLite ライブラリ）で扱う DB をはじめ、学習データなどの記録を失わせずに形式を変える手順をまとめる。

### 変更の種類と対応

利用者の記録（学習・起動の記録・インストール識別子）は `piu.db` に保存する。テーブル定義は Room の `@Entity` アノテーションで表し、`piu.db` の分は `RecordsRows.kt` と `RecordsRoomDatabase.kt` にある。

| 変えるもの | すること |
|---|---|
| `piu.db` のテーブル定義 | `RecordsRoomDatabase.VERSION` を 1 上げ、マイグレーション（古い DB を新しい形式へ変換する処理）を書く。データは消せないため、`fallbackToDestructiveMigration`（移行できないときに DB を破棄して作り直す Room の設定）を使っていない |
| `piu.db` に保存した値の意味や書式（テーブル定義は同じ。例: `TextNormalizer` による検索語の正規化の規則） | 同じく `RecordsRoomDatabase.VERSION` を 1 上げ、保存済みの値をマイグレーションで変換する。テーブル定義が変わらないため、どのテストも自動では気づかない |
| `index.db`（索引）のテーブル定義、または行のバイト列の形式（`StateCodec`） | `IndexRoomDatabase.VERSION` を 1 上げ、書き出された JSON とテストを更新する（手順は下の「index.db を変える手順」を参照）。Room が古い DB を破棄し、次の同期で端末から作り直すため、マイグレーションは要らない |
| 設定（SharedPreferences: Android のキーと値の組を保存する領域。`SettingsStore`） | バージョンを持たない。知らない値は既定値として読むため、保存済みのキーの名前や enum の名前を変えると、利用者の設定が既定に戻る |
| 学習データの書き出しファイル（JSON。`LearningBackup`） | DB とは別に `LearningBackup.VERSION` を持つ。アプリより新しいバージョンのファイルは読み込まず、以前のバージョンのファイルは読めるように保つ |

検索キーの作り方の変更（`SearchIndexVersion`）は DB の形式の変更ではない（[architecture.md](design/architecture.md#索引の作成と更新)）。ただし、正規化の規則を変えるときは、`SearchIndexVersion` を上げることに加えて、上の表の 2 行目のとおり保存済みの検索語もマイグレーションで変換する。なお、保存済みの検索語（`learned.query`）に入っているのは `TextNormalizer.strict` の結果（厳密形）だけである。緩い形（`TextNormalizer.loose`）の規則だけを変えるなら、保存済みの検索語の変換は要らない。また、`SearchIndexVersion` を上げたときは、バージョンを固定している `SearchIndexVersionTest`（`core:search`）の期待値も更新する。

### piu.db を変える手順

1. テーブル定義を変える前に `RecordsRoomDatabase.VERSION` を 1 上げる。ビルドすると Room が、その時点のバージョン番号の JSON（`data/schemas/jp.piu.search.data.records.RecordsRoomDatabase/<バージョン>.json`）を書き出す。番号を上げずにビルドすると、リリース済みのバージョンの JSON が新しい定義で上書きされてしまう。上書きしてしまったら、`git restore` でその JSON を戻し、`./gradlew :data:clean` で前のビルドの書き出し（`data/build` の中間出力）も消してから、バージョンを上げてビルドする。前に release もビルドしていると、その中間出力が残っていて、`git restore` で戻すだけでは次のビルドが同じ JSON をまた上書きするためである。
2. `RecordsMigrations.kt` に 1 つ前のバージョンから新しいバージョンへの `Migration` を書き、`RecordsRoomDatabase.MIGRATIONS` の末尾に足す。
   - Room は端末の DB のバージョンから現在のバージョンまで `MIGRATIONS` を順に適用するため、バージョンを飛ばした更新のための直通のマイグレーションは要らない。その代わり、途中のどれか 1 つでも消したり変えたりすると古いバージョンからの更新が壊れる。**リリースしたバージョンのマイグレーションと JSON は変えず、消さない。**
   - Room はマイグレーションをトランザクションの中で実行するため、途中で終了しても元のバージョンのまま残り、次に開いたときにやり直す。
   - 列を足すときは、SQL と `@ColumnInfo` の既定値を同じ値にそろえる。Room はマイグレーションの直後に実際のテーブル構造をテーブル定義と比べ、`@ColumnInfo` に書いた既定値と違えば失敗にする。マイグレーションのないふつうの起動で比べるのは identity hash（定義から計算する識別値）だけである。

     ```kotlin
     // マイグレーション（RecordsMigrations.kt）
     db.execSQL("ALTER TABLE … ADD COLUMN … NOT NULL DEFAULT …")

     // テーブル定義（@Entity）
     @ColumnInfo(defaultValue = …)
     ```

   - アプリが対応する最小の API 28 の SQLite は 3.22 である。`INSERT … ON CONFLICT … DO UPDATE`（3.24 から）、`ALTER TABLE … RENAME COLUMN`（3.25 から）、`ALTER TABLE … DROP COLUMN`（3.35 から）のように、それより新しい SQL の構文は使えない。`data` の単体テストは API 37 を指定した Robolectric で動いており、その SQLite は 3.50 である（API 28 を指定しても 3.32 になる）。そのため、これらの構文はどれも単体テストを通ってしまい、API 28 の端末やエミュレータで初めて落ちる。
   - プロファイル別の記録を持つテーブルを新しく足すときは、`learned`（学習データのテーブル）と `launch_stat`（起動の記録のテーブル）を名指ししている 3 か所にも加える。対象は、別の端末から移した DB の整理（`RecordsInstallationGuard`）、DB にあるプロファイルの一覧（`RecordsDao.serials`）、削除されたプロファイルの行の削除（`RecordsDatabase.write` の `deleteSerials`）である。加えないと、なくなったプロファイルの記録が残る。

3. 正規化の規則を変えるなどして保存済みの検索語（`learned.query`）を変換するときは、衝突する行を 1 行にまとめる。
   - DB から読むときは検索語を正規化し直さない（書き出しファイルを読み込むときはし直す）。変換しないと、古い規則で保存した検索語が新しい規則で正規化した検索語と一致しなくなり、学習が効かなくなる。
   - `learned` の主キーは（プロファイル・パッケージ・Activity・検索語）である。変換した結果として別々だった行が同じ検索語になると主キーが衝突するため、1 行にまとめる必要がある。
   - まとめ方は書き出しファイルの読み込み（`LearnedMemory.merged`）と同じ考え方にそろえ、回数は大きいほう、自動学習フラグと非表示設定フラグはどちらかにあれば残す。最後に使った時刻は新しいほうを残す（読み込みでは読み込んだ時刻にそろえているが、マイグレーションでは利用者が使ったわけではないため、そうしない）。
   - 変換した結果、空になるか 64 コードポイントを超えた検索語（`LearningLimits.accepts` が受け付けないもの）の行は捨てる。
   - 行を 1 つずつ `UPDATE` すると、まだ変換していない別の行と主キーが衝突して失敗することがある（たとえば A が B に、B が C に変わるとき）。全部の行を読み、メモリの中で変換してまとめてから、テーブルの中身を入れ替える。
   - マイグレーションの中から現在の `TextNormalizer` を呼ぶと、次に規則を変えたとき、リリース済みのマイグレーションの結果まで変わる。規則を変えたときは、古いマイグレーションのテストの期待値も確かめる。
4. ビルドして、書き出された新しいバージョンの JSON をコミットに含める。バージョンを上げて増えた JSON は、git が追跡していない新しいファイルのため、`git add` が要る。追加し忘れても CI が見つける。
5. テストを更新する。
   - `ReleasedFormatTest`（`data`）の表に新しいバージョンの行を足す。新しいバージョンの行を足さずに一度動かすと、失敗のメッセージの「but was」に足すべき値が出る。JSON の `identityHash` を使ってもよい。リリースしたバージョンの行は変えない。
   - `RecordsMigrationTest` で現在のバージョンに直接書いてある数を新しいバージョンにする。「1 つ前のバージョンから新しいバージョンへ」のテストと、すべての古いバージョンから新しいバージョンまでの 1 段階ずつのマイグレーションおよび一度に開く経路の両方を通す。足した列の値や変換した値も比べる。「すべての古いバージョンから」のテスト 2 つ（`everyOlderVersion…`）はバージョン 1〜5 だけを回し、バージョン 6 は別のテスト（`version6IsMigratedTo7…`）にある。バージョン 6 と 7 からの 1 段階ずつの経路と一度に開く経路も漏らさない。
   - `RecordsMigrationTest` では、バージョン 1〜6 の DB は `PiuRoomDatabase` のスキーマから、バージョン 7 以降の DB は `RecordsRoomDatabase` のスキーマから作る。バージョン 6 までは索引と記録が 1 つの DB で、バージョン 7 で分けたためである。テストの中では `MigrationTestHelper`（マイグレーションをテストする Room のヘルパー）を `old` と `records` の 2 つに分けている。バージョン 8 を足すなら、バージョン 7 の DB を `records` の側で作って 7 → 8 を確かめるテストを足し、バージョン 1〜6 から進める経路も 8 まで伸ばす。
   - `RecordsMigrationTest` で途中で終了したマイグレーションを確かめるテスト（`aMigrationEndedHalfway…`）は、6 → 7 のマイグレーションだけを渡して DB を開く。`VERSION` を 8 にすると、Room が 8 までの経路を作れずに別の例外で落ちるため、7 以降のマイグレーションも渡す。
   - `AppStartupTest`（`app`）には、起動した後の `piu.db` のバージョンを数で書いた箇所が 2 つある（`assertEquals(7, …)`）。これも新しいバージョンにする。
6. `docs/design/architecture.md` の[データの保存](design/architecture.md#データの保存)にあるバージョン番号・テーブルの表・移行の節を更新する。
7. リリースの前に、リリース済みの APK から上書き更新して確認する（下の節を参照）。

### index.db を変える手順

`index.db` は古い DB を破棄して作り直すため、マイグレーションは要らない。変更は次の手順で行う。

1. 変更の前に `IndexRoomDatabase.VERSION` を 1 上げる。
2. ビルドして、書き出された JSON（`data/schemas/jp.piu.search.data.index.IndexRoomDatabase/<バージョン>.json`）をコミットに含める。新しいファイルのため、`git add` が要る。
3. `ReleasedFormatTest` の `index.db` の表に行を足す。テーブル定義を変えずに `StateCodec` のバイト列だけを変えたときは、identity hash は前のバージョンと同じ値になる。
4. `StateCodecTest` の期待値を更新する。`StateCodecTest` はバイト列だけでなく `IndexRoomDatabase.VERSION` の値も固定しているため、テーブル定義だけを変えたときもバージョンの期待値を更新する。バイト列を変えたときは、固定したハッシュ（`PINNED`）も更新する。
5. `docs/design/architecture.md` の[データの保存](design/architecture.md#データの保存)にある `index.db` のバージョン番号とテーブルの説明を更新する。
6. リリースの前に、直前のリリースの APK から上書き更新して、索引が作り直されて検索できることを確かめる（手順は下の「リリース前の上書き更新の確認」を参照）。

### ReleasedFormatTest の役割

Room はテーブル定義から identity hash（定義から計算する識別値）を計算し、DB の `room_master_table` と JSON の両方に入れる。`ReleasedFormatTest`（`data`）はリリースした各バージョンの identity hash をテスト内に固定して持ち、新しく作った DB と書き出した JSON の両方と比べる。

このテストが見つけるのは、バージョンを上げずにテーブル定義を変えたことと、リリース済みの JSON が上書きされたままなことである。定義・マイグレーション・JSON の 3 つをそろって書き換えてバージョンを上げ忘れると、JSON と比べるマイグレーションのテストはすべて通ってしまう。しかし利用者の端末の DB は同じバージョン番号のまま構造だけが食い違うため、開けなくなる。

**テストが落ちたときは、テストの値を書き換えて通してはならない。** JSON を `git restore` で戻し、`./gradlew :data:clean` で中間出力も消してからバージョンを上げてビルドし、新しいバージョンの行を足す。まだリリースしていないバージョンの行だけは、形が決まるまで書き直してよい。なお、テーブル定義が変わらない値の意味や書式だけの変更は、このテストでは見つけられない。

### リリース前の上書き更新の確認

マイグレーションのテストは JSON から作った DB を使うため、実際に配布した APK が作った DB で最後に確かめる。端末の SQLite のバージョンが異なるため、エミュレータの `minSdk`（アプリが対応する最小の API レベル、API 28）と最新の API の両方で行う。

配布した APK はメンテナの鍵で署名しているため、新しい APK も同じ鍵で署名したものを使う。署名が違うと Android が上書きを拒む。メンテナの鍵がない開発者は、変更の前と後のソースから同じ PC でビルドしたデバッグ版どうしで代わりにできる。

1. 以前のリリースの APK を入れて開き、学習データ・非表示設定・起動の記録・設定を作る。
2. 署名が同じものどうしで新しい APK を上書きする（`adb install -r`）。少なくとも、いちばん古いリリースから直接更新する経路、直前のリリースから更新する経路、DB のバージョンが変わったリリースを 1 つずつ順に入れていく経路の 3 通りを試す。
3. 学習データ・非表示設定・起動回数・設定が残っていること、落ちないこと、検索結果が出ることを確かめる。

学習データは最後に使ってから 180 日で自動的に消える。確認のために DB に行を直接入れるときは、時刻を現在時刻にする。

### 古いバージョンに戻すこと（ダウングレード）

- Android は `versionCode` の小さい APK での上書きを拒む（`INSTALL_FAILED_VERSION_DOWNGRADE`）。そのため、新しいバージョンから古いバージョンへのマイグレーションは書かない
- 何らかの理由でアプリが知らない新しいバージョンの `piu.db` があった場合、記録の読み込みに失敗し、学習なしで検索は続く。DB は消さない（エミュレータで確認済み）
- `index.db` は、バージョンが下がったときも破棄して作り直す

## インストルメンテーションテスト

### 実行と前後の検査

インストルメンテーションテストは、エミュレータか実機をつないで `./gradlew connectedDebugAndroidTest` で実行する。実行前に、テスト用アプリ（`test-apps/`）が接続中のすべての端末に自動でインストールされる。テスト用アプリを入れるだけなら `./gradlew :test-apps:installTestApps`、消すなら `./gradlew :test-apps:uninstallTestApps` を使う（`installTestApps` は、更新テストに使う `transit` の `versionCode` 2 の APK を端末の `/data/local/tmp/` にも配置する）。対象端末を絞るときは環境変数 `ANDROID_SERIAL` を指定する。

インストルメンテーションテストは端末の既定のアシスタントとクイック設定のタイルを一時的に変更し、終了時に元へ戻す。タスクには前後の検査が付いている（`build-logic` の `piu.connected-test-checks`）。

- **実行前チェック（`checkNoAnrDialog`）**: 端末に ANR ダイアログ（「応答なし」）が出ていれば、テストを始めずに失敗させる。エミュレータの起動中に重いビルドを同時に回すと、SystemUI が起動を終えられずにこのダイアログを出すことがある。残ったままだと、テストの HOME キーでダイアログが閉じるときに SystemUI が終了し（logcat の `user request after error`）、再起動中のキー操作が失われて起動経路のテストが落ちる。エミュレータの起動が済んでからビルドする。ダイアログの有無は `adb shell dumpsys window windows | grep 'Application Not Responding'` で確認できる
- **実行後チェック（`verify<Variant>ConnectedTestCount`）**: 結果の XML（`*/build/outputs/androidTest-results/connected/<variant>/`）を読み、端末ごとのテスト実行数がソースの `@Test` の数に届かなければ失敗させる。`-Pandroid.testInstrumentationRunnerArguments.class=…` などで絞って実行したときは、1 件以上の実行を求める

手元で別署名の APK を入れて試した後は、インストルメンテーションテストの前に `adb uninstall jp.piu.search` でアンインストールする。以前の API 26 のテスト（現在はサポート対象外）で、本体が残ったままだとテスト対象の APK がインストールされず（`INSTALL_FAILED_ALREADY_EXISTS`）、テストが 0 件のまま終わることがあった（2026-11-02 に確認）。現在は上の件数チェックが検出する。

インストルメンテーションテストを続けて何度も実行する場合は、エミュレータを `-gpu lavapipe` で起動する。`-gpu swiftshader_indirect`（`android-emulator-runner` の既定）では、全体を 1 回実行するたびにエミュレータのプロセスのメモリが約 1 GB 増えて戻らない（エミュレータ 37.2.12.0・API 37 で 2026-11-02 に計測。`lavapipe` では 1 回あたり約 0.2 GB）。

### 仕事用プロファイル

仕事用プロファイルのインストルメンテーションテスト（`app` の `WorkProfileInstrumentedTest`）を手元で実行するときは、先にテスト用アプリを入れてから `tools/work-profile/create.sh` でテスト用の仕事用プロファイルを用意し、計測用の引数（instrumentation argument）`requireWorkProfile=true` を付けて実行する。

```bash
./gradlew :test-apps:installTestApps
tools/work-profile/create.sh
./gradlew connectedDebugAndroidTest -Pandroid.testInstrumentationRunnerArguments.requireWorkProfile=true
```

`tools/work-profile/create.sh` は、テスト用の DPC（デバイスポリシーを管理するアプリ）を使わず、shell の権限で `pm create-user --profileOf 0 --managed piu-test-work` を実行して仕事用プロファイルを作成し、個人用に入っているテスト用アプリを仕事用にもインストールする（API 28 と 37 のエミュレータで確認）。作成前に個人用にテスト用アプリがあるかを確認し、作成後に途中で失敗した場合はその回に作成したプロファイルを削除する。すでに `piu-test-work` があれば作成せずにそれを使い、別の名前の仕事用プロファイルがあれば何も変えずに停止する。プロファイルが動き出したかは、API 28 の `am start-user` が `-w`（動き出すまで待つ）を受け付けないため、`am get-started-user-state <番号>` が `RUNNING_UNLOCKED`（ロック解除まで完了）になるまで待つ。

テストの前提の扱いと注意点は次のとおりである。

- **引数 `requireWorkProfile`**: `-Pandroid.testInstrumentationRunnerArguments.requireWorkProfile=true` を渡すと、仕事用プロファイルがない場合やテスト用アプリが入っていない場合に仕事用プロファイルのテストを失敗にする。渡さない場合は、ログに記録して正常に戻る（手元の端末や、仕事用プロファイルを用意しない CI の枠向け。Assume で飛ばすと AGP の結果 XML に failure として残り紛らわしいため、この形にしている）。仕事用プロファイルは、クローンなど他の種類のプロファイルと取り違えないよう、`pm list users` の管理対象のフラグ（`0x20`）で見分ける
- **検証内容とプロファイル削除の安全策**: `WorkProfileInstrumentedTest` では、結果の切り替え・一時停止中の起動時の確認・仕事用の設定画面に加え、一時停止を解いた後に同じ画面のままアプリ自身の同期で仕事用の結果と一覧状態 `COMPLETE` が戻ること、および画面を開いたまま仕事用プロファイルを消したときに画面から仕事用の切り替えと「仕事用アプリに N 件」が消え、保存された記録（`piu.db`）から古いシリアル番号の学習・非表示設定・起動の記録がなくなって個人用の学習が残り、索引から仕事用のプロファイル別パッケージと一覧状態がなくなることを確認する。仕事用プロファイルを消すテストは、参加者の端末にある本物の仕事用プロファイルを消さないよう、`requireWorkProfile=true` かつプロファイル名が `piu-test-work`（テスト用に作成したもの）のときだけ動き、消す直前にも番号と名前を再確認する。消した後はテスト内で同じ名前のプロファイルを作り直すため、終了時のユーザー番号は開始時と変わる
- **API 28 での一時停止**: 一時停止の確認は `UiAutomation.adoptShellPermissionIdentity` を使うため API 29 以上でのみ行い、API 28 では記録して戻る（成功として数えられる）
- **API 37 のエミュレータで画面が潰れる現象**: 再起動せずにテストを続けて回すと、仕事用プロファイルの操作（仕事用の Activity を前に出す・一時停止・仕事用の設定画面）の後に、キーボード（IME）のウィンドウに表示の切り替えのアニメーションが残ったままになり、画面が潰れる（全ノードの高さが 0 になる）ことがある。エミュレータを再起動すると直る（CI は起動直後に 1 回回すだけなので影響を受けにくい）

作成したプロファイルは AVD に残る。後片付けでは `adb shell pm list users` でその時点の番号を確認し、`adb shell pm remove-user <番号>` で削除する。

### R8 を通した版のインストルメンテーションテスト

リリース版でだけ起きる不具合（R8 がクラス名を変えて同梱リソースが見つからなくなるなど）は、debug 版のインストルメンテーションテストでは見つからない。`:release-test` は、app の `benchmarkRelease`（Baseline Profile プラグインが release から作る build type。release と同じく R8 を通し、debug 鍵で署名するもの）を端末に入れ、アプリの外から UiAutomator と shell で操作して検証する。テストコード自体は R8 にかけない。

```bash
./gradlew :release-test:connectedBenchmarkReleaseAndroidTest
```

このテストでは次の 5 点を確認する。

- ローマ字・ブランド名辞書の読み（「やふー」）・漢字の検索語（Kuromoji）・ジャンルで検索結果が出ること
- プロセスを止めて開き直すと、保存した索引を読み戻して同期し（変わらないアプリは読み直さない）、起動の記録が残ること
- デジタルアシスタントとクイック設定のタイルから同じ検索画面が開くこと
- 設定画面から「索引の状態」と「報告用の診断情報」が開き、取得・作成エラーの理由が R8 で変わらない名前（`java.`・`android.` のクラス名か定義済みの理由のコード）のまま残ること
- アプリの例外のスタックトレースに行番号が残り、元のファイル名が出ない（`SourceFile` または null になる）こと

## 起動時間の計測と Baseline Profile

起動時間は `:benchmark`（Macrobenchmark）で計測する。エミュレータの性能に左右され、実行に数分かかるため、`check` には入れていない。計測対象は app の `benchmarkRelease`（R8 を通した版）である。

```bash
./gradlew :benchmark:connectedBenchmarkReleaseAndroidTest
```

結果は `benchmark/build/outputs/connected_android_test_additional_output/benchmarkRelease/connected/<端末>/jp.piu.search.benchmark-benchmarkData.json` に出力される。`StartupBenchmark` は、起動状態（`COLD`: コールドスタート・プロセスなし、`WARM`: ウォームスタート・プロセスあり・Activity 再生成）とコンパイル状態（`None`: 事前コンパイルなし、`BaselineProfile`: APK の Baseline Profile でコンパイル）の組み合わせごとに 15 回計測し、`timeToInitialDisplayMs`（最初の描画まで）と `timeToFullDisplayMs`（検索窓に入力フォーカスが移って入力できるまで。アプリの `reportFullyDrawn`）の中央値・最小・最大と各回の値を記録する。エミュレータの値はぶれるため、比較は同じ端末の前後だけで行う。

`FirstResultBenchmark` は、起動直後に検索語を入力してからその結果が出るまでの時間を計測する。アプリは、プロセスで最初に検索語を入力した時点から、その検索語の結果を画面の状態に当てた時点までを、logcat のタグ `PiuTiming` に `firstResult ms=…` として出力し、非同期のトレース区間 `PiuFirstResult`（Android 10 以上）を置く（描画は含まない）。`FirstResultBenchmark` はこの区間を、`BUILD`（毎回 `pm clear` してから開き、索引を全部作る）と `RESTORE`（保存した索引があり、プロセスがない状態から開く）についてそれぞれ 10 回計測する。エミュレータ（API 37）では、`BUILD` の中央値が約 0.15〜0.17 秒、`RESTORE` が 1 ms 未満であった。`FirstResultBenchmark` だけを実行するときは次のコマンドを使う。

```bash
./gradlew :benchmark:connectedBenchmarkReleaseAndroidTest -Pandroid.testInstrumentationRunnerArguments.class=jp.piu.search.benchmark.FirstResultBenchmark
```

Baseline Profile（起動に使うコードを事前にコンパイルしておく規則）は、公式の Baseline Profile Gradle プラグイン（`androidx.baselineprofile`。[公式の文書](https://developer.android.com/topic/performance/baselineprofiles/create-baselineprofile)）で生成する。生成した `baseline-prof.txt` と起動プロファイルの `startup-prof.txt` は `app/src/release/generated/baselineProfiles/` に置いてリポジトリにコミットし、release APK の `assets/dexopt/baseline.prof` に組み込む。ビルドのたびには生成しない（`automaticGenerationDuringBuild = false`。生成がエミュレータに依存するため、ビルドのたびに実行すると再現可能なビルドにならないためである）。画面や起動フローを大きく変えたときは、API 33 以上のエミュレータか実機をつないで生成し直す。

```bash
./gradlew :app:generateBaselineProfile
```

生成は app の `nonMinifiedRelease`（R8 を通さない版）で動き、R8 で難読化される前のクラス名で規則を書き出し、release ビルドで R8 が名前を合わせる。生成フローが検索結果を待つため、テスト用アプリは生成前に自動でインストールされる。

生成時には、起動してから検索窓に入力フォーカスが移るまでの処理を、起動プロファイル（Startup Profile、`startup-prof.txt`）としても収集する（`includeInStartupProfile = true`。[公式の文書](https://developer.android.com/topic/performance/baselineprofiles/dex-layout-optimizations)）。release ビルドでは、R8 がこのクラス群を先頭の `classes.dex` にまとめる（DEX レイアウト最適化。`dexLayoutOptimization = true`）。有効になっているかは、AAB の R8 メタデータで `classes.dex` が `"startup": true` になっていることで確認できる。

```bash
./gradlew :app:bundleRelease
unzip -p app/build/outputs/bundle/release/app-release.aab BUNDLE-METADATA/com.android.tools/r8.json | jq .dexFiles
```

## CI と手元の分担

- `check` ジョブ（書式・Lint・単体テストなど）は push と Pull Request のたびに自動で実行される
- CI（GitHub Actions）の `instrumented` ジョブは、無料ランナーではエミュレータの起動がタイムアウトすることがあるため、手動実行（`workflow_dispatch`）のときだけ動かす。仕事用プロファイルを用意しない枠（API 28 と 37。仕事用プロファイルのテストは記録して正常に戻る）に加え、API 37 で仕事用プロファイルを作る枠（ジョブ名 `instrumented (API 37.0, work profile)`）を 1 つ設け、テスト用アプリを入れて `tools/work-profile/create.sh` で仕事用プロファイルを作り、`requireWorkProfile=true` 付きで `connectedDebugAndroidTest` だけを回す（R8 を通した版のテストは仕事用プロファイルに関係しないため回さない。API 37 を選んだのは、一時停止の確認が API 29 以上でしかできないためと、枠を 2 つ足すよりエミュレータの時間を抑えられるためである）
- `:release-test` と `:benchmark` は `check` ではビルドしない。変更したときは上の 2 つ目のコマンドを手動で実行する
- セカンダリユーザーとプライベートスペースでの挙動は、実機・エミュレータでは確認していない
- 再現可能なビルド（同じソースコードから同じ APK ができること）は CI では確認していない。リリース時に `tools/reproducible-build/check.sh` で確認する（[release.md](release.md)）
