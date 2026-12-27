// SIM Relay host. Copyright (C) 2026 SIM Relay authors. GPL-3.0-or-later.
package dev.simrelay.host

import dev.simrelay.host.ConferenceBook.Fate
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** Which calls live on inside a conference without a call of their own (ConferenceBook). */
class ConferenceBookTest {
    private val two = mapOf("a" to "+905321112233", "b" to "05449998877")

    @Test fun aCallThatEndsWithoutAJoinAskedIsOver() {
        val b = ConferenceBook()
        assertEquals(Fate.ENDED, b.gone("a", plainEnd = false, merged = false, conference = false, now = 1_000))
        assertEquals(Fate.ENDED, b.gone("a", plainEnd = false, merged = true, conference = true, now = 1_000))   // not ours to keep
    }

    @Test fun onA4GVoiceNetworkTheJoinedCallsEndAndLiveOnAsMembers() {
        val b = ConferenceBook()
        b.mergeAsked(two, now = 10_000)
        // The first ends before the conference call is there, the second after
        assertEquals(Fate.WAIT, b.gone("a", plainEnd = false, merged = false, conference = false, now = 10_400))
        assertTrue(b.isWaiting("a")); assertTrue(b.waiting)
        assertEquals(listOf("a"), b.conferenceUp())
        assertTrue(b.isVirtual("a")); assertFalse(b.waiting)
        assertEquals(Fate.MEMBER, b.gone("b", plainEnd = false, merged = false, conference = true, now = 10_600))
        assertEquals(listOf("a", "b"), b.virtualIds)
        // The conference ends: both end with it
        assertEquals(listOf("a", "b"), b.conferenceOver())
        assertFalse(b.isVirtual("a"))
    }

    @Test fun androidsOwnWordThatACallWasMergedIsEnoughWithoutAConferenceYet() {
        val b = ConferenceBook()
        b.mergeAsked(two, now = 0)
        assertEquals(Fate.MEMBER, b.gone("a", plainEnd = false, merged = true, conference = false, now = 300))
        assertTrue(b.isVirtual("a"))
    }

    @Test fun aHangUpDuringAJoinIsStillAHangUp() {
        val b = ConferenceBook()
        b.mergeAsked(two, now = 0)
        assertEquals(Fate.ENDED, b.gone("a", plainEnd = true, merged = false, conference = false, now = 2_000))
        assertEquals(Fate.ENDED, b.gone("b", plainEnd = true, merged = false, conference = true, now = 2_000))   // a party left the conference
    }

    @Test fun onlyACallOfAJoinJustAskedForWaitsForAndroidsReason() {
        val b = ConferenceBook()
        assertFalse(b.pending("a", now = 0))
        b.mergeAsked(two, now = 1_000)
        assertTrue(b.pending("a", now = 2_000)); assertFalse(b.pending("c", now = 2_000))
        assertFalse(b.pending("a", now = 16_001))
    }

    @Test fun aJoinThatNeverBecameAConferenceLetsTheCallEndAfterAll() {
        val b = ConferenceBook()
        b.mergeAsked(two, now = 0)
        assertEquals(Fate.WAIT, b.gone("a", plainEnd = false, merged = false, conference = false, now = 1_000))
        assertEquals(emptyList<String>(), b.expired(now = 5_900))
        assertEquals(listOf("a"), b.expired(now = 6_000))
        assertFalse(b.isWaiting("a"))
        // ... and long after a join was asked, an end is an end
        assertEquals(Fate.ENDED, b.gone("b", plainEnd = false, merged = false, conference = true, now = 15_001))
    }

    @Test fun aPartysOwnCallTakesItsIdOverAgainByNumber() {
        val b = ConferenceBook()
        b.mergeAsked(two, now = 0)
        b.gone("a", plainEnd = false, merged = true, conference = true, now = 100)
        b.gone("b", plainEnd = false, merged = true, conference = true, now = 100)
        assertEquals("a", b.adopt("05321112233"))                 // the network writes it without the country code
        assertFalse(b.isVirtual("a"))
        assertEquals("b", b.adopt("+90 544 999 88 77"))
        assertNull(b.adopt("+905550001122"))                      // a third party: a new call
        assertNull(b.adopt(""))                                   // a withheld number matches no one
        assertEquals(emptyList<String>(), b.conferenceOver())
    }
}
