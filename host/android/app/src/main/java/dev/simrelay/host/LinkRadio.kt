// SIM Relay host. Copyright (C) 2026 SIM Relay authors. GPL-3.0-or-later.
package dev.simrelay.host

import android.util.Log

/**
 * What the host's Bluetooth radio does under a call, as far as an app can learn it: the link's radio mode (PHY) and who
 * is scanning. Both go into every call's numbers (CallAudioCheck), so a report says them without anyone being asked.
 *
 * A Galaxy A13 host (MediaTek) handed the caller's audio to its Bluetooth on time and the phone still got it late and
 * in bursts, or half of it (7 to 10 Nov 2026). One frame a packet or two made no difference, and the phone's audio
 * reached the A13 smoothly in the same calls: the limit sits in what the A13's radio sends, below anything the host
 * could see. Asking that host for the slower 1M mode did not help (the link really ran on it, nobody scanned, and the
 * phone got 59%), so every host asks for 2M again. What the chip itself did with the audio is read after the call
 * from Android's own record of it ([HciRing]).
 */
object LinkRadio {
    private const val TAG = "SimRelayHost"
    // BluetoothDevice.PHY_LE_*: 1 = 1M, 2 = 2M, 3 = coded; the masks to ask with: 1 = 1M, 2 = 2M
    const val MASK_1M = 1
    const val MASK_2M = 2

    fun phyName(phy: Int): String = when (phy) { 1 -> "1M"; 2 -> "2M"; 3 -> "coded"; else -> "?" }

    /** The radio mode every link is asked for: 2M, the faster one. */
    const val mask = MASK_2M

    /** The mode the link last reported, sending/receiving ("2M/2M"); "?" until the stack says. */
    @Volatile var inUse = "?"; private set

    private val notes = ArrayDeque<String>()
    private val clock = java.text.SimpleDateFormat("HH:mm:ss", java.util.Locale.ROOT)

    /** The last few things asked and heard, with their time: a call's numbers carry them. */
    fun history(): String = synchronized(notes) { notes.joinToString(", ") }

    private fun note(what: String) = synchronized(notes) {
        notes.addLast("${clock.format(java.util.Date())} $what")
        while (notes.size > 8) notes.removeFirst()
    }

    /** The host asked the link for a mode (BleLink). */
    fun asked(mask: Int, why: String) {
        Log.i(TAG, "BLE radio mode: asking for ${phyName(mask)} ($why)")
        note("asked ${phyName(mask)}")
    }

    /** The stack reported the link's mode: after a change, or because the host read it. */
    fun seen(tx: Int, rx: Int, status: Int, how: String) {
        Log.i(TAG, "BLE radio mode $how: sending ${phyName(tx)}, receiving ${phyName(rx)} (status $status)")
        if (status != 0) { note("$how failed ($status)"); return }
        inUse = "${phyName(tx)}/${phyName(rx)}"
        note("$how $inUse")
    }

    /** A new link starts on 1M whatever the last one ran on. */
    fun linkUp() { inUse = "?"; links = emptyMap(); linkLooked = false; note("link up") }

    // ---- who scans

    /** App names worth naming: the system's and the phone maker's. Anything else a user installed stays unnamed. */
    private val SYSTEM = listOf("android", "com.android.", "com.google.", "com.samsung.", "com.sec.", "com.mediatek.",
        "com.xiaomi.", "com.miui.", "com.qualcomm.", "com.qti.", "dev.simrelay.")
    private val APP = Regex("""^(\S+) \((?:Un)?[Rr]egistered\)$""")
    private val ENTRY = Regex("""^\d\d-\d\d (\d\d:\d\d:\d\d) - (\d+)ms\b""")
    private val MODE = Regex("""ScanMode=(\w+)""")
    private val STACK = Regex("""Le scan:(\w+)""")

    /**
     * The Bluetooth scans in `dumpsys bluetooth_manager`'s scanner list, in a line: per app the scans running now and
     * its last ones ("com.google.uid.shared: now BALANCED 79s + 21:50:04 LOW_LATENCY 6s | stack scan on"). A scan
     * shares the one radio with the call's link. Pure (LinkRadioTest); "" when the dump has no scanner list.
     */
    fun scans(dump: String): String {
        val apps = LinkedHashMap<String, MutableList<String>>()
        var app = ""; var ongoing = false; var listed = false
        var pending: Pair<String, Long>? = null                // a scan whose mode line hasn't come yet: (start, ms)
        var stack = ""
        fun flush(mode: String) {
            val p = pending ?: return
            pending = null
            apps.getOrPut(app) { ArrayList() } += "${if (ongoing) "now" else p.first} $mode ${p.second / 1000}s"
        }
        for (raw in dump.lineSequence()) {
            val line = raw.trim()
            if (line.startsWith("GATT Scanner Map")) { listed = true; continue }
            STACK.find(line)?.let { stack = if (it.groupValues[1] == "enabled") "stack scan on" else "stack scan off" }
            APP.matchEntire(line)?.let { m ->
                flush("?")
                val name = m.groupValues[1].substringBefore(':')
                app = if (SYSTEM.any { name == it || name.startsWith(it) }) name else "another app"
                ongoing = false
            }
            when {
                line.startsWith("Ongoing scans") -> { flush("?"); ongoing = true }
                line.startsWith("Last ") && "scans" in line -> { flush("?"); ongoing = false }
                else -> ENTRY.find(line)?.let { m ->
                    flush("?")
                    pending = m.groupValues[1] to (m.groupValues[2].toLongOrNull() ?: 0)
                } ?: MODE.find(line)?.let { flush(it.groupValues[1]) }
            }
        }
        flush("?")
        if (!listed && apps.isEmpty()) return stack
        val list = if (apps.isEmpty()) "no scans" else apps.entries.joinToString("; ") { (a, s) -> "$a: ${s.take(4).joinToString(" + ")}" }
        return (list.take(480) + if (stack.isEmpty()) "" else " | $stack")
    }

    // ---- small radio packets

    private var prefs: android.content.SharedPreferences? = null
    @Volatile private var small: Boolean? = null

    /** adb debug (AUDIO_LEAN): treat this host's link as one of small packets until the app restarts. */
    @Volatile var smallForced = false

    /** Reads what earlier looks learned about this host's link (HostApp, once). */
    fun init(ctx: android.content.Context) {
        val p = ctx.applicationContext.getSharedPreferences("link", android.content.Context.MODE_PRIVATE)
        prefs = p
        if (p.contains("small")) small = p.getBoolean("small", false)
    }

    /**
     * This host's Bluetooth link sends in the smallest radio packets, 27 bytes: seen in the chip's record ([look]), by
     * this run or an earlier one (a call can start before the first look at a new link). A Galaxy A13's chip allows
     * no more (12 Nov 2026), and such a link is the only one whose call audio may go lean ([LeanAudio]). False until
     * a record says so, or, where no record has said anything, the phone is one known to declare 27 bytes
     * ([declaresSmall]): on every other host a struggling link means the phone is leaving Bluetooth range, and that
     * call belongs on the internet, not on a lower bit rate.
     */
    val smallPackets: Boolean get() = smallForced || small == true || (small == null && declaresSmall)

    /**
     * A phone whose Bluetooth driver tells Android that its chip's longest radio packet is 27 bytes, known by its maker
     * and chip platform: Samsung's phones on MediaTek's mt6768 (Helio P65, G80). Android never asks a chip for more
     * than it declares, so nothing the host asks lifts such a link ([BleLink.askLongPackets] and the socket service's
     * request in 0.12.65 both end at that cap). Known from a Galaxy A13 (mt6768, Android 14): its chip's record showed
     * the host's Bluetooth asking for 27 bytes (12 Nov 2026), and its owner's change to that driver's answer alone
     * (the chip's "longest packet" answer rewritten to 251 bytes) made the same chip send long packets (16 Dec 2026).
     * A Galaxy A31 (mt6768, Android 12) keeps no record a look can read, and its phone gets 22 to 36 of 50 frames a
     * half-second seconds into a call at -26 to -72 dBm, with and without the hotspot, on 0.12.59 to 0.12.65: the
     * A13's picture before it went lean. The rule holds only while no record has said what the link agreed: a record
     * that shows longer packets (a phone with a corrected driver) ends it. Pure (LinkRadioTest).
     */
    fun declaresSmall(maker: String, names: List<String>): Boolean =
        maker.equals("samsung", ignoreCase = true) && names.any { n -> SAMSUNG_SMALL.any { n.contains(it, ignoreCase = true) } }
    private val SAMSUNG_SMALL = listOf("mt6768", "mt6769")
    private val declaresSmall: Boolean by lazy {
        declaresSmall(android.os.Build.MANUFACTURER, listOf(Compat.soc(), Compat.prop("ro.board.platform"), android.os.Build.HARDWARE))
    }

    /**
     * Two whole frames of call audio a write, on every link that is not one of small packets. In its bad stretches a
     * link passes one of the host's packets per connection slot and no more (15 ms: 62 to 66 frames a second where a
     * call makes 100). First seen on MediaTek hosts (a Galaxy A13, Nov 2026, a Galaxy A31, 9 Dec 2026) and paired
     * there since 0.12.59; the phones' reports of faded Bluetooth audio show the same ceiling on the others, steady to
     * the frame: 31/32/31 frames a half second from a Galaxy J7 Pro (Exynos), 32/32/32 from a Redmi Note 9 Pro and
     * 31 to 37 from a Redmi Note 8 (Qualcomm), 28 Nov to 11 Dec 2026, with every one of the phone's own frames
     * arriving at the host meanwhile. A pair is one long radio packet, 50 a second at the call's full bit rate, so
     * one packet a slot carries 133 frames a second (up to 10 ms more on the way to the phone).
     * With 27-byte packets a pair is three or four radio packets and gains nothing, so those links get lean audio
     * ([LeanAudio]). adb debug: AUDIO_LEAN --ez pairs true|false.
     */
    val pairs: Boolean get() = pairsForced ?: !smallPackets
    @Volatile var pairsForced: Boolean? = null

    /** Frames a write to the phone: 2 with [pairs], else 1. adb debug: AUDIO_LEAN --ei pack N (0 = as the host decides). */
    val pack: Int get() = packForced ?: if (pairs) 2 else 1
    @Volatile var packForced: Int? = null

    /** For a call's numbers: "yes", "no", "?" (no record ever said), "forced". */
    fun smallText(): String = when {
        smallForced -> "forced"; small == null -> if (declaresSmall) "by its maker and chip" else "?"; small == true -> "yes"; else -> "no"
    }

    /** A look saw what the link agreed. Pure but for the stored copy. */
    internal fun learned(link: HciRing.Link?) {
        val s = link?.small ?: return
        if (s == small) return
        small = s
        Log.i(TAG, "BLE link: ${if (s) "small radio packets (27 B) on this host" else "radio packets longer than 27 B on this host"}")
        runCatching { prefs?.edit()?.putBoolean("small", s)?.apply() }
    }

    // ---- one look at the Bluetooth stack: who scans, and what the chip did

    // Where Android writes the record, and where Samsung's does (a Galaxy A13 on Android 14, 11 Nov 2026)
    private const val RINGS = "/data/misc/bluetooth/logs/btsnooz_hci.log /data/log/bt/btsnooz_hci.log"
    private const val MARK = "@ring"

    /** [scans]; how the chip sent the busiest link's last seconds, as numbers and in words; what that link agreed. */
    class Look(val scans: String, val sending: HciRing.Sending?, val hci: String, val link: String)

    @Volatile private var links: Map<Int, HciRing.Link> = emptyMap()
    @Volatile private var buffers = ""
    @Volatile private var chip = ""                 // [HciRing.chip], kept: its answers leave the record with time
    @Volatile private var longestIn = 0             // [HciRing.longestIn], the most seen since the app started
    @Volatile private var linkLooked = false
    @Volatile private var dumpTried = false

    private val MTK = Regex("""\bmt\d{4}""", RegexOption.IGNORE_CASE)
    /** A MediaTek chip, by the names a phone gives it. Pure (LinkRadioTest). */
    fun isMediatek(names: List<String>): Boolean = names.any { it.contains("mediatek", ignoreCase = true) || MTK.containsMatchIn(it) }
    private val mediatek: Boolean by lazy { isMediatek(listOf(Compat.soc(), Compat.prop("ro.board.platform"), android.os.Build.HARDWARE)) }

    /**
     * One root command, two seconds or three: the Bluetooth dump's scanner list, then the record of the chip's traffic
     * that the same dump has just written ([HciRing]). Only numbers leave here. Asked at a call's end and by [linkLook],
     * never during a call: the dump runs inside the Bluetooth stack. Never throws.
     */
    fun look(): Look = runCatching {
        val r = Root.sh("dumpsys bluetooth_manager | sed -n '/GATT Scanner Map/,/GATT Advertiser Map/p;/Le scan:/p' | head -c 16000; " +
            "echo; echo $MARK; f=\$(ls -t $RINGS 2>/dev/null | head -1); if [ -n \"\$f\" ]; then echo age \$(( \$(date +%s) - \$(stat -c %Y \$f) )); base64 \$f | head -c 8000000; " +
            "else echo none; ls /data/misc/bluetooth/logs /data/log/bt 2>&1 | head -12; fi", 3_000)
        val dump = r.out.substringBefore("\n$MARK\n")
        val rest = r.out.substringAfter("\n$MARK\n", "")
        val scans = scans(dump)
        if (rest.isEmpty()) return@runCatching Look(scans, null, "no answer", "")
        if (!rest.startsWith("age ")) {
            // No such file on this phone: what its Bluetooth keeps instead, by name (a folder listing, no content)
            val names = rest.lines().drop(1).map { it.trim() }.filter { it.isNotEmpty() && it != "timeout" }.joinToString(" ").take(200)
            return@runCatching Look(scans, null, "no record file ($names)", "")
        }
        val age = rest.substringBefore('\n').removePrefix("age ").trim().toLongOrNull() ?: -1
        val b64 = rest.substringAfter('\n').filterNot { it.isWhitespace() }.removeSuffix("timeout")
        val file = java.util.Base64.getDecoder().decode(b64.take(b64.length - b64.length % 4))
        val (recs, how) = HciRing.read(file)
        val stale = if (age in 0..5) "" else ", written $age s ago"
        if (recs.isEmpty()) return@runCatching Look(scans, null, "record not readable (${HciRing.probe(file)}$stale)", "")
        links = HciRing.links(recs, links)
        HciRing.buffers(recs).let { if (it.isNotEmpty()) buffers = it }
        HciRing.chip(recs).let { if (it.isNotEmpty()) chip = it }
        longestIn = maxOf(longestIn, HciRing.longestIn(recs, links.keys))
        val s = HciRing.sending(recs)
        val agreed = s?.let { links[it.handle] } ?: links.values.singleOrNull()
        learned(agreed)
        // With how many links share the chip: its room is divided between them
        val link = agreed?.text().orEmpty() +
            (if (buffers.isEmpty()) "" else ", chip room $buffers") + (if (links.size > 1) ", ${links.size} links up" else "") +
            (if (chip.isEmpty()) "" else ", chip $chip") + (if (longestIn > 0) ", longest packet in $longestIn B" else "")
        Look(scans, s, (s?.text() ?: "no data sent") + " | ${HciRing.size(recs)}${if (how.isEmpty()) "" else ", $how"}$stale", link.removePrefix(", "))
    }.getOrElse { Look("", null, "failed: ${it.javaClass.simpleName}", "") }

    /**
     * The record of the chip's traffic alone, with how it was found, or no records and why. For a pairing that went
     * nowhere ([PairWatch]), never in a call. Where the Bluetooth dump writes no file, the record is in the dump's own
     * text (Android 12 and older, and makers who kept that: a Xiaomi on Android 13 has no file either, 28 Nov 2026):
     * the same entries [HciRing] reads from a Galaxy A13's file, compressed, behind a nine-byte lead. Never throws.
     */
    fun record(): Record = runCatching {
        // A file the dump did not just write is another time's record: then the dump's own text, if it has one
        val r = Root.sh("d=\$(dumpsys bluetooth_manager 2>/dev/null); f=\$(ls -t $RINGS 2>/dev/null | head -1); a=999999; " +
            "[ -n \"\$f\" ] && a=\$(( \$(date +%s) - \$(stat -c %Y \$f) )); " +
            "if [ \$a -le 60 ]; then echo file \$a; base64 \$f | head -c 8000000; " +
            "else echo dump; echo \"\$d\" | sed -n '/BEGIN:BTSNOOP_LOG_SUMMARY/,/END:BTSNOOP_LOG_SUMMARY/p' | head -c 3000000; fi", 12_000)
        val first = r.out.substringBefore('\n')
        val body = r.out.substringAfter('\n', "")
        val b64 = (if (first == "dump") body.lines().filterNot { it.startsWith("---") }.joinToString("") else body)
            .filterNot { it.isWhitespace() }.removeSuffix("timeout")
        if (first != "dump" && !first.startsWith("file ")) return@runCatching Record(emptyList(), "no answer")
        if (b64.length < 16) return@runCatching Record(emptyList(), if (first == "dump") "no record file, none in the dump" else "empty record file")
        val bytes = java.util.Base64.getDecoder().decode(b64.take(b64.length - b64.length % 4))
        val (recs, how) = HciRing.read(if (first == "dump") HciRing.FILE_HEAD + bytes else bytes, oldUs = first == "dump" && HciRing.dumpInUs(bytes))
        val age = first.removePrefix("file ").trim().toLongOrNull() ?: 0
        val where = (if (first == "dump") "from the dump" else "from the file") + (if (how.isEmpty()) "" else ", $how") + (if (age > 5) ", written $age s ago" else "")
        if (recs.isEmpty()) return@runCatching Record(emptyList(), "record not readable (${HciRing.probe(if (first == "dump") HciRing.FILE_HEAD + bytes else bytes)}, $where)")
        // When the last entry was made: a file's entries carry the time, a dump's text says it once in its lead
        val endMs = if (first == "dump") HciRing.dumpEndMs(bytes) else if (how.startsWith("old layout")) 0 else (recs.last().t - HciRing.EPOCH_US) / 1000
        val ago = (System.currentTimeMillis() - endMs) / 1000.0
        val known = endMs > 0 && ago > -5 && ago < 86_400
        Record(recs, "${HciRing.size(recs)}, $where" + if (known) "" else ", times count back from the record's last entry", if (known) maxOf(0.0, ago) else 0.0)
    }.getOrElse { Record(emptyList(), "failed: ${it.javaClass.simpleName}") }

    /** [record]'s answer: the records, how they were found (or why there are none), and how long ago the last one was made (0 = not known). */
    class Record(val recs: List<HciRing.Rec>, val how: String, val endAgo: Double = 0.0)

    /**
     * What a link agreed on (packet length, interval), while the record still holds it: a call's audio pushes that out
     * within seconds. Once per link, 20 s after the phone's Hello, on MediaTek hosts only: theirs is the sending that
     * needs explaining, and a look is a dump inside the Bluetooth stack. 0.12.32 looked on every full-voice host 6 s
     * after a link came up, which is when a restarted host may be dropping that link or switching Bluetooth off and on to
     * get an iPhone's Hello; an iPhone did not get back to its Redmi Note 9 Pro over Bluetooth for three minutes after
     * that host updated itself (11 Nov 2026). Nothing shows the look caused it; it no longer runs there. Any thread.
     */
    fun linkLook() {
        if (!mediatek || linkLooked || !VoiceGate.fullVoice || CallRegistry.anyCall()) return
        linkLooked = true
        Thread {
            var l = look()
            // No record file on this phone (a Galaxy A31 on Android 12: "no record file"): Android 12 and older keep
            // the record in the dump's own text ([record]). Read there once per start of the app, so what such a
            // host's link agreed is measured where it can be, and [declaresSmall] stands only where it cannot
            if (l.hci.startsWith("no record file") && !dumpTried) {
                dumpTried = true
                val rec = record()
                val fromDump = runCatching {
                    if (rec.recs.isEmpty()) return@runCatching null
                    links = HciRing.links(rec.recs, links)
                    HciRing.chip(rec.recs).let { if (it.isNotEmpty()) chip = it }
                    val agreed = links.values.singleOrNull()
                    learned(agreed)
                    (agreed?.text().orEmpty() + (if (links.size > 1) ", ${links.size} links up" else "") +
                        (if (chip.isEmpty()) "" else ", chip $chip")).removePrefix(", ")
                }.getOrNull()
                l = Look(l.scans, null, "${l.hci.take(60)}; the dump's text: ${rec.how.take(160)}", fromDump.orEmpty())
            }
            Log.i(TAG, "BLE link: ${l.link.ifEmpty { l.hci }}")
            // A look that got no answer says nothing: the next Hello looks again
            if (l.hci.startsWith("no answer") || l.hci.startsWith("failed")) { linkLooked = false; return@Thread }
            // Once per version, by itself: what the link agreed and what this phone's record keeps need no call to be
            // known, and the host whose sending needs explaining has been asked for enough calls (11 Nov 2026)
            Diag.event("link_radio", org.json.JSONObject().put("what", "agreed").put("hci_link", l.link).put("hci", l.hci)
                .put("bt_scans", l.scans).put("phy", inUse).put("small", smallText()), withLog = false, onceFor = Diag.version())
        }.apply { isDaemon = true }.start()
    }
}
