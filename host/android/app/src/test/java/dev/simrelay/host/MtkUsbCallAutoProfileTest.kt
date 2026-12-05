// SIM Relay host. Copyright (C) 2026 SIM Relay authors. GPL-3.0-or-later.
package dev.simrelay.host

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The automatic profile for MediaTek's older audio driver ([MtkUsbCallAutoProfile]), against the sound card a Doov
 * R70 (MT6765, Android 14) reported on 5 Dec 2026: the lines of its /proc/asound/pcm and the controls of its mixer
 * that matter here, written out (kernel names).
 */
class MtkUsbCallAutoProfileTest {
    private val pcm = listOf(
        "00-00: MultiMedia1_PLayback mt-soc-codec-tx-dai-0 :  : playback 1",
        "00-01: MultiMedia1_Capture mt-soc-codec-rx-dai-1 :  : capture 1",
        "00-02: Voice_MD1_PLayback mt-soc-codec-voicemd1-dai-2 :  : playback 1 : capture 1",
        "00-17: Voice_MD2_PLayback mt-soc-codec-voicemd2-dai-17 :  : playback 1 : capture 1",
        "00-26: Voice_USB_PLayback mt-soc-codec-voiceusb-dai-26 :  : playback 1 : capture 1",
        "00-27: Voice_USB_EchoRef mt-soc-codec-voiceusb-echoref-dai-27 :  : playback 1")
    private val card = mapOf(
        "Audio_Amp_R_Switch" to "Off|On", "Audio_Amp_L_Switch" to "Off|On", "Voice_Amp_Switch" to "Off|On",
        "Speaker_Amp_Switch" to "Off|On", "Headset_Speaker_Amp_Switch" to "Off|On", "Ext_Speaker_Amp_Switch" to "Off|On",
        "Receiver_Speaker_Switch" to "Off|On", "USB_Modem_Select" to "md1|md2", "USB_Voice_UL_Select" to "primary|usb",
        "USB_Voice_Loopback_Switch" to "Off|On", "Codec_ADC_SampleRate" to "", "Codec_DAC_SampleRate" to "")

    private fun build(pcmLines: List<String> = pcm, controls: Map<String, String> = card) =
        MtkUsbCallAutoProfile.build("r70", { n -> controls[n]?.let { if (it.isEmpty()) "OK count=1" else "OK count=1 items=$it" } ?: "ERR no such control" }, pcmLines)

    @Test fun theR70GetsTheUsbCallStreamBothWays() {
        val (p, said) = build()
        val j = p!!.json
        assertEquals("auto/r70", p.id)
        assertEquals("auto", p.source)
        assertEquals("mtk-usbcall", j.getString("router"))
        // One PCM for both directions, the phone's own call stream to wait for, the selector the daemon steps
        assertEquals(26, j.getJSONObject("capture").getInt("pcm"))
        assertEquals(26, j.getJSONObject("inject").getInt("pcm"))
        assertEquals(2, j.getJSONObject("voice_pcm_by_session").getInt("1"))
        assertEquals("USB_Voice_UL_Select", j.getString("uplink_select"))
        // The downlink read on this route has passed the modem's share of the call volume
        assertTrue(p.callVolumeMax)
        // Both SIMs' calls run on the one modem
        assertEquals(1, p.sessionForSlot(0))
        assertEquals(1, p.sessionForSlot(1))
        // Every amplifier switch of the card held off, the modem select at md1; the selector is no held control
        val cc = j.getJSONObject("call_controls")
        assertEquals(setOf("USB_Modem_Select", "Voice_Amp_Switch", "Speaker_Amp_Switch", "Ext_Speaker_Amp_Switch",
            "Headset_Speaker_Amp_Switch", "Audio_Amp_L_Switch", "Audio_Amp_R_Switch"), cc.keys().asSequence().toSet())
        assertTrue(cc.keys().asSequence().all { cc.getInt(it) == 0 })
        assertTrue(said, "PCM 26" in said && "6 amplifier switches" in said)
    }

    @Test fun theDaemonIsToldTheStepsTheWatchAndTheRestControls() {
        val l = build().first!!.daemonSetLines()
        assertTrue(l.containsAll(listOf("SET capture.pcm 26", "SET inject.pcm 26", "SET voice.pcm.1 2", "SET voice.pcm.2 -1",
            "SET uplink.select USB_Voice_UL_Select", "SET watch 100", "SET call USB_Modem_Select=0", "SET call Voice_Amp_Switch=0",
            "SET voice.rate.play Codec_DAC_SampleRate", "SET voice.rate.rec Codec_ADC_SampleRate",
            "SET call.quiet Voice_Amp_Switch", "SET call.rest Voice_Amp_Switch", "SET call.rest Audio_Amp_R_Switch")))
        // Nothing of Qualcomm's: no record route, no device mutes
        assertTrue(l.containsAll(listOf("SET capture -", "SET rec_config -", "SET inject.1 -", "SET mute.tx -", "SET mute.rx -")))
        // The modem select is held like any call control, and is not an output to keep silent
        assertTrue("SET call.quiet USB_Modem_Select" !in l && "SET call.rest USB_Modem_Select" !in l)
        // A profile of another family clears both in a daemon that had this one
        val other = Profile("x", org.json.JSONObject("""{"capture":{"pcm":0},"inject":{"pcm":23}}"""))
        assertTrue(other.daemonSetLines().containsAll(listOf("SET uplink.select -", "SET watch 0", "SET voice.rate.play -", "SET voice.rate.rec -")))
        // A codec without one of its rate controls: the other is still given, in its own place
        val one = build(controls = card - "Codec_DAC_SampleRate").first!!.daemonSetLines()
        assertTrue(one.containsAll(listOf("SET voice.rate.play -", "SET voice.rate.rec Codec_ADC_SampleRate")))
    }

    @Test fun everyControlItDrivesIsOneTheFitCheckAsksFor() {
        val names = build().first!!.controlNames()
        assertTrue("USB_Voice_UL_Select" in names && "Voice_Amp_Switch" in names && "USB_Modem_Select" in names)
    }

    @Test fun aCardWithFewerAmplifierSwitchesHoldsThoseItHas() {
        val (p, _) = build(controls = card - "Ext_Speaker_Amp_Switch" - "Headset_Speaker_Amp_Switch")
        assertEquals(5, p!!.json.getJSONObject("call_controls").length())
        assertEquals(4, p.json.getJSONArray("rest_controls").length())
    }

    @Test fun aPhoneWithoutThatStreamIsNotOfThisFamily() {
        // The newer MediaTek driver's card (or MT6580's older one): no such PCM, nothing to say
        val (p, said) = build(pcmLines = pcm.filterNot { "Voice_USB_PLayback" in it })
        assertNull(p)
        assertEquals("", said)
    }

    @Test fun whatIsMissingIsSaid() {
        build(pcmLines = pcm.map { if ("Voice_USB_PLayback" in it) it.removeSuffix(" : capture 1") else it }).let { (p, said) ->
            assertNull(p); assertTrue(said, "both directions" in said) }
        build(pcmLines = pcm.filterNot { "Voice_MD1" in it }).let { (p, said) -> assertNull(p); assertTrue(said, "Voice_MD1_PLayback" in said) }
        build(controls = card - "USB_Voice_UL_Select").let { (p, said) -> assertNull(p); assertTrue(said, "USB_Voice_UL_Select" in said) }
        // A selector whose options are other ones is not written by number
        build(controls = card + ("USB_Voice_UL_Select" to "usb|primary")).let { (p, _) -> assertNull(p) }
        build(controls = card.filterKeys { !it.endsWith("Amp_Switch") && !it.startsWith("Audio_Amp") }).let { (p, said) ->
            assertNull(p); assertTrue(said, "amplifier" in said) }
    }
}
