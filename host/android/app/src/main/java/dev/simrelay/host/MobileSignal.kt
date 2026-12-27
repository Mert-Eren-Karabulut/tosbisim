// SIM Relay host. Copyright (C) 2026 SIM Relay authors. GPL-3.0-or-later.
package dev.simrelay.host

import android.content.Context
import android.telephony.SubscriptionManager
import android.telephony.TelephonyManager

/**
 * How strong this phone's mobile network is during a call (dBm, of the SIM that carries its mobile data).
 *
 * A call over the internet takes the phone's voice in over this phone's mobile data (or its Wi-Fi), and nothing in a
 * call's numbers said how good that was. In the hosts' poor-call reports of 17 to 27 Dec 2026 the commonest picture
 * was the phone's audio arriving with holes on that path: 71 of 253 five-second stretches got under 450 of 500 frames,
 * frames held for seconds and then delivered in one lump (233, 192, then 986 frames a stretch on a Galaxy S20 FE,
 * 18 Dec 2026), which is how a mobile link at weak signal behaves, but neither end's signal was written anywhere, so
 * that stayed a guess.
 *
 * [BleLink] looks every 5 s while a call is up, beside [LinkSignal]. The log gets the call's first look and every
 * one that moved [STEP] dB or more or changed the kind of network; the call's numbers get [summary].
 */
object MobileSignal {
    const val STEP = 8
    private const val MAX = 2_000
    private val looks = ArrayList<Int>()
    private val kinds = LinkedHashSet<String>()
    private var said = 0
    private var saidKind = ""

    @Synchronized fun begin() { looks.clear(); kinds.clear(); said = 0; saidKind = "" }

    /** One look. Returns the line to log, or null when nothing moved since the last line. Pure but for its store. */
    @Synchronized fun seen(dbm: Int, kind: String): String? {
        if (dbm >= -20 || dbm < -150) return null          // Integer.MAX_VALUE and the like: a radio without an answer
        if (looks.size < MAX) looks += dbm
        kinds += kind
        val before = said; val beforeKind = saidKind
        if (before != 0 && kotlin.math.abs(dbm - before) < STEP && kind == beforeKind) return null
        said = dbm; saidKind = kind
        return if (before == 0) "mobile signal: $dbm dBm $kind" else "mobile signal: $dbm dBm $kind (was $before $beforeKind)"
    }

    /** "lte: typical -104 dBm, weakest -118 dBm, 21 looks"; "" for a call without a look (no SIM for data, no answer). */
    @Synchronized fun summary(): String {
        if (looks.isEmpty()) return ""
        val s = looks.sorted()
        return "${kinds.joinToString("+")}: typical ${s[s.size / 2]} dBm, weakest ${s.first()} dBm, ${s.size} looks"
    }

    /** The kind of network, by Android's number for it. Pure. */
    fun kind(type: Int): String = when (type) {
        TelephonyManager.NETWORK_TYPE_GSM, TelephonyManager.NETWORK_TYPE_GPRS, TelephonyManager.NETWORK_TYPE_EDGE -> "2g"
        TelephonyManager.NETWORK_TYPE_UMTS, TelephonyManager.NETWORK_TYPE_HSDPA, TelephonyManager.NETWORK_TYPE_HSUPA,
        TelephonyManager.NETWORK_TYPE_HSPA, TelephonyManager.NETWORK_TYPE_HSPAP -> "3g"
        TelephonyManager.NETWORK_TYPE_LTE -> "lte"
        TelephonyManager.NETWORK_TYPE_NR -> "nr"
        TelephonyManager.NETWORK_TYPE_IWLAN -> "wifi-calling"
        TelephonyManager.NETWORK_TYPE_UNKNOWN -> "none"
        else -> "type$type"
    }

    /** Look now: the data SIM's strongest reading and its network. The line to log, or null. */
    @Suppress("MissingPermission")
    fun look(ctx: Context): String? = runCatching {
        val sub = SubscriptionManager.getDefaultDataSubscriptionId()
        val tm = ctx.getSystemService(TelephonyManager::class.java)
            .let { if (sub != SubscriptionManager.INVALID_SUBSCRIPTION_ID) it.createForSubscriptionId(sub) else it }
        val dbm = tm.signalStrength?.cellSignalStrengths?.map { it.dbm }?.filter { it in -150..-21 }?.maxOrNull() ?: return null
        seen(dbm, kind(runCatching { tm.dataNetworkType }.getOrDefault(TelephonyManager.NETWORK_TYPE_UNKNOWN)))
    }.getOrNull()
}
