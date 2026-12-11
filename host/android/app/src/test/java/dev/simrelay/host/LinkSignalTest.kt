// SIM Relay host. Copyright (C) 2026 SIM Relay authors. GPL-3.0-or-later.
package dev.simrelay.host

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/** What a call's signal looks put in the log and in its numbers (LinkSignal). */
class LinkSignalTest {
    @Test fun aSteadyCallCostsOneLine() {
        LinkSignal.begin()
        assertEquals("link signal: -62 dBm", LinkSignal.seen(-62))
        for (v in listOf(-60, -65, -58, -69)) assertNull(LinkSignal.seen(v))           // within 8 dB of the line said
        assertEquals("typical -62 dBm, weakest -69 dBm, 5 looks", LinkSignal.summary())
    }

    @Test fun aMoveIsSaidWithWhereItCameFrom() {
        LinkSignal.begin()
        LinkSignal.seen(-60)
        assertEquals("link signal: -88 dBm (was -60)", LinkSignal.seen(-88))            // the host went into a pocket
        assertNull(LinkSignal.seen(-91))
        assertEquals("link signal: -70 dBm (was -88)", LinkSignal.seen(-70))
    }

    @Test fun aChipWithoutAnAnswerIsNoLook() {
        LinkSignal.begin()
        assertNull(LinkSignal.seen(0)); assertNull(LinkSignal.seen(127)); assertNull(LinkSignal.seen(-128))
        assertEquals("", LinkSignal.summary())
        // and a new call starts from nothing
        LinkSignal.seen(-70); LinkSignal.begin()
        assertEquals("", LinkSignal.summary())
        assertEquals("link signal: -71 dBm", LinkSignal.seen(-71))
    }
}
