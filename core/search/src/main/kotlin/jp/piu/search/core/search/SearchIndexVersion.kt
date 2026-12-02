// SPDX-License-Identifier: Apache-2.0

package jp.piu.search.core.search

/** 検索キー生成規則のバージョン（索引バージョン）。 */
public object SearchIndexVersion {
    /**
     * 現在のバージョン。端末に保存した索引のバージョンと違えば、全件を作り直す（architecture.md の「索引の作成と更新」）。
     *
     * 同じアプリから違うキーができる変更をしたら 1 つ上げる: 正規化とローマ字の規則（`core:text`）、
     * 形態素解析器の辞書・区切り方（`core:reading` の [jp.piu.search.core.reading.KuromojiReadingAnalyzer]）、
     * ブランド名辞書（`brands.tsv`）と略語の規則、読みの補足辞書（[ReadingSupplements]）、[SearchKeyGenerator] のキーの作り方。
     * 履歴: 1 = M1-04 の最初の版。2 = 名前の「+」を「ぷらす」と読む（M1-05）。
     * 3 = 評価セットで外れた語をブランド名辞書に足す（M1-06b）。4 = 形態素解析器の読みの補足辞書（[ReadingSupplements]）を足す（M1-06b）。
     * 5 = パッケージ名の語の読み・除く語の広げ・提供元のキー・「Y!」の読み（M6-01）。
     * 6 = APK 指紋と OS のビルドを保存し、不完全なアプリ情報を再試行する（R4）。
     * 7 = 英数字のブランドの読み、パッケージ名と提供元の緩い形（T5）。
     * 8 = 提供元の組織名の連結形（語の区切りを保存する）。
     *
     * ブランド名辞書と読みの補足辞書を変えて上げ忘れないよう、辞書の中身とバージョンの組をテスト（`SearchIndexVersionTest`）で固定している。
     */
    public const val CURRENT: Int = 8
}
