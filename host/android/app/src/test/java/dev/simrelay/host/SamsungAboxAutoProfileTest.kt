// SIM Relay host. Copyright (C) 2026 SIM Relay authors. GPL-3.0-or-later.
package dev.simrelay.host

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Samsung's ABOX call-forwarding route built from a real card and the family's stock mixer paths: a Galaxy A30 (Exynos
 * 7904, stock Android 11) whose host sent its hardware inventory on 29 Nov 2026 (a30-controls.txt), and the call paths
 * as the Galaxy A30s firmware's mixer_paths.xml has them (AndroidDumps corpus; only those lines, written out here).
 */
class SamsungAboxAutoProfileTest {
    /** Inventory lines ("numid\tname\ttype\tcount\trange|items") as simrelayd answers HAS for them. */
    private fun card(lines: List<String>): (String) -> String? {
        val byName = lines.map { it.split('\t') }.filter { it.size >= 4 }.associateBy { it[1] }
        return { n -> byName[n]?.let { c -> "OK count=${c[3]}" + if (c[2] == "enum") " items=${c.getOrElse(4) { "" }}" else "" } ?: "ERR no such control" }
    }
    private val a30 = javaClass.getResource("/a30-controls.txt")!!.readText().lines().filter { it.isNotBlank() }
    private val paths = """<mixer>
        <ctl name="ABOX NSRC1" value="UAIF0" />
        <ctl name="EP EP On" value="0" />
        <path name="route-cp-tx"><ctl name="ABOX NSRC1" value="UAIF0" /></path>
        <path name="dev-dual-mic"><ctl name="MIC1 MIC1 On" value="1" /></path>
        <path name="incall_nb-handset-mic">
            <path name="route-cp-tx" />
            <path name="dev-dual-mic" />
        </path>
        <path name="call_forwarding_primary">
            <!-- AP Rx -> CP Tx -->
            <ctl name="ABOX UAIF SPK0" value="SIFS0" />
            <ctl name="ABOX NSRC1" value="UAIF1" />
            <ctl name="ABOX Sound Type" value="CALLFWD" />
        </path>
        <path name="call_forwarding_primary-mic">
            <!-- CP Rx -> AP Tx -->
            <ctl name="ABOX SPUS OUT4" value="SIFS2" />
            <ctl name="ABOX SIFS2" value="SPUS OUT4" />
            <ctl name="ABOX NSRC0" value="SIFS2" />
        </path>
    </mixer>"""
    // /proc/asound/pcm on that phone: 00-00..07 RDMA0-7 (playback), 00-08..12 WDMA0-4 (capture)
    private val pcms = (0..7).associate { "RDMA$it" to it } + (0..4).associate { "WDMA$it" to 8 + it }

    private fun build(lines: List<String> = a30, mixers: List<String> = listOf(paths), pcm: Map<String, Int> = pcms) =
        SamsungAboxAutoProfile.build("a30", card(lines), mixers, { pcm }, VendorAudio.outputVolumes(mixers))

    @Test fun thePathsAreTakenAsAndroidAppliesThem() {
        assertEquals(listOf("ABOX UAIF SPK0" to "SIFS0", "ABOX NSRC1" to "UAIF1", "ABOX Sound Type" to "CALLFWD"),
            SamsungAboxAutoProfile.expand(paths, "call_forwarding_primary"))
        assertEquals(listOf("ABOX SPUS OUT4" to "SIFS2", "ABOX SIFS2" to "SPUS OUT4", "ABOX NSRC0" to "SIFS2"),
            SamsungAboxAutoProfile.expand(paths, "call_forwarding_primary-mic"))
        // A path that names other paths takes their lines in, in place
        val nested = SamsungAboxAutoProfile.expand(paths, "incall_nb-handset-mic")!!
        assertEquals("ABOX NSRC1" to "UAIF0", nested.first())
        assertNull(SamsungAboxAutoProfile.expand(paths, "no-such-path"))
    }

    @Test fun buildsOnTheGalaxyA30() {
        val (p, why) = build()
        assertTrue(why, p != null)
        val j = p!!.json
        assertEquals("exynos-abox", j.getString("router"))
        assertEquals(9, j.getJSONObject("capture").getInt("pcm"))            // WDMA1
        assertEquals("WDMA1", j.getJSONObject("capture").getString("pcm_name"))
        assertEquals(3, j.getJSONObject("inject").getInt("pcm"))             // RDMA3
        val c = j.getJSONObject("call_controls")
        assertEquals(5, c.getInt("ABOX Sound Type"))                         // VOICE|SPEAKER|HEADSET|BTVOICE|USB|CALLFWD|DEFAULT
        assertEquals(9, c.getInt("ABOX NSRC1"))                              // …|UAIF0|UAIF1: the route's own uplink source
        assertEquals(3, c.getInt("ABOX NSRC0"))                              // RESERVED|SIFS0|SIFS1|SIFS2: the downlink into WDMA1
        assertEquals(2, c.getInt("ABOX SPUS OUT4"))                          // SIFS1|SIFS0|SIFS2: the modem's downlink
        assertEquals(4, c.getInt("ABOX SIFS2"))                              // SPUS OUT0..7
        assertEquals(1, c.getInt("ABOX UAIF SPK0"))                          // RESERVED|SIFS0
        assertEquals(1, c.getInt("ABOX SPUS OUT3"))                          // our stream on the mix the route sends on
        assertEquals(0, c.getInt("ABOX SPUS IN3"))                           // RDMA|SIFSM
        assertEquals(0, c.getInt("EP EP On")); assertEquals(0, c.getInt("HP HP On"))
        // The outputs held off stay so until the phone's audio has left the call; the route is given back at its end
        val q = j.getJSONArray("quiet_controls").let { a -> (0 until a.length()).map { a.getString(it) } }
        assertTrue(q.toString(), q.containsAll(listOf("EP EP On", "HP HP On")))
        assertTrue(q.toString(), q.none { it.startsWith("ABOX") })
        assertTrue(p.daemonSetLines().contains("SET call.quiet EP EP On"))
        assertTrue(p.daemonSetLines().indexOf("SET call.quiet EP EP On") > p.daemonSetLines().indexOf("SET call EP EP On=0"))
        assertEquals("g_call_forwarding_enable=true", p.halParams(true))
        assertEquals("g_call_forwarding_enable=false", p.halParams(false))
        assertTrue(p.callVolumeMax)                                          // the recorded downlink passes the phone's call volume
        assertTrue(p.daemonSetLines().containsAll(listOf("SET capture.pcm 9", "SET inject.pcm 3", "SET call ABOX Sound Type=5", "SET mute.tx -", "SET mute.rx -")))
        assertTrue(why, why.startsWith("Samsung ABOX call forwarding: WDMA1 (pcm 9) <- downlink, RDMA3 (pcm 3) -> uplink"))
    }

    @Test fun otherPhonesAreNotThisFamily() {
        // No ABOX at all: silent, so the next builder tries
        assertEquals(null to "", SamsungAboxAutoProfile.build("x", { "ERR no such control" }, listOf(paths), { pcms }))
        // ABOX, but the firmware's paths bring the downlink in another way (a newer generation): no profile, and why
        val other = paths.replace("""<ctl name="ABOX NSRC0" value="SIFS2" />""", """<ctl name="ABOX NSRC3" value="SIFS2" />""")
        val (p, why) = build(mixers = listOf(other))
        assertNull(p); assertTrue(why, "a generation not built yet" in why)
        // No call-forwarding paths in the file
        val (q, whyQ) = build(mixers = listOf("<mixer></mixer>"))
        assertNull(q); assertTrue(whyQ, "no call_forwarding paths" in whyQ)
        // The recording stream is not there by name
        val (r, whyR) = build(pcm = pcms - "WDMA1")
        assertNull(r); assertTrue(whyR, "no PCM WDMA1" in whyR)
        assertFalse(build().first!!.json.has("mute"))
    }
}
