// SIM Relay host. Copyright (C) 2026 SIM Relay authors. GPL-3.0-or-later.
package dev.simrelay.host

import android.os.Build
import android.util.Log
import org.json.JSONObject

/**
 * MediaTek AFE (the Redmi Note 8 Pro's stack; per the AndroidDumps corpus also newer Dimensity chips) on a phone without
 * a profile, from the vendor's own audio_device.xml: the modem paths PLAYBACKn_TO_MD1 (our audio into the call) and
 * MD1_TO_CAPTURE* (the caller's audio), their controls switched on for the call; MD1_TO_ADDA_DL's controls (caller to
 * the DAC, host mic into the call) and any DL->DAC link of our playback channel held at 0 (host silence). PCM numbers
 * from /proc/asound/pcm by name (PLAYBACK2 -> Playback_2, CAPTURE_MONO_1 -> Capture_Mono_1). Rates: simrelayd negotiates.
 * Each control must exist on the live card ([has], simrelayd HAS); the call test still decides full voice.
 */
object MtkAutoProfile {
    private const val TAG = "SimRelayHost"

    fun build(xml: String, has: (String) -> Boolean): Profile? {
        fun path(name: String): List<Pair<String, String>> =
            Regex("<path name=\"${Regex.escape(name)}\"[^>]*>(.*?)</path>", RegexOption.DOT_MATCHES_ALL).find(xml)?.groupValues?.get(1)
                ?.let { body -> Regex("<kctl name=\"([^\"]+)\" value=\"([^\"]+)\"").findAll(body).map { it.groupValues[1] to it.groupValues[2] }.toList() }
                .orEmpty()
        val toMd = Regex("<path name=\"(PLAYBACK(\\d+)_TO_MD1)\"").findAll(xml).map { it.groupValues[1] to it.groupValues[2] }.toList()
            .sortedBy { if (it.second == "2") 0 else 1 }.firstOrNull()
            ?: run { Log.i(TAG, "auto profile (MediaTek): no PLAYBACKn_TO_MD1 path"); return null }
        val fromMd = Regex("<path name=\"(MD1_TO_CAPTURE[A-Z_0-9]*)\"").findAll(xml).map { it.groupValues[1] }.toList()
            .sortedBy { when (it) { "MD1_TO_CAPTURE_MONO_1" -> 0; "MD1_TO_CAPTURE2" -> 1; else -> 2 } }.firstOrNull()
            ?: run { Log.i(TAG, "auto profile (MediaTek): no MD1_TO_CAPTURE path"); return null }
        val pcmNames = AsoundPcm.byName()
        val injName = "Playback_${toMd.second}"
        val capName = feName(fromMd.removePrefix("MD1_TO_"))
        val injPcm = pcmNames[injName]
        val capPcm = pcmNames[capName]
        if (injPcm == null || capPcm == null) { Log.i(TAG, "auto profile (MediaTek): PCM $injName=$injPcm, $capName=$capPcm"); return null }
        val on = (path(toMd.first) + path(fromMd)).filter { it.second == "1" || it.second.equals("On", true) }.map { it.first }
        val dl = "DL${toMd.second}"
        // Every DAC link of the modem's capture side (both channels) and of our playback channel, if the card has it
        val mdPcm = on.firstNotNullOfOrNull { Regex("PCM_(\\d+)_").find(it)?.groupValues?.get(1) }
        val off = (path("MD1_TO_ADDA_DL").map { it.first } +
            (1..4).flatMap { ch -> (1..2).flatMap { s -> listOfNotNull("ADDA_DL_CH$ch ${dl}_CH$s",
                mdPcm?.let { "ADDA_DL_CH$ch PCM_${it}_CAP_CH$s" }) } }.filter(has)).distinct()
        val missing = (on + off).distinct().filterNot(has)
        if (on.isEmpty() || missing.isNotEmpty()) { Log.i(TAG, "auto profile (MediaTek): on=$on missing=$missing"); return null }
        val controls = JSONObject().apply { off.forEach { put(it, 0) }; on.forEach { put(it, 1) } }
        val json = JSONObject().put("id", "auto/${Build.DEVICE}").put("router", "mtk-afe").put("card", 0)
            .put("capture", JSONObject().put("pcm", capPcm).put("rate", 16000).put("channels", if ("Mono" in capName) 1 else 2)
                .put("route", "-").put("rec_config", "-"))
            .put("inject", JSONObject().put("pcm", injPcm).put("rate", 48000).put("channels", 2).put("route_by_session", JSONObject()))
            .put("session_by_slot", JSONObject().put("0", 1).put("1", 1))
            .put("call_controls", controls)
        Log.i(TAG, "auto profile built (MediaTek): ${toMd.first} -> $injName (pcm $injPcm), $fromMd -> $capName (pcm $capPcm), " +
            "${on.size} on, ${off.size} held off")
        return Profile(json.getString("id"), json, "auto")
    }

    /** CAPTURE_MONO_1 -> Capture_Mono_1, CAPTURE2 -> Capture_2 (MediaTek's front-end PCM names). */
    fun feName(s: String): String = s.split('_').joinToString("_") { w -> w.lowercase().replaceFirstChar { it.uppercase() } }
        .replace(Regex("^Capture(\\d)"), "Capture_$1")

}

/**
 * MediaTek's older audio driver ("common_int": MT6765, 6761, 6762, 6771, 6739, 6763; a Redmi 9A, a Galaxy A12, a Doov
 * R70) on a phone without a profile. Its audio_device.xml names no modem path and its kernel has no control for a
 * single link of the call: the phone's own call stream wires microphone and earpiece to the modem inside the kernel.
 * The same kernel carries MediaTek's "USB phone call" stream, one PCM with both directions (the modem's downlink to
 * read, the modem's uplink to write) and a selector that takes the phone's microphone off the uplink once that stream's
 * capture runs. simrelayd opens it in steps, at the rate of the phone's own call stream ("a stepped route", audio.c);
 * what the profile gives it is the stream, the call stream to wait for, the selector, and the amplifier switches
 * to hold off: the caller's voice still reaches the phone's DAC in this driver, so the host is silent by its
 * amplifiers being off. The driver tells of no change to a control, so the daemon reads the held ones back ten times
 * a second ("watch_ms"); an amplifier switch is given back only to a call that still runs ("rest_controls"). The
 * rate of the phone's call stream is the kernel's to tell; where it doesn't (Android 11 and later), the codec's own
 * two rate controls stand in ("voice_rate_controls": playback, recording). The downlink read here has passed the
 * modem's own share of the call volume (MediaTek sets part of it as a digital gain in the modem), so the phone's call
 * volume is put at its top for a relayed call ("call_volume"): a Doov R70's first calls on this route, 6 Dec 2026,
 * brought the caller in at a peak of 600 to 700 of 32768 (every other host: 11000 and more), "faint but clear" at
 * the iPhone and too quiet for the call test to count as heard. The amplifiers are held off, so the host stays silent.
 * Built 5 Dec 2026 from the kernel's source and a Doov R70's inventory, with no such phone at hand: the call test
 * decides. Pure (AutoProfileTest).
 */
object MtkUsbCallAutoProfile {
    private const val STREAM = "Voice_USB_PLayback"
    private const val CALL_STREAM = "Voice_MD1_PLayback"
    private const val SELECT = "USB_Voice_UL_Select"
    private const val MODEM = "USB_Modem_Select"
    private val RATES = listOf("Codec_DAC_SampleRate", "Codec_ADC_SampleRate")
    /** Earpiece, speaker (the codec's and an external one), headset. */
    private val AMPS = listOf("Voice_Amp_Switch", "Speaker_Amp_Switch", "Ext_Speaker_Amp_Switch", "Headset_Speaker_Amp_Switch",
        "Audio_Amp_L_Switch", "Audio_Amp_R_Switch")

    /**
     * [ask]: simrelayd's answer to "HAS <control>" ("OK count=1 items=primary|usb", "ERR ..."); [pcmLines]: the lines
     * of /proc/asound/pcm. The profile, or null, and what to say about it; "" when this is not such a phone at all.
     */
    fun build(device: String, ask: (String) -> String, pcmLines: List<String>): Pair<Profile?, String> {
        fun line(name: String) = pcmLines.firstNotNullOfOrNull { l -> Regex("^(\\d+)-(\\d+): (\\S+)(.*)").find(l)?.groupValues?.takeIf { it[3] == name } }
        val stream = line(STREAM) ?: return null to ""
        fun items(control: String): List<String>? = ask(control).takeIf { it.startsWith("OK") }
            ?.let { Regex("items=(.*)$").find(it)?.groupValues?.get(1)?.split('|') }
        val said = "MediaTek's USB-call stream"
        if ("playback" !in stream[4] || "capture" !in stream[4]) return null to "$said: PCM $STREAM has not both directions"
        val call = line(CALL_STREAM) ?: return null to "$said: no PCM $CALL_STREAM"
        if (items(SELECT)?.map { it.lowercase() } != listOf("primary", "usb")) return null to "$said: no $SELECT with primary|usb (${ask(SELECT)})"
        if (items(MODEM)?.firstOrNull()?.lowercase() != "md1") return null to "$said: no $MODEM starting at md1"
        val amps = AMPS.filter { items(it)?.firstOrNull()?.lowercase() == "off" }
        if (amps.isEmpty()) return null to "$said: none of the amplifier switches"
        val pcm = stream[2].toInt()
        val controls = JSONObject().put(MODEM, 0).apply { amps.forEach { put(it, 0) } }
        fun side() = JSONObject().put("pcm", pcm).put("pcm_name", STREAM).put("rate", 16000).put("channels", 2)
        val json = JSONObject().put("id", "auto/$device").put("router", "mtk-usbcall").put("card", stream[1].toInt())
            .put("capture", side().put("route", "-").put("rec_config", "-"))
            .put("inject", side().put("route_by_session", JSONObject()))
            .put("session_by_slot", JSONObject().put("0", 1).put("1", 1))
            .put("voice_pcm_by_session", JSONObject().put("1", call[2].toInt()))
            .put("uplink_select", SELECT).put("watch_ms", 100).put("call_volume", "max")
            .put("voice_rate_controls", org.json.JSONArray(RATES.map { if (ask(it).startsWith("OK")) it else "" }))
            .put("call_controls", controls)
            .put("quiet_controls", org.json.JSONArray(amps)).put("rest_controls", org.json.JSONArray(amps))
        return Profile(json.getString("id"), json, "auto") to
            "$said: PCM $pcm both ways at the rate of the phone's call stream (PCM ${call[2].toInt()}), ${amps.size} amplifier switches held off in a call"
    }
}

/** The sound card's PCM devices by name, from /proc/asound/pcm (needs root: apps can't read /proc/asound). Profiles
 *  name PCMs where the number varies per board (MediaTek "Capture_Mono_1", Qualcomm "MultiMedia9"). */
object AsoundPcm {
    /** [byName] for the PCMs that have a playback stream ("00-01: MultiMedia2 (*) :  : playback 1 : capture 1"). */
    fun playbackByName(): Map<String, Int> = Root.sh("cat /proc/asound/pcm", 10_000).out.lines().filter { "playback" in it }
        .mapNotNull { Regex("^(\\d+)-(\\d+): (\\S+)").find(it)?.groupValues }.associate { it[3] to it[2].toInt() }

    /** The file's lines as they are (which directions a PCM has is in them). */
    fun lines(): List<String> = Root.sh("cat /proc/asound/pcm", 10_000).out.lines()

    fun byName(): Map<String, Int> = Root.sh("cat /proc/asound/pcm", 10_000).out.lines().mapNotNull { Regex("^(\\d+)-(\\d+): (\\S+)").find(it)?.groupValues }
        .associate { it[3] to it[2].toInt() }
}
