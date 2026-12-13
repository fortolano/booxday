package com.boox.day.sync

import com.boox.day.data.db.LocalEvent
import com.boox.day.data.model.ProviderId
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** Where a pending tablet change of a synced event goes: never to Google for a provider it doesn't belong to. */
class PendingPushTargetTest {

    private fun event(providerId: String, accountId: String? = null) =
        LocalEvent(title = "Dentist", dayId = "2026-11-02", startTime = 0L, providerId = providerId, accountId = accountId)

    @Test
    fun queuedCreatesNeverSilentlyLoseTheirRetryKey() {
        val google = pendingPushTarget(event("GOOGLE", "acc"))
        val outlook = pendingPushTarget(event("OUTLOOK", "acc"))
        val localId = "3F2A9C0E-7B1D-4E5F-A6B7-C8D9E0F1A2B3"
        assertTrue(supportsQueuedCreate(google, localId))
        // Migration 10 to 11 used lower(hex(randomblob(...))) in 8-4-4-4-12 groups.
        assertTrue(supportsQueuedCreate(PendingPushTarget.LegacyGoogle, "0abc1def-2222-3333-4444-555555555555"))
        assertTrue(supportsQueuedCreate(outlook, localId))
        assertTrue(!supportsQueuedCreate(google, "old:invalid"))
        assertTrue(!supportsQueuedCreate(PendingPushTarget.LegacyGoogle, ""))
        assertTrue(!supportsQueuedCreate(outlook, " "))
    }

    @Test
    fun anUnknownProvidersChangeIsNeverSentToGoogle() {
        // An event of a provider this version doesn't know used to go to Google (CalDAV until it was known)
        assertTrue(pendingPushTarget(event("EXCHANGE", "acc-1")) is PendingPushTarget.Nowhere)
        assertTrue(pendingPushTarget(event("LOCAL", "acc-1")) is PendingPushTarget.Nowhere)
        assertTrue(pendingPushTarget(event("", "acc-1")) is PendingPushTarget.Nowhere)
    }

    @Test
    fun eventsOfTheOldGoogleOnlyPathAndKnownProvidersGoWhereTheyDid() {
        assertEquals(PendingPushTarget.LegacyGoogle, pendingPushTarget(event("LOCAL")))
        assertEquals(PendingPushTarget.LegacyGoogle, pendingPushTarget(event("GOOGLE")))
        assertEquals(PendingPushTarget.Provider(ProviderId.OUTLOOK, "acc-2"), pendingPushTarget(event("OUTLOOK", "acc-2")))
        assertEquals(PendingPushTarget.Provider(ProviderId.CALDAV, "acc-3"), pendingPushTarget(event("CALDAV", "acc-3")))
        assertTrue("Outlook without its account waits", pendingPushTarget(event("OUTLOOK")) is PendingPushTarget.Nowhere)
    }
}
