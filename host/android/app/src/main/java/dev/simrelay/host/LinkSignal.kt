// SIM Relay host. Copyright (C) 2026 SIM Relay authors. GPL-3.0-or-later.
package dev.simrelay.host

/**
 * How strongly this phone hears the other one during a call (dBm, the chip's own reading of the link).
 *
 * Nothing in a call's numbers said how good the radio link was. A host whose audio reached its phone late and in
 * bunches while every write left on time (a Galaxy A31, 11 Dec 2026) was carried in a pocket; the only signal readings
 * in its owner's reports were the ones the phone's app logs when a connect is stuck, minutes before the call: -86 to
 * -97 dBm, the edge of range. Whether the call itself ran there could not be read anywhere.
 *
 * [BleLink] looks every 5 s while a call is up. The log gets the call's first look and every one that moved [STEP] dB
 * or more from the last one said, so a steady call costs one line; the call's numbers get [summary].
 */
object LinkSignal {
    const val STEP = 8
    private const val MAX = 2_000                     // 2 h 45 min of looks
    private val looks = ArrayList<Int>()
    private var said = 0                              // 0: nothing said yet this call

    @Synchronized fun begin() { looks.clear(); said = 0 }

    /** One look. Returns the line to log, or null when the level is where the last line left it. */
    @Synchronized fun seen(dbm: Int): String? {
        if (dbm >= 0 || dbm < -120) return null       // 0 and 127: a chip without an answer
        if (looks.size < MAX) looks += dbm
        val before = said
        if (before != 0 && kotlin.math.abs(dbm - before) < STEP) return null
        said = dbm
        return if (before == 0) "link signal: $dbm dBm" else "link signal: $dbm dBm (was $before)"
    }

    /** "typical -63 dBm, weakest -88 dBm, 21 looks"; "" for a call without a look (no Bluetooth link, or no answer). */
    @Synchronized fun summary(): String {
        if (looks.isEmpty()) return ""
        val s = looks.sorted()
        return "typical ${s[s.size / 2]} dBm, weakest ${s.first()} dBm, ${s.size} looks"
    }
}
