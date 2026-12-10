package com.boox.day.devicesync

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Day-page merges and untouched pages (9 Dec 2026, independent review). A page this tablet holds
 * with nothing on it may be dropped for the peer's day only when the peer doesn't list it: a shared
 * page (its ink erased, or shared with a pattern before plain patterns counted as untouched) was
 * deleted while the merged day still listed it.
 */
class SyncMergeDayPagesTest {

    private fun merge(local: List<String>, remote: List<String>, withContent: Set<String>) =
        SyncMergeEngine.mergeDayPages(
            localPageIds = local,
            remotePageIds = remote,
            pageHasContent = { it in withContent },
            remoteIsAutoCreatedEmpty = false,
            tombstonedPageIds = emptySet(),
            pageOrderHlc = mapOf("p" to "1", "q" to "2")
        )

    @Test
    fun aSharedEmptyPageIsKeptWhenThePeerAddsAPage() {
        val result = merge(local = listOf("p"), remote = listOf("p", "q"), withContent = setOf("q"))
        assertEquals(listOf("p", "q"), result.mergedPageIds)
        assertTrue("nothing the day lists is deleted", result.droppedEmptyLocalPageIds.isEmpty())
    }

    @Test
    fun aStrayEmptyPageOfOursStillGivesWayToThePeersPage() {
        val result = merge(local = listOf("p"), remote = listOf("q"), withContent = setOf("q"))
        assertEquals(listOf("q"), result.mergedPageIds)
        assertEquals(setOf("p"), result.droppedEmptyLocalPageIds)
    }
}
