// SIM Relay host. Copyright (C) 2026 SIM Relay authors. GPL-3.0-or-later.
package dev.simrelay.host

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** The host's outputs after a call (QuietAfterCall): held while Android's own tone plays, given back exactly once. */
class QuietAfterCallTest {
    /** A phone: its audio mode, the mode callback (or none, as on Android 11), a clock with timers, the daemon. */
    private class Phone(val hasCallback: Boolean = true) {
        var inCall = true
        var clock = 0L
        var givenBack = 0
        var watching = 0
        val lines = ArrayList<String>()
        private var changed: (() -> Unit)? = null
        private val timers = ArrayList<Pair<Long, () -> Unit>>()
        val quiet = QuietAfterCall(
            inCall = { inCall },
            watch = { c -> if (!hasCallback) null else { changed = c; watching++; { changed = null; watching-- } } },
            later = { ms, what -> timers += (clock + ms) to what },
            giveBack = { givenBack++ },
            now = { clock },
            log = { lines += it })

        /** The mode changes, as Android tells it. */
        fun mode(call: Boolean) { inCall = call; changed?.invoke() }

        /** Time passes: every timer due by then runs, in order. */
        fun pass(ms: Long) {
            val until = clock + ms
            while (true) {
                val next = timers.filter { it.first <= until }.minByOrNull { it.first } ?: break
                timers.remove(next)
                clock = next.first
                next.second()
            }
            clock = until
        }
    }

    @Test fun heldThroughTheBusyToneThenGivenBackOnce() {
        val p = Phone()
        p.quiet.begin(3)
        assertTrue(p.quiet.waiting)
        p.pass(3900)                                   // the tone plays: the phone's audio is still the call's
        assertEquals(0, p.givenBack)
        p.mode(call = false)
        assertEquals(1, p.givenBack)
        assertFalse(p.quiet.waiting)
        assertEquals(0, p.watching)                    // the callback is taken away
        p.mode(call = true); p.mode(call = false)      // a later call's modes are not this wait's
        p.pass(QuietAfterCall.MAX_MS)                  // nor is the wait's own time limit
        assertEquals(1, p.givenBack)
        assertTrue(p.lines.last().contains("3900 ms"))
    }

    @Test fun noToneNoWait() {
        val p = Phone().apply { inCall = false }       // Android played nothing: the mode had left by the call's end
        p.quiet.begin(3)
        assertEquals(1, p.givenBack)
        assertFalse(p.quiet.waiting)
        p.pass(QuietAfterCall.MAX_MS)
        assertEquals(1, p.givenBack)
    }

    @Test fun aModeChangeThatStaysInACallKeepsThemHeld() {
        val p = Phone()
        p.quiet.begin(1)
        p.mode(call = true)
        assertEquals(0, p.givenBack)
        p.mode(call = false)
        assertEquals(1, p.givenBack)
    }

    @Test fun aNewRelayedCallTakesThemOver() {
        val p = Phone()
        p.quiet.begin(2)
        p.quiet.over()                                 // CALL_START: the daemon keeps them held, for the new call
        p.mode(call = false)
        p.pass(QuietAfterCall.MAX_MS)
        assertEquals(0, p.givenBack)
        assertEquals(0, p.watching)
    }

    @Test fun anotherCallOnThePhoneGetsThemBackAtOnce() {
        val p = Phone()
        p.quiet.begin(2)
        p.quiet.end("another call is on the phone")
        assertEquals(1, p.givenBack)
        p.quiet.end("another call is on the phone")    // said at every change of that call: once is all
        p.mode(call = false)
        assertEquals(1, p.givenBack)
    }

    @Test fun neverLongerThanTheLimit() {
        val p = Phone()
        p.quiet.begin(2)
        p.pass(QuietAfterCall.MAX_MS - 1)
        assertEquals(0, p.givenBack)
        p.pass(1)
        assertEquals(1, p.givenBack)
        assertTrue(p.lines.last().contains("still in the call's audio mode"))
    }

    @Test fun withoutACallbackTheModeIsAsked() {
        val p = Phone(hasCallback = false)             // Android 11
        p.quiet.begin(2)
        p.pass(1000)
        assertEquals(0, p.givenBack)
        p.inCall = false                               // nobody tells
        p.pass(QuietAfterCall.ASK_MS)
        assertEquals(1, p.givenBack)
        p.pass(QuietAfterCall.MAX_MS)                  // and the asking has stopped
        assertEquals(1, p.givenBack)
    }

    @Test fun aSecondCallsWaitIsItsOwn() {
        val p = Phone()
        p.quiet.begin(2)
        p.pass(10_000)
        p.quiet.over()                                 // a new call
        p.quiet.begin(2)                               // which ends too
        p.pass(6000)                                   // the first wait's limit passes: not this wait's
        assertEquals(0, p.givenBack)
        p.mode(call = false)
        assertEquals(1, p.givenBack)
    }
}
