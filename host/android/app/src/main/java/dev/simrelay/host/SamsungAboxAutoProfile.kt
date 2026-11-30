// SIM Relay host. Copyright (C) 2026 SIM Relay authors. GPL-3.0-or-later.
package dev.simrelay.host

import org.json.JSONObject

/**
 * Samsung's Exynos audio with the ABOX block (Galaxy A10 to A51, S10, Note 10: Exynos 7884/7904/9610/9611/9820/9825)
 * on a phone without a profile. Every such firmware carries Samsung's own "this phone is the modem for another device"
 * route: the mixer paths `call_forwarding_primary` (what the phone plays goes to the modem's uplink in place of the
 * microphone) and `call_forwarding_primary-mic` (the modem's downlink goes to the phone's ordinary recording stream),
 * 73 of 73 Samsung ABOX firmwares in the AndroidDumps corpus (tools/corpus/research/exynos-abox.md, 19 Oct 2026).
 *
 * The route is taken from the phone's own mixer file, path by path as Android's audio service would apply it, never
 * from a list of names here: the same path names set other controls on each generation. Samsung's audio service is
 * asked to switch to it too (`g_call_forwarding_enable`, see [Profile.halParams]), so that it stops laying its own
 * call route over ours; the controls are held by the daemon either way.
 *
 * Only where the route is the plain kind: the downlink comes in through `ABOX NSRC0`, which is the recording stream
 * WDMA1, and the playback streams are the card's RDMAn. Newer generations (Exynos 850, 990, 2100 and later) record
 * through other blocks and streams and get no profile here yet.
 *
 * Built from a Galaxy A30's hardware list and its family's stock files (29 Nov 2026), with no such phone at hand: nothing
 * of this has carried a call yet. The phone's own call test decides, as for every automatic profile.
 */
object SamsungAboxAutoProfile {
    const val MARKER = "ABOX Sound Type"
    private const val MODE = "CALLFWD"

    /** The paths, in the order Samsung's audio service applies them (older 7884 firmware says "master"). */
    private val PATHS = listOf(
        listOf("call_forwarding_primary", "call_forwarding_primary-mic"),
        listOf("call_forwarding_master", "call_forwarding_master-mic"),
    )

    /** The downlink's way into a recording stream: only this one is known to end in WDMA1. */
    private const val DOWNLINK_IN = "ABOX NSRC0"
    const val CAPTURE_PCM = "WDMA1"

    /**
     * Where the host plays the phone's voice: a playback stream Android's own outputs leave alone, mixed into what the
     * route sends to the uplink (SIFS0). RDMA0 is Android's main output and RDMA4 the modem's downlink.
     */
    private val INJECT_PCMS = listOf("RDMA3", "RDMA2")
    private const val MIX = "SIFS0"

    /** The codec's output switches these phones have: held off for the call (host silence). */
    private val OUTPUTS = listOf("EP EP On", "HP HP On", "SPK SPK On", "RCV RCV On")

    private val PATH = Regex("""<path name="([^"]+)">(.*?)</path>""", RegexOption.DOT_MATCHES_ALL)
    private val STEP = Regex("""<ctl name="([^"]+)" value="([^"]*)"\s*/>|<path name="([^"]+)"\s*/>""")

    /**
     * A named path of a mixer file as the controls it sets, in apply order, with the paths it names taken in (as
     * Android's audio_route does). Null when the file has no such path. Pure.
     */
    fun expand(xml: String, name: String, depth: Int = 0): List<Pair<String, String>>? {
        if (depth > 8) return emptyList()
        val body = PATH.findAll(xml).firstOrNull { it.groupValues[1] == name }?.groupValues?.get(2) ?: return null
        return STEP.findAll(body).flatMap { m ->
            if (m.groupValues[1].isNotEmpty()) listOf(m.groupValues[1] to m.groupValues[2])
            else expand(xml, m.groupValues[3], depth + 1).orEmpty()
        }.toList()
    }

    /**
     * [ask]: simrelayd's HAS reply for a control ("OK count=1 items=A|B"), null or ERR when it isn't there. [mixers]:
     * the phone's mixer path files, the one its audio service uses first. [pcms]: /proc/asound/pcm by name. Returns
     * the profile, or null and why (empty: not this family at all, so other builders may try).
     */
    fun build(device: String, ask: (String) -> String?, mixers: List<String>, pcms: () -> Map<String, Int>, volumes: List<String> = emptyList()): Pair<Profile?, String> {
        fun reply(n: String) = ask(n)?.takeIf { it.startsWith("OK") }
        fun items(r: String) = r.substringAfter(" items=", "").takeIf { it.isNotEmpty() }?.split('|').orEmpty()
        val marker = reply(MARKER) ?: return null to ""
        if (MODE !in items(marker)) return null to "Samsung ABOX: $MARKER has no $MODE (${items(marker)})"

        // The first file that has the route (the phone's audio service reads one; a firmware can carry several boards')
        val route = mixers.firstNotNullOfOrNull { x ->
            PATHS.firstNotNullOfOrNull { names -> names.map { expand(x, it) }.takeIf { p -> p.none { it == null } }?.flatMap { it!! } }
        } ?: return null to "Samsung ABOX: no call_forwarding paths in the mixer files"
        if (route.none { it.first == MARKER && it.second == MODE }) return null to "Samsung ABOX: the call_forwarding paths don't set $MARKER=$MODE"
        if (route.none { it.first == DOWNLINK_IN }) return null to
            "Samsung ABOX: the downlink doesn't come in through $DOWNLINK_IN (${route.map { it.first }.distinct()}): a generation not built yet"

        val controls = JSONObject()
        // The codec's outputs off first, then the route in Samsung's order; a later line for a control wins, as when applied
        val outputs = OUTPUTS.filter { n -> reply(n)?.let { items(it).isEmpty() } == true }
        outputs.forEach { controls.put(it, 0) }
        val quiet = volumes.filter { n -> reply(n)?.let { items(it).isEmpty() } == true && n !in outputs }.take(12)
        quiet.forEach { controls.put(it, 0) }
        for ((name, value) in route) {
            val r = reply(name) ?: return null to "Samsung ABOX: no $name"
            val options = items(r)
            val v = if (options.isEmpty()) value.toLongOrNull() ?: return null to "Samsung ABOX: $name=$value is no number"
                    else options.indexOf(value).takeIf { it >= 0 }?.toLong() ?: return null to "Samsung ABOX: $name has no $value ($options)"
            controls.remove(name); controls.put(name, v)
        }

        val pcm = pcms()
        val cap = pcm[CAPTURE_PCM] ?: return null to "Samsung ABOX: no PCM $CAPTURE_PCM (${pcm.keys.take(16)})"
        // Our stream has to reach the mix the route sends on: its own output switch on that mix, held for the call
        val inj = INJECT_PCMS.firstOrNull { n ->
            pcm[n] != null && reply("ABOX SPUS OUT${n.removePrefix("RDMA")}")?.let { MIX in items(it) } == true
        } ?: return null to "Samsung ABOX: no playback stream of ${INJECT_PCMS} that can be put on $MIX"
        val out = "ABOX SPUS OUT${inj.removePrefix("RDMA")}"
        controls.put(out, items(reply(out)!!).indexOf(MIX))
        val into = "ABOX SPUS IN${inj.removePrefix("RDMA")}"
        reply(into)?.let { r -> items(r).indexOf("RDMA").takeIf { it >= 0 }?.let { controls.put(into, it) } }

        val json = JSONObject().put("id", "auto/$device").put("router", "exynos-abox").put("card", 0)
            .put("capture", JSONObject().put("pcm", cap).put("pcm_name", CAPTURE_PCM).put("rate", 48000).put("channels", 2)
                .put("route", "-").put("rec_config", "-"))
            .put("inject", JSONObject().put("pcm", pcm[inj]).put("pcm_name", inj).put("rate", 48000).put("channels", 2)
                .put("route_by_session", JSONObject()))
            .put("session_by_slot", JSONObject().put("0", 1).put("1", 1))
            .put("call_controls", controls)
            // The outputs held off are the host's own silence, kept until the phone's audio has left the call (the
            // tones Android plays once a call is over); the route is given back at the call's end. One the route
            // itself sets to something is the route's.
            .put("quiet_controls", org.json.JSONArray((outputs + quiet).filter { controls.opt(it) == 0 }))
            .put("hal_params", JSONObject().put("enter", "g_call_forwarding_enable=true").put("leave", "g_call_forwarding_enable=false"))
            // The downlink this route records has passed the phone's own call volume (the modem is told the level of
            // Android's call volume). A Galaxy A30's first call test, 29 Nov 2026: our voice reached the caller, the
            // caller's came in at a fifth of full scale at best and a third of a second of it counted as heard. The
            // earpiece is held off for the call, so the level can be at its top while the call runs.
            .put("call_volume", "max")
        return Profile(json.getString("id"), json, "auto") to
            "Samsung ABOX call forwarding: $CAPTURE_PCM (pcm $cap) <- downlink, $inj (pcm ${pcm[inj]}) -> uplink, " +
                "${route.map { it.first }.distinct().size} route controls from the phone's own paths, ${outputs.size + quiet.size} outputs held off"
    }
}
