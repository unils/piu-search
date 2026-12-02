// SPDX-License-Identifier: Apache-2.0

package jp.piu.search

import androidx.test.ext.junit.runners.AndroidJUnit4
import jp.piu.search.IndexStatusFixtures.PERSONAL
import jp.piu.search.IndexStatusFixtures.WORK
import jp.piu.search.IndexStatusFixtures.snapshot
import jp.piu.search.IndexStatusFixtures.writer
import jp.piu.search.SearchFixtures.INDEX
import jp.piu.search.SearchFixtures.PROFILE_INDEX
import jp.piu.search.core.state.ListingStatus
import jp.piu.search.data.Profiles
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import jp.piu.search.data.index.IndexStatus as IndexWriterStatus

/** 検索できるまでの状態（索引の読み戻し中・最初の作成中・使える・作れなかった）の切り替わり。 */
@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(AndroidJUnit4::class)
class SearchReadinessTest {
    @After
    fun resetMain() {
        Dispatchers.resetMain()
    }

    private fun test(block: suspend TestScope.() -> Unit) =
        runTest {
            Dispatchers.setMain(StandardTestDispatcher(testScheduler))
            block()
        }

    private val loading = SearchContent.Waiting(WaitReason.LOADING_INDEX)
    private val building = SearchContent.Waiting(WaitReason.BUILDING_INDEX)

    // スナップショットにあるアプリ（照合の索引 INDEX とは別に、準備の判断にだけ使う）
    private val restored = snapshot(listOf(Triple(PERSONAL, "com.example.maps", "地図テスト")))

    @Test
    fun loadingTheSavedIndexThenResults() =
        test {
            val search = SearchHarness(this)
            search.indexPort.status.value = IndexWriterStatus()
            search.settle()
            search.type("のりかえ")
            assertEquals(loading, search.content)

            search.indexPort.status.value = IndexWriterStatus(loaded = true)
            search.indexPort.snapshot.value = restored
            search.settle()
            // 読み戻したスナップショットから照合の索引を作る間も、読み戻し中のまま
            assertEquals(loading, search.content)

            search.indexPort.searchIndex.value = INDEX
            search.settle()
            assertEquals(listOf("乗換テスト"), search.labels())
        }

    @Test
    fun buildingTheFirstIndexThenResults() =
        test {
            val search = SearchHarness(this)
            search.type("のりかえ")
            assertEquals(building, search.content)
            // 空の検索語・すべてのアプリも、作る間は待つ
            search.type("")
            assertEquals(building, search.content)
            search.vm.showAllApps(true)
            search.settle()
            assertEquals(building, search.content)
            search.vm.showAllApps(false)
            search.type("のりかえ")

            // 同期が公開したスナップショットから照合の索引を作る間も、作成中の文を替えない
            search.indexPort.snapshot.value = restored
            search.indexPort.status.value = writer()
            search.settle()
            assertEquals(building, search.content)

            search.indexPort.searchIndex.value = INDEX
            search.settle()
            assertEquals(listOf("乗換テスト"), search.labels())
        }

    @Test
    fun anEmptySuccessfulSyncIsReadyWithNoApps() =
        test {
            val search = SearchHarness(this)
            search.type("のりかえ")
            assertEquals(building, search.content)

            // 入っているアプリがすべて対象外: 同期は成功して 0 件。待ちのままにせず、0 件の表示にする
            search.indexPort.snapshot.value = snapshot(listings = mapOf(PERSONAL to ListingStatus.COMPLETE))
            search.indexPort.status.value = writer()
            search.settle()
            assertEquals(SearchContent.NoMatch(), search.content)
            search.type("")
            assertEquals(SearchContent.Suggestions(emptyList(), emptyList()), search.content)
            assertNull(search.state.indexNotice)
        }

    @Test
    fun anEmptySyncWithPausedWorkAppsStillCompletes() =
        test {
            val search = SearchHarness(this, profiles = Profiles(PERSONAL, setOf(WORK), workPaused = true))
            search.type("のりかえ")
            assertEquals(building, search.content)

            search.indexPort.snapshot.value =
                snapshot(listings = mapOf(PERSONAL to ListingStatus.COMPLETE, WORK to ListingStatus.UNAVAILABLE))
            search.indexPort.status.value = writer()
            search.settle()
            assertEquals(SearchContent.NoMatch(), search.content)
            assertNull(search.state.indexNotice)
        }

    @Test
    fun aFailedListingWithoutAnIndexLeavesTheFailureToTheIndexNotice() =
        test {
            val search = SearchHarness(this)
            search.type("のりかえ")
            assertEquals(building, search.content)

            search.indexPort.snapshot.value = snapshot(listings = mapOf(PERSONAL to ListingStatus.FAILED))
            search.indexPort.status.value = writer()
            search.settle()
            assertEquals(IndexNotice.NO_INDEX, search.state.indexNotice)
            assertEquals(SearchContent.IndexUnavailable, search.content)
        }

    @Test
    fun aFailedPersonalListingWithPausedWorkAppsIsUnavailable() =
        test {
            val search = SearchHarness(this, profiles = Profiles(PERSONAL, setOf(WORK), workPaused = true))
            search.type("のりかえ")
            search.indexPort.snapshot.value =
                snapshot(listings = mapOf(PERSONAL to ListingStatus.FAILED, WORK to ListingStatus.UNAVAILABLE))
            search.indexPort.status.value = writer()
            search.settle()
            assertEquals(IndexNotice.PERSONAL_FAILED, search.state.indexNotice)
            assertEquals(SearchContent.IndexUnavailable, search.content)
        }

    @Test
    fun anEmptyFirstIndexDoesNotWaitForAKanjiReading() =
        test {
            val reading = ManualDispatcher()
            val search = SearchHarness(this, reading = reading)
            search.type("のり換え")
            assertEquals(building, search.content)
            assertTrue(reading.queue.isNotEmpty())

            search.indexPort.snapshot.value = snapshot(listings = mapOf(PERSONAL to ListingStatus.COMPLETE))
            search.indexPort.status.value = writer()
            search.settle()
            assertEquals(SearchContent.NoMatch(), search.content)
        }

    @Test
    fun anEmptyPersonalIndexWaitsForReadingWhenWorkAppsCanMatch() =
        test {
            val reading = ManualDispatcher()
            val workIndex = PROFILE_INDEX.restrictedTo(setOf(WORK))
            val search = SearchHarness(this, workIndex, profiles = SearchFixtures.WORK, reading = reading)
            search.type("地図")
            assertEquals(SearchContent.Waiting(WaitReason.READING), search.content)

            reading.runNext()
            search.settle()
            assertEquals(SearchContent.NoMatch(workMatches = 1), search.content)
        }

    @Test
    fun aFailedFirstBuildLeavesTheFailureToTheIndexNotice() =
        test {
            val search = SearchHarness(this)
            search.type("のりかえ")
            search.indexPort.status.value = writer(syncFailure = "java.lang.SecurityException")
            search.settle()
            assertEquals(SearchContent.IndexUnavailable, search.content)
            assertEquals(IndexNotice.NO_INDEX, search.state.indexNotice)

            // 次の同期で作れたら、結果に替わる
            search.indexPort.status.value = writer()
            search.indexPort.snapshot.value = restored
            search.indexPort.searchIndex.value = INDEX
            search.settle()
            assertEquals(listOf("乗換テスト"), search.labels())
            assertNull(search.state.indexNotice)
        }

    @Test
    fun aFailedSyncWithAPreviousIndexKeepsSearching() =
        test {
            val search = SearchHarness(this, INDEX)
            search.indexPort.snapshot.value = restored
            search.indexPort.status.value = writer(syncFailure = "java.lang.SecurityException")
            search.settle()
            search.type("のりかえ")
            assertEquals(listOf("乗換テスト"), search.labels())
            assertEquals(IndexNotice.SYNC_FAILED, search.state.indexNotice)
        }

    @Test
    fun aKanjiQueryWaitsForItsReadingOnlyAfterTheIndexIsReady() =
        test {
            val reading = ManualDispatcher()
            val search = SearchHarness(this, reading = reading)
            // 索引の準備を待つ間は、読みの待ちより索引の待ちを出す
            search.type("のり換え")
            assertEquals(building, search.content)
            search.indexPort.searchIndex.value = INDEX
            search.settle()
            assertEquals(SearchContent.Waiting(WaitReason.READING), search.content)
        }
}
