// SIM Relay host. Copyright (C) 2026 SIM Relay authors. GPL-3.0-or-later.
package dev.simrelay.host

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/** What a call's looks at the mobile network put in the log and in its numbers (MobileSignal). */
class MobileSignalTest {
    @Test fun aSteadyCallCostsOneLine() {
        MobileSignal.begin()
        assertEquals("mobile signal: -101 dBm lte", MobileSignal.seen(-101, "lte"))
        for (v in listOf(-99, -104, -97, -108)) assertNull(MobileSignal.seen(v, "lte"))
        assertEquals("lte: typical -101 dBm, weakest -108 dBm, 5 looks", MobileSignal.summary())
    }

    @Test fun aMoveOrAnotherNetworkIsSaidWithWhereItCameFrom() {
        MobileSignal.begin()
        MobileSignal.seen(-95, "lte")
        assertEquals("mobile signal: -118 dBm lte (was -95 lte)", MobileSignal.seen(-118, "lte"))
        assertEquals("mobile signal: -116 dBm 3g (was -118 lte)", MobileSignal.seen(-116, "3g"))     // fell back to 3G
        assertEquals("lte+3g: typical -116 dBm, weakest -118 dBm, 3 looks", MobileSignal.summary())
    }

    @Test fun aRadioWithoutAnAnswerIsNoLook() {
        MobileSignal.begin()
        assertNull(MobileSignal.seen(Int.MAX_VALUE, "lte")); assertNull(MobileSignal.seen(0, "lte")); assertNull(MobileSignal.seen(-200, "lte"))
        assertEquals("", MobileSignal.summary())
        MobileSignal.seen(-90, "nr"); MobileSignal.begin()
        assertEquals("", MobileSignal.summary())
    }

    @Test fun networkKinds() {
        assertEquals("lte", MobileSignal.kind(13)); assertEquals("nr", MobileSignal.kind(20)); assertEquals("3g", MobileSignal.kind(3))
        assertEquals("2g", MobileSignal.kind(2)); assertEquals("none", MobileSignal.kind(0)); assertEquals("type19", MobileSignal.kind(19))
    }
}
