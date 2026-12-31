// SIM Relay host. Copyright (C) 2026 SIM Relay authors. GPL-3.0-or-later.
package dev.simrelay.host

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** Which calls are kept for a phone app that was not there, and when they are handed over and let go (AwayBook). */
class AwayBookTest {
    private val t0 = 1_800_000_000_000L
    private fun AwayBook.ev(id: String, state: String, at: Long, reached: Boolean = false, cause: String = "CAUSE_UNSPECIFIED",
                            incoming: Boolean = true) = event(id, state, incoming, cause, "0555", "+90555", false, 1, at, reached)

    @Test fun aCallThatRangWithNobodyToTellIsKeptWithTheTimeItBeganToRing() {
        val b = AwayBook()
        assertFalse(b.ev("a", "RINGING", t0))
        assertTrue(b.ev("a", "ENDED", t0 + 25_000, cause = "MISSED"))
        assertEquals(listOf(AwayBook.Missed("a", "0555", "+90555", false, 1, t0)), b.all())
        assertFalse(b.ev("a", "ENDED", t0 + 26_000, cause = "MISSED"))          // its end said twice: one line
        assertEquals(1, b.all().size)
    }

    @Test fun aCallAPhoneAppHeardOfIsItsOwnToLog() {
        val b = AwayBook()
        b.ev("a", "RINGING", t0, reached = true); assertFalse(b.ev("a", "ENDED", t0 + 9_000, cause = "MISSED"))
        // the phone app came (a push woke it) while the call rang: its end reached it
        b.ev("b", "RINGING", t0); assertFalse(b.ev("b", "ENDED", t0 + 9_000, reached = true, cause = "REMOTE"))
        assertTrue(b.all().isEmpty())
    }

    @Test fun answeredRefusedHereOrOutgoingIsNoMissedCall() {
        val b = AwayBook()
        b.ev("a", "RINGING", t0); b.ev("a", "ACTIVE", t0 + 3_000); assertFalse(b.ev("a", "ENDED", t0 + 60_000, cause = "REMOTE"))
        b.ev("b", "RINGING", t0); assertFalse(b.ev("b", "ENDED", t0 + 4_000, cause = "REJECTED"))     // refused on the host itself
        b.ev("c", "RINGING", t0); assertFalse(b.ev("c", "ENDED", t0 + 4_000, cause = "LOCAL"))
        b.ev("d", "DIALING", t0, incoming = false); assertFalse(b.ev("d", "ENDED", t0 + 4_000, cause = "REMOTE", incoming = false))
        assertFalse(b.ev("e", "ENDED", t0, cause = "MISSED"))                    // never seen ringing (the app started after)
        assertTrue(b.all().isEmpty())
    }

    @Test fun handedOverOnceAndLetGoWhenTheLinkStood() {
        val b = AwayBook()
        b.ev("a", "RINGING", t0); b.ev("a", "ENDED", t0 + 20_000, cause = "MISSED")
        val hello = t0 + 3_600_000
        assertEquals(listOf("a"), b.handOver(hello).map { it.id })
        assertTrue(b.handOver(hello + 2_000).isEmpty())                          // the second Hello of the same connection
        assertFalse(b.settled(hello + 10_500, up = false))                       // the link fell: kept
        assertEquals(listOf("a"), b.handOver(hello + 60_000).map { it.id })      // and handed over to the next
        assertTrue(b.settled(hello + 70_500, up = true))
        assertTrue(b.all().isEmpty())
        assertTrue(b.handOver(hello + 80_000).isEmpty())
    }

    @Test fun aCallMissedDuringTheHandOverWaitsForTheNext() {
        val b = AwayBook()
        b.ev("a", "RINGING", t0); b.ev("a", "ENDED", t0 + 20_000, cause = "MISSED")
        b.handOver(t0 + 100_000)
        b.ev("b", "RINGING", t0 + 101_000); b.ev("b", "ENDED", t0 + 105_000, cause = "MISSED")
        assertTrue(b.settled(t0 + 110_500, up = true))
        assertEquals(listOf("b"), b.all().map { it.id })
    }

    @Test fun atMostTwentyAndNoneOlderThanAWeek() {
        val b = AwayBook()
        for (i in 1..25) { b.ev("c$i", "RINGING", t0 + i * 60_000L); b.ev("c$i", "ENDED", t0 + i * 60_000L + 5_000, cause = "MISSED") }
        assertEquals(20, b.all().size)
        assertEquals("c6", b.all().first().id)
        assertTrue(b.handOver(t0 + 8 * 24 * 3600_000L).isEmpty())
        assertTrue(b.all().isEmpty())
    }

    @Test fun whatIsReadBackFromStorageIsHandedOver() {
        val b = AwayBook()
        b.load(listOf(AwayBook.Missed("z", "", "", true, 0, t0)))
        assertEquals(listOf("z"), b.handOver(t0 + 1_000).map { it.id })
    }
}
