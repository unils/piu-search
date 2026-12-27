# リリース手順

配布の仕組み、ソースコードから同じ APK をビルドできること（再現可能なビルド）の検証方法、およびメンテナが新しいバージョンをリリースする手順をまとめる。

## 配布の仕組みと署名鍵

配布先は、F-Droid の公式リポジトリと GitHub Releases の 2 か所だけである。どちらもメンテナの鍵で署名した同じ APK を配布する（[decisions.md](decisions.md) の 2026-11-14）。

F-Droid は、タグのソースコードから署名なしの APK を自分でビルドし、GitHub Releases に置いたメンテナの APK から署名をコピーして適用し、検証が通るか（ZIP としてバイト単位で一致するか）を確認する。通ればメンテナの APK をそのまま配布し、通らなければそのバージョンは F-Droid に公開されない。このため、メンテナの手元のビルドと F-Droid のビルドは、同じソースコードから同じ APK を生成しなければならない。

署名鍵とパスワードはメンテナだけが持ち、リポジトリと CI の外にバックアップを置いて管理する。メンテナの署名鍵を失うと、同じアプリとして更新を出せなくなる（Android は署名の異なる APK による上書きを拒否する）。

## 再現可能なビルドと検証

ビルド環境によって変わる情報（git のリモート URL とコミット、Google Play 向けの暗号化された依存情報）は APK に入れていない（`app/build.gradle.kts` の `vcsInfo` と `dependenciesInfo`）。Baseline Profile もリポジトリにコミットしたものを使い、ビルドのたびには生成しない。

特定のタグ（例: `v0.1.0`）から署名なしの APK をビルドするには、変更のない作業ツリーでビルドキャッシュを使わずに `clean` から実行する。

```bash
git switch --detach v0.1.0
git status --short   # 何も出ないこと
./gradlew --no-daemon --no-build-cache clean :app:assembleRelease
```

出力は `app/build/outputs/apk/release/app-release-unsigned.apk` である。

同じタグを 2 つの別ディレクトリに展開して順にビルドし、署名なしの APK がバイト単位で一致するかは次のスクリプトで確認できる。

```bash
tools/reproducible-build/check.sh v0.1.0
```

一致すれば終了コード 0 で終わる。一致しなければ、異なるファイルの一覧を出力し、比較した APK を `build/reproducible-build/` に残す。2 回のビルドで並列度を変えて試すときは、`WORKERS_A=4 WORKERS_B=2` のように環境変数を渡す。

この検査は同じ PC 上での確認であり、F-Droid のビルド環境との一致までは保証しない。F-Droid の環境での確認には、fdroiddata の CI がビルドジョブで使うコンテナイメージ `registry.gitlab.com/fdroid/fdroidserver:buildserver-trixie`（Debian 13、Debian の OpenJDK 21）を使う。コンテナは podman で起動し、fdroidserver がビルド用の VM に割り当てる既定値に合わせてメモリを 6 GiB（スワップなし）に制限する。コンテナ内で master ブランチの fdroidserver を使い、fdroiddata の `.gitlab-ci.yml` の `fdroid build` ジョブの手順にならって `fdroid build --verbose --test --refresh-scanner --on-server --no-tarball jp.piu.search:<versionCode>` を実行する。

Ubuntu のパッケージの fdroidserver（2.4.3）を手元で直接動かす方法は、本番と振る舞いが異なるため確認には使わない。ソースにバイナリが含まれていないか調べるスキャナーの前に `gradle clean` が走り、`build-logic` のコンパイル結果が残ってスキャナーに止められるほか（本番では起きない）、付属の `gradlew-fdroid`（F-Droid が Gradle のハッシュを確かめて取得する仕組み）が Gradle 9 のハッシュを持たないためである。

2026-12-02 に0.3.2 のコミット（`746bb47`）をこのコンテナ環境でビルドし、CPU 数を 6 と 2 にした両方で、署名なしの APK が手元のビルド（`tools/reproducible-build/check.sh`）とバイト単位で一致することを確認した。`fdroid build` が `Binaries` の URL から GitHub Releases の APK を取得して比べる検査（署名をコピーして検証が通るか）と、`AllowedAPKSigningKeys` による署名者の確認も通った。イメージの Android SDK には `android-33` までの platform しか入っていないが、ビルド中に AGP（Android Gradle Plugin）が `platforms;android-37.1` と build-tools 36.0.0 を自動で取得するため、`compileSdk` 37.1 でもビルドできる。ビルド中の匿名メモリ（ページキャッシュを除く、プロセスが使うメモリ）の最大は約 4.8〜5.2 GiB で、6 GiB の制限の中で完了した。大半は Gradle のデーモンと、別プロセスで動く Kotlin コンパイラのデーモンが占める。`org.gradle.jvmargs` の `-Xmx` を `4g` から `2g` に下げても 0.5 GiB ほどしか減らず、生成される APK も変わらなかったため、設定は変えていない。

## リリースの手順

### 1. バージョンを上げて実機で確認する

Pull Request で、次の 4 か所を一度に更新する。

- `app/build.gradle.kts` の `versionCode`（1 ずつ増やす）と `versionName`（[Semantic Versioning](https://semver.org/lang/ja/)）
- `CHANGELOG.md`: `[Unreleased]` の中身を `## [<バージョン>] - <タグの日付>` の節に移し、空の `[Unreleased]` を残す。末尾の比較リンクも追加する
- `fastlane/metadata/android/ja-JP/changelogs/<versionCode>.txt` と `en-US/changelogs/<versionCode>.txt`: F-Droid クライアントに表示される、そのバージョンの短い説明（500 字以内）
- `fastlane/metadata/android/ja-JP/images/phoneScreenshots/` と `en-US/images/phoneScreenshots/`: 画面を変えたバージョンでは、F-Droid 掲載用の画像を作り直す（[developer-guide.md](developer-guide.md#f-droid-掲載用のスクリーンショット)）

タグを付ける前に、バージョンを上げた `main` を手順 2 と同じ方法でビルドして署名し、実機に入れて検索画面を 3 回開く（開くたびに閉じる）。

```bash
adb logcat -s PiuIndexSync:I
```

logcat（タグ `PiuIndexSync`）に出力される同期ログ（`索引を同期した: read=… built=… removed=… failed=… millis=…`）が、2 回目以降の同期で次の条件を満たすことを確認する。

- `read=0`・`built=0`（同じ状態でアプリ情報の再取得や検索キーの再生成が起きないこと）
- `failed=false`
- 設定の「索引の状態」で、最後の更新の結果が「更新しました」で、ジャンルの判定とアプリの一覧の取得に失敗がないこと
- 設定の「索引の状態」に予期しないエラーがないこと

仕事用プロファイルを作れる端末では、仕事用プロファイルがある状態で確認する。エミュレータのインストルメンテーションテストは自作のテスト用アプリとシステムイメージのアプリしか見ないため、実機にだけある APK（Android のシステムモジュール（APEX）に含まれるアプリなど）で同期が収束しない不具合はここで見つける。

DB の形式を変えたバージョンでは、リリース済みの APK からの上書き更新も確認する。学習データ・非表示設定・起動回数・設定を残したまま落ちずに検索結果が出ることを確かめる。対象の API レベルや試す経路などの手順は [developer-guide.md](developer-guide.md#リリース前の上書き更新の確認) にある。

### 2. タグを付けてビルド・署名する

マージした `main` コミットの CI（GitHub Actions の `check`）が通ったことを確認してから、そのコミットに `v<バージョン>`（例: `v0.1.0`）のタグを付けて push する。タグの push では CI を回さない（同じコミットを `main` で確認しているため）。F-Droid は `v` と数字とドットだけのタグを新しいバージョンとして検出するため、他の形式のタグは付けない。

```bash
git switch main && git pull
git tag v0.1.0
git push origin v0.1.0
```

上の「再現可能なビルドと検証」の手順でタグから `app-release-unsigned.apk` をビルドし、`tools/reproducible-build/check.sh v0.1.0` が通ることを確認する。

続けて、署名なしの APK のアライメント調整（`zipalign`）が済んでいることを確認する。

```bash
zipalign -c -P 16 4 app/build/outputs/apk/release/app-release-unsigned.apk
```

次に、Android SDK の build-tools（36.0.0）の `apksigner` でメンテナの鍵を使って署名する。

```bash
apksigner sign --alignment-preserved --ks <メンテナの鍵> \
    --out piu-search-0.1.0.apk app/build/outputs/apk/release/app-release-unsigned.apk
apksigner verify --verbose --print-certs piu-search-0.1.0.apk
```

`--alignment-preserved` は必ず付ける。build-tools 35 以降の `apksigner` は、この指定がないと署名時に ZIP のアライメント用パディング（境界調整のための余白）を作り直す。その結果、署名なしの APK とバイト列が変わり、F-Droid が署名をコピーして適用しても検証が通らなくなる。アライメント調整（非圧縮リソースや `.so` を 4 バイトや 16 KB の境界に配置し、端末がファイルを展開せずに直接読み込めるようにすること）は、AGP がビルド時に済ませている。`--alignment-preserved` を付けてもアライメントの効果は変わらず、パディングの作り方が変わらないだけになる。署名の後に `zipalign` を掛けてはならない。

`apksigner verify` の出力の `Signer #1 certificate SHA-256 digest` が、[README.md](../README.md#インストールと署名の確認) に載せた SHA-256 フィンガープリントと一致することを確認する。

### 3. GitHub Releases に公開する

タグ `v<バージョン>` の Release を作り、次の 2 つのファイルを添付する。説明には `CHANGELOG.md` のそのバージョンの節を転記する。

- `piu-search-<バージョン>.apk`: 署名済みの APK。F-Droid は `https://github.com/unils/piu-search/releases/download/v<バージョン>/piu-search-<バージョン>.apk` から APK を取得するため、ファイル名を変えない
- `piu-search-<バージョン>-mapping.txt`: ビルド時に出力された R8 の難読化マッピング（`app/build/outputs/mapping/release/mapping.txt`）。不具合報告用の診断情報の不具合が疑われる行には、R8 で難読化された例外のスタックトレース（行番号は残し、ファイル名は `SourceFile` に置換）と、記録したバージョン（`ver=`）が入るため、メンテナはそのバージョンのマッピングファイルで元のクラス名とメソッド名に戻す（[architecture.md](design/architecture.md#失敗の分け方)）。マッピングファイルに秘密情報は含まれず、再現可能なビルドなのでタグから作り直せるが、報告を読むたびにビルドせずに済むよう Release に添付しておく

```bash
gh release create v0.1.0 piu-search-0.1.0.apk piu-search-0.1.0-mapping.txt --title "0.1.0" --notes-file <CHANGELOG の節>
```

F-Droid のビルドが走るより先に Release を公開する。APK が置かれていないと、F-Droid は署名を比較できない。

## F-Droid のビルド定義

F-Droid のビルドレシピは、F-Droid のリポジトリ（fdroiddata）の `metadata/jp.piu.search.yml` に置き、このリポジトリには置かない。レシピの要点は次のとおりである。

- `subdir: app`、`gradle: [yes]` で `assembleRelease` を実行する。`commit:` には、Build Metadata Reference の推奨どおり、タグ名ではなくコミットのハッシュを書く
- `Binaries:` に上の GitHub Releases の URL（バージョンは `%v`）、`AllowedAPKSigningKeys:` にメンテナの署名証明書の SHA-256 フィンガープリント（コロンなしの小文字）を指定し、メンテナの署名のまま配信する形にする
- `UpdateCheckMode: Tags ^v[0-9.]+$` と `AutoUpdateMode: Version` で、新しいタグから次のバージョンを自動で追加する
- `prebuild` で、`settings.gradle.kts` と `build-logic/settings.gradle.kts` から foojay プラグインの行を削除する（`sed -i -e '/foojay/d' ../settings.gradle.kts ../build-logic/settings.gradle.kts`）。`scandelete` は不要である

foojay プラグインは、開発者の手元に JDK 21 がないとき Gradle に自動取得させるためのものであり、リポジトリには残す（[developer-guide.md](developer-guide.md#java)）。一方、F-Droid のビルド環境では JDK の自動取得を止めてサーバー上の JDK 21 を使うため、ビルド前に取り除く。

初回の申請は fdroiddata への Merge Request で行う。申請の前に、上のコンテナ環境で `fdroid lint`・`fdroid rewritemeta`・`fdroid checkupdates`・`fdroid build` を通し、署名なしの APK が手順 2 のものと一致して署名の検証まで通ることを確認する（2026-12-02 に `v0.3.2` で上記レシピのまま全項目が通り、`fdroid checkupdates` で `v0.3.2` が検出されることを確認済み）。2 回目以降は、タグを push して GitHub Releases に APK を置けば、F-Droid が自動で検出してビルドする。
