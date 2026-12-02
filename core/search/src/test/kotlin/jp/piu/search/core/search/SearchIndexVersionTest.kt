// SPDX-License-Identifier: Apache-2.0

package jp.piu.search.core.search

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test
import java.security.MessageDigest

class SearchIndexVersionTest {
    /**
     * ブランド名辞書の中身（綴りと読み。メモとコメントは除く）・読みの補足辞書（[ReadingSupplements]）と索引バージョンの組を固定する。
     *
     * 辞書を変えると端末の索引のキーが古くなる。バージョンを上げ忘れると、更新した人の端末では作り直されない。
     * 失敗したら [SearchIndexVersion.CURRENT] を 1 つ上げ、ここのバージョンとハッシュを新しい値にする。
     */
    @Test
    fun `ブランド名辞書を変えたら索引バージョンを上げる`() {
        assertEquals(
            EXPECTED_VERSION to EXPECTED_BRANDS_SHA256,
            SearchIndexVersion.CURRENT to brandTableDigest(),
            "brands.tsv の綴りか読みが変わった。SearchIndexVersion.CURRENT を上げ、このテストのバージョンとハッシュを直す",
        )
    }

    @Test
    fun `読みの補足辞書を変えたら索引バージョンを上げる`() {
        val content =
            ReadingSupplements.ENTRIES.entries.joinToString(
                "\n",
            ) { (surface, readings) -> "$surface\t${readings.joinToString(",")}" }
        assertEquals(
            EXPECTED_VERSION to EXPECTED_SUPPLEMENTS_SHA256,
            SearchIndexVersion.CURRENT to sha256(content),
            "ReadingSupplements の中身が変わった。SearchIndexVersion.CURRENT を上げ、このテストのバージョンとハッシュを直す",
        )
    }

    private fun brandTableDigest(): String {
        val stream = checkNotNull(BrandTable::class.java.getResourceAsStream(BrandTable.RESOURCE_NAME))
        val content =
            stream.bufferedReader(Charsets.UTF_8).use { reader ->
                reader
                    .readLines()
                    .filter { it.isNotBlank() && !it.startsWith("#") }
                    .joinToString("\n") { it.split('\t').take(2).joinToString("\t") }
            }
        return sha256(content)
    }

    private fun sha256(content: String): String =
        MessageDigest
            .getInstance("SHA-256")
            .digest(content.toByteArray(Charsets.UTF_8))
            .joinToString("") { "%02x".format(it) }

    private companion object {
        const val EXPECTED_VERSION = 8
        const val EXPECTED_SUPPLEMENTS_SHA256 = "2d7b06b63f442bb74d688c821e379faae9856d1cb805cbd769277448a4105f71"
        const val EXPECTED_BRANDS_SHA256 = "7371adadf67cf87dc7d44b3bb67a4f4b83741114a27495c64b8559806074a15a"
    }
}
