// SIM Relay host. Copyright (C) 2026 SIM Relay authors. GPL-3.0-or-later.
package dev.simrelay.host

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.net.wifi.WifiManager
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.os.SystemClock
import android.util.Log
import dev.simrelay.protocol.v1.HostWifi as HostWifiMsg
import dev.simrelay.protocol.v1.WifiAddResult
import dev.simrelay.protocol.v1.WifiScanResult
import java.util.concurrent.Executors

/**
 * The host's own Wi-Fi connection (not the hotspot), one rule on every phone (protocol HostWifi): off while the
 * hotspot is on; else on when the user's switch is, the client near or away. Never switched during a call; left
 * alone until a client is paired.
 *
 * Until 7 Dec 2026 the rule (18 Oct) also kept Wi-Fi off while the client was near on Bluetooth, and the switch was
 * "use Wi-Fi when I'm away": a host next to its phone needs no internet for calls and texts. But it uses its own:
 * updates, reports, the wake-up notes for the phone, the internet link kept ready. Three owners wrote in four days
 * that the host would not join the network they had saved, 15 of 18 hosts had a network saved, and the three hosts
 * with mobile data off were offline whenever their phone was beside them. The switch keeps its name in the protocol
 * (use_when_away) and its "on" reason (AWAY): a phone app from before shows "Connected to ..." for it.
 *
 * Saved networks, scans and joins go through `cmd wifi` as root: the same commands on Android 11-14 and every maker
 * checked so far (Redmi Note 8 Pro / Android 11, S20 FE / Android 13), where the app APIs need NETWORK_SETTINGS.
 *
 * A scan or a join is several seconds of steps on a background thread, and the phone is kept awake for them ([awake]).
 * Left to itself a host on battery with its screen off sleeps between the steps: a Redmi Note 8 took 47 to 86 s over a
 * scan meant to take ten and found no network each time, with the phone's app long past its wait ("the host didn't
 * answer"); a Redmi Note 9 Pro's Wi-Fi was not on five seconds after it was asked (5 Dec 2026). On a charger, where
 * the set-up had been tried, a phone never sleeps.
 *
 * Awake is not enough: Android's Wi-Fi service holds every scan request back while the phone is in deep Doze (idle
 * mode: screen off, lying still, not charging, which is also a host held at its charge limit) and runs it when Doze
 * ends (WifiServiceImpl.startScan: mInIdleMode, mScanPending). The network list then came back empty after its full
 * wait on hosts whose Wi-Fi was on already (an S20 FE, a Mi 6, 7 and 8 Dec 2026; the emulator in forced Doze: no
 * result in 10 s, one 4 s after Doze was lifted), and the scans that should join a saved network did nothing. So a
 * scan, a join and the first join tries lift deep Doze for their few seconds ([undoze]) and give it back.
 *
 * The switch and the phone's own Wi-Fi setting are one thing to an owner who has the host's screen in hand: Wi-Fi
 * switched off (or on) there, screen on, is the switch moved ([byHand]); the rule put it back within the second
 * before ("I can't turn the host's Wi-Fi off any more", 9 Dec 2026). With the screen off nobody's hand is there and
 * the rule applies at once, as before.
 */
object HostWifi {
    private const val TAG = "SimRelayHost"
    private const val AWAY_MS = 120_000L          // Bluetooth gone this long = away (walking around the house isn't)
    private const val SETUP_MS = 90_000L          // Wi-Fi kept on this long for a scan / join from the client
    private const val REMOTE_CHECK_MS = 60_000L   // switched off over the internet: back on if the room is lost

    private lateinit var app: Context
    private val main = Handler(Looper.getMainLooper())
    private val exec = Bg.single("host-wifi")
    private lateinit var near: () -> Boolean
    private lateinit var inCall: () -> Boolean
    private lateinit var paired: () -> Boolean
    private lateinit var hotspotOn: () -> Boolean
    private var changed: () -> Unit = {}

    @Volatile private var lastNear = 0L
    /** Test rig (adb only, HostService WIFI op=client): true = treat the client as nearby, false = away (at once,
     *  no 2-minute wait), null = the real Bluetooth state. */
    @Volatile var clientOverride: Boolean? = null
    @Volatile private var setupUntil = 0L
    @Volatile private var reason = HostWifiMsg.Reason.REASON_UNSPECIFIED
    @Volatile var connectedSsid = ""; private set
    private var wasAway = true      // no "you just left" at start-up
    private var wasNear = false
    private const val AWAY_ALARM = "client-away"
    private const val JOIN_ALARM = "wifi-join"
    private const val SETUP_ALARM = "wifi-setup"
    @Volatile private var saved: List<HostWifiMsg.Saved> = emptyList()
    @Volatile private var savedRead = false         // [saved] has been read once (an empty list is then a fact)
    @Volatile private var savedReadAt = 0L
    // What the rule last asked of the radio and when, and when the hotspot last changed: a change of the radio that
    // is neither is someone else's (see [byHand])
    @Volatile private var askedOn: Boolean? = null
    @Volatile private var askedAt = 0L
    @Volatile private var hotspotChangedAt = 0L
    private const val HAND_ALARM = "wifi-hand"
    private const val HAND_MS = 2_500L              // the look after a change by hand (a hotspot being started shows by then)
    private const val DOZE_ALARM = "wifi-doze"

    private val prefs by lazy { app.getSharedPreferences("hostwifi", Context.MODE_PRIVATE) }
    val useWhenAway get() = prefs.getBoolean("use_when_away", false)

    fun start(ctx: Context, near: () -> Boolean, inCall: () -> Boolean, paired: () -> Boolean, hotspotOn: () -> Boolean,
              changed: () -> Unit) {
        app = ctx.applicationContext
        this.near = near; this.inCall = inCall; this.paired = paired; this.hotspotOn = hotspotOn; this.changed = changed
        // Just started: away until the client shows up on Bluetooth (a host abroad keeps its Wi-Fi through a restart).
        lastNear = -AWAY_MS
        // Wi-Fi switched by someone else (Android bringing it back after the hotspot on phones that can't run both,
        // Wi-Fi Wake, Samsung's Auto Wi-Fi): the rule applies again at once, not at the next keep-alive
        app.registerReceiver(object : BroadcastReceiver() {
            override fun onReceive(c: Context, i: Intent) {
                refresh()
                val st = i.getIntExtra(WifiManager.EXTRA_WIFI_STATE, -1)
                if (st != WifiManager.WIFI_STATE_ENABLED && st != WifiManager.WIFI_STATE_DISABLED) return
                if (byHand(st == WifiManager.WIFI_STATE_ENABLED)) return
                evaluate("Wi-Fi changed")
            }
        }, IntentFilter(WifiManager.WIFI_STATE_CHANGED_ACTION))
        val cb = object : ConnectivityManager.NetworkCallback() {
            override fun onAvailable(n: Network) = refresh()
            override fun onLost(n: Network) = refresh()
        }
        val cm = app.getSystemService(ConnectivityManager::class.java)
        cm.registerNetworkCallback(NetworkRequest.Builder().addTransportType(NetworkCapabilities.TRANSPORT_WIFI).build(), cb)
        // The host's internet moving between Wi-Fi and mobile data: the client shows it (Uplink).
        cm.registerDefaultNetworkCallback(object : ConnectivityManager.NetworkCallback() {
            override fun onAvailable(n: Network) { main.post { changed() } }
            override fun onLost(n: Network) { main.post { changed() } }
        })
        exec.execute { saved = listSaved(); savedReadAt = SystemClock.elapsedRealtime(); savedRead = true }
        // Deep Doze taken off by a run of this app that died before it gave it back
        if (prefs.getBoolean("doze_lifted", false)) exec.execute { dozeBack("left by an earlier run") }
        evaluate("start")
    }

    /**
     * The radio went on or off and the rule had not asked for it. With the host's screen on, the rule wanting the
     * other state for the switch alone (not the hotspot, a call, a set-up) and no hotspot change around it, that was
     * its owner in Android's own settings: the switch follows, [HAND_MS] later if it still stands (a hotspot started
     * on the host's screen takes Wi-Fi down first on many phones, and is known by then). True: taken care of here.
     */
    private fun byHand(on: Boolean): Boolean {
        val now = SystemClock.elapsedRealtime()
        if (askedOn == on && now - askedAt < 10_000) return false                  // ours
        if (now - hotspotChangedAt < 15_000 || hotspotOn() || !paired() || inCall()) return false
        val want = when (reason) { HostWifiMsg.Reason.AWAY -> true; HostWifiMsg.Reason.SETTING_OFF -> false; else -> return false }
        if (want == on) return false
        if (!runCatching { app.getSystemService(PowerManager::class.java).isInteractive }.getOrDefault(false)) return false
        Log.i(TAG, "host Wi-Fi turned ${if (on) "on" else "off"} with the host's screen on: looking again in ${HAND_MS / 1000.0} s")
        WakeAlarm.set(app, HAND_ALARM, HAND_MS) {
            val still = wifiOn() == on && !hotspotOn() && !inCall() && SystemClock.elapsedRealtime() - hotspotChangedAt >= 15_000 &&
                    SystemClock.elapsedRealtime() >= setupUntil && useWhenAway != on
            if (still) {
                Log.i(TAG, "host Wi-Fi: switched ${if (on) "on" else "off"} by hand on the host, the switch follows")
                setUseWhenAway(on, remote = false)
            } else evaluate("Wi-Fi changed")
        }
        return true
    }

    // ------------------------------------------------------------------ the rule

    /** Re-check the rule (Bluetooth up/down, hotspot, call end, setting, keep-alive). Main thread. */
    fun evaluate(why: String) {
        if (!::app.isInitialized) return
        val now = SystemClock.elapsedRealtime()
        if (why.startsWith("hotspot")) hotspotChangedAt = now
        val isNear = clientOverride ?: near()
        // Near until this moment: "away" counts from when that ended. Stamped only on checks while near, it counted from
        // the last keep-alive before (minutes apart while the host sleeps): Wi-Fi came on the instant Bluetooth went,
        // 19 of 29 times, and was switched back off seconds later (audit, 1 Nov 2026).
        if (isNear || wasNear) lastNear = now
        wasNear = isNear
        val away = clientOverride == false || now - lastNear >= AWAY_MS
        if (away && !wasAway && paired()) leftHost()
        wasAway = away
        val (want, r) = when {
            !paired() -> null to HostWifiMsg.Reason.NOT_PAIRED
            inCall() -> null to HostWifiMsg.Reason.IN_CALL
            hotspotOn() -> false to HostWifiMsg.Reason.HOTSPOT
            now < setupUntil -> true to HostWifiMsg.Reason.SETUP
            useWhenAway -> true to HostWifiMsg.Reason.AWAY       // the switch: near or away (see the top of the file)
            else -> false to HostWifiMsg.Reason.SETTING_OFF
        }
        if (r != reason) { reason = r; changed() }
        if (want != null && want != wifiOn()) {
            Log.i(TAG, "host Wi-Fi -> ${if (want) "on" else "off"} ($r, $why)")
            setRadio(want)
        }
        if (want == true && r == HostWifiMsg.Reason.AWAY) kickJoin() else { WakeAlarm.cancel(app, JOIN_ALARM); kicks = 0 }
        // Bluetooth just went: look again when "away" begins.
        if (!isNear && !away) WakeAlarm.set(app, AWAY_ALARM, lastNear + AWAY_MS - now + 500) { evaluate("client away") }
        else WakeAlarm.cancel(app, AWAY_ALARM)
    }

    /**
     * Wi-Fi on but not joined: scan ourselves. With the screen off (box mode) Samsung only looks for saved networks
     * with an offloaded PNO scan, which can fail once and never retry (S20 FE, 18 Oct: on and unjoined for 9 min).
     * A finished scan makes Android's own network selection join a saved network.
     */
    private var kicks = 0
    private var saidNoneSaved = false
    private fun joinKick() {
        if (reason != HostWifiMsg.Reason.AWAY || !wifiOn() || connectedSsid.isNotEmpty()) { kicks = 0; return }
        // No saved network: nothing a scan could join (a host whose switch is on and whose owner has added none
        // scanned every 15 minutes for good, 8 Dec 2026). A network added later starts the tries again.
        if (noneSaved()) {
            if (!saidNoneSaved) Log.i(TAG, "host Wi-Fi: on, no saved network to join")
            saidNoneSaved = true; kicks = 0; return
        }
        if (savedRead && saved.isEmpty()) {
            // The list is old: one may have been saved on the host's own screen since. Read, then decide.
            exec.execute { saved = listSaved(); savedReadAt = SystemClock.elapsedRealtime(); main.post { if (!noneSaved()) joinKick() } }
            return
        }
        saidNoneSaved = false
        kicks++
        // Awake for the command and the scan it starts: Android joins a saved network when the results are in. The
        // first tries (the minute and a half after Wi-Fi came on) also lift deep Doze, where the scan would wait;
        // the later ones leave a host in a bag its Doze, and Android's own offloaded search goes on in it.
        val w = awake("join", 20_000)
        val early = kicks <= QUICK_TRIES
        exec.execute {
            val d = if (early) undoze("join") else ({})
            try { root("cmd wifi start-scan"); Thread.sleep(if (early) 6000 else 4000); refresh() } finally { d(); w() }
        }
        Log.i(TAG, "host Wi-Fi: not joined yet, scanning (try $kicks)")
        kickJoin()
    }
    private const val QUICK_TRIES = 6
    /** No network is saved, read within the last 15 minutes (the list is ours to change, but the host's own screen can too). */
    private fun noneSaved() = savedRead && saved.isEmpty() && SystemClock.elapsedRealtime() - savedReadAt < 900_000
    /** Quick tries, then every 2 min, then every 15: a host carried in a pocket has no saved network in range for
     *  hours, and each try keeps the phone awake for its scan (Android's own background search goes on meanwhile).
     *  An armed try stays as it is: re-armed by every evaluation, the 2-minute one never came while the minutely
     *  keep-alive kept pushing it back. */
    private fun kickJoin() {
        if (connectedSsid.isNotEmpty()) { kicks = 0; return }
        if (WakeAlarm.pending(JOIN_ALARM) || noneSaved()) return
        WakeAlarm.set(app, JOIN_ALARM, joinWait(kicks)) { joinKick() }
    }
    internal fun joinWait(tries: Int): Long = when { tries == 0 -> 5_000L; tries < QUICK_TRIES -> 15_000L; tries < 12 -> 120_000L; else -> 900_000L }

    /** You just left (Bluetooth gone [AWAY_MS]): a hotspot nobody uses is pointless now and would keep the host off
     *  Wi-Fi (18 Oct: any unused hotspot). Only at that moment: one turned on later while away stays. */
    private fun leftHost() {
        if (!Hotspot.isOn(app)) return
        Hotspot.freshClientCount { n ->                // unknown (query failed) counts as used
            if (n != 0 || !Hotspot.isOn(app)) return@freshClientCount
            Log.i(TAG, "client left, hotspot unused: turning it off")
            Hotspot.set(app, false) { _, _ -> }
        }
    }

    /** The user's switch. Off from the internet while the host sits on Wi-Fi: if that cuts the host off (no working
     *  mobile data), it comes back on by itself, or nobody could ever reach the host again. */
    fun setUseWhenAway(on: Boolean, remote: Boolean) {
        prefs.edit().putBoolean("use_when_away", on).apply()
        Log.i(TAG, "host Wi-Fi: use when away = $on${if (remote) " (over the internet)" else ""}")
        evaluate("setting")
        changed()
        if (!on && remote) main.postDelayed({
            if (!useWhenAway && !RemoteLink.online && !near()) {
                Log.w(TAG, "host Wi-Fi: no internet without Wi-Fi after the remote switch-off: turning it back on")
                setUseWhenAway(true, remote = false)
            }
        }, REMOTE_CHECK_MS)
    }

    /** For the rig's status line: what the default network is. */
    fun uplinkKind(): String {
        val cm = app.getSystemService(ConnectivityManager::class.java)
        val c = cm.activeNetwork?.let { cm.getNetworkCapabilities(it) } ?: return "none"
        return when { c.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) -> "wifi"; c.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) -> "mobile"; else -> "other" }
    }

    fun status(): HostWifiMsg = HostWifiMsg.newBuilder()
        .setUseWhenAway(useWhenAway).setOn(wifiOn()).setConnectedSsid(connectedSsid)
        .addAllSaved(saved).setReason(reason).build()

    private fun wifiOn() = app.getSystemService(WifiManager::class.java).isWifiEnabled

    @Suppress("DEPRECATION")
    private fun setRadio(on: Boolean) {
        askedOn = on; askedAt = SystemClock.elapsedRealtime()
        val ok = runCatching { app.getSystemService(WifiManager::class.java).setWifiEnabled(on) }.getOrDefault(false)
        if (!ok) exec.execute { root("cmd wifi set-wifi-enabled ${if (on) "enabled" else "disabled"}") }
    }

    private fun refresh() = exec.execute {
        val ssid = if (wifiOn()) joinedSsid().orEmpty() else ""
        if (ssid != connectedSsid) {
            connectedSsid = ssid
            Log.i(TAG, "host Wi-Fi: ${if (ssid.isEmpty()) "not connected" else "connected to a saved network"}")
        }
        main.post { changed() }
    }

    // ------------------------------------------------------------------ client requests (Bluetooth only)

    /** Networks around the host, for the client's "Add network" list. Turns Wi-Fi on for a moment if needed. */
    fun scan(done: (WifiScanResult?, String?) -> Unit) {
        if (hotspotOn()) return done(null, "turn the hotspot off first")
        if (inCall()) return done(null, "after the call")
        val w = awake("scan", 60_000)
        val t0 = SystemClock.elapsedRealtime()
        holdForSetup()
        exec.execute {
            if (!awaitRadio()) { main.post { done(null, "Wi-Fi didn't turn on"); w() }; return@execute }
            val d = undoze("scan")
            root("cmd wifi start-scan")
            var list = scanResults()
            // Results come when the whole scan is over: a little longer for a phone that has none yet
            for (i in 1..16) { if (list.isNotEmpty() && i > 3) break; Thread.sleep(500); list = scanResults() }
            if (list.isEmpty()) failed("scan_empty", t0)
            d()
            val savedNames = saved.map { it.ssid }.toSet()
            val nets = list.filter { it.ssid.isNotEmpty() && !it.enterprise }
                .groupBy { it.ssid }.map { (_, g) -> g.maxBy { it.rssi } }.sortedByDescending { it.rssi }.take(30)
                .map { WifiScanResult.Network.newBuilder().setSsid(it.ssid).setSecure(it.secure).setLevel(level(it.rssi))
                    .setSaved(it.ssid in savedNames).build() }
            Log.i(TAG, "host Wi-Fi scan: ${nets.size} networks in ${SystemClock.elapsedRealtime() - t0} ms")
            main.post { done(WifiScanResult.newBuilder().addAllNetworks(nets).build(), null); w() }
        }
    }

    /** Save a network and join it to prove the password; forgotten again if that fails. */
    fun add(ssid: String, passphrase: String, done: (WifiAddResult) -> Unit) {
        fun result(ok: Boolean, p: WifiAddResult.Problem) = WifiAddResult.newBuilder().setSsid(ssid).setOk(ok).setProblem(p).build()
        if (ssid.isEmpty() || ssid.toByteArray().size > 32 || (passphrase.isNotEmpty() && passphrase.length !in 8..63))
            return done(result(false, WifiAddResult.Problem.BAD_INPUT))
        if (hotspotOn()) return done(result(false, WifiAddResult.Problem.HOTSPOT_ON))
        val w = awake("add", 90_000)
        holdForSetup()
        exec.execute {
            var d = {}
            val r = runCatching {
                if (!awaitRadio()) return@runCatching result(false, WifiAddResult.Problem.JOIN_FAILED)
                d = undoze("add")
                var seen = scanResults().firstOrNull { it.ssid == ssid }
                if (seen == null) { root("cmd wifi start-scan"); for (i in 1..10) { Thread.sleep(500); seen = scanResults().firstOrNull { it.ssid == ssid }; if (seen != null) break } }
                // Not in the scan: still try (a stuck scanner was seen on the Redmi, 18 Oct; or a hidden network).
                val sec = when {
                    seen == null -> if (passphrase.isEmpty()) "open" else "wpa2"
                    !seen.secure -> "open"
                    seen.sae && !seen.psk -> "wpa3"
                    else -> "wpa2"
                }
                if (sec != "open" && passphrase.isEmpty()) return@runCatching result(false, WifiAddResult.Problem.BAD_INPUT)
                root("cmd wifi connect-network ${Root.q(ssid)} $sec" + if (sec == "open") "" else " ${Root.q(passphrase)}")
                var joined = false
                for (i in 1..40) {          // up to 20 s: association + DHCP
                    Thread.sleep(500)
                    if (joinedSsid() == ssid) { joined = true; break }
                }
                if (!joined) listSaved().filter { it.ssid == ssid }.forEach { root("cmd wifi forget-network ${it.id}") }
                result(joined, when { joined -> WifiAddResult.Problem.NONE; seen == null -> WifiAddResult.Problem.NOT_FOUND
                                      else -> WifiAddResult.Problem.JOIN_FAILED })
            }.getOrElse { Log.w(TAG, "host Wi-Fi add failed: $it"); result(false, WifiAddResult.Problem.JOIN_FAILED) }
            d()
            saved = listSaved(); savedReadAt = SystemClock.elapsedRealtime(); savedRead = true
            Log.i(TAG, "host Wi-Fi add: ok=${r.ok} ${r.problem}")
            main.post {
                // A network added from the phone's app is a network to use: the switch goes on with it (owners saved
                // a network and waited for the host to join it, the switch still off)
                if (r.ok && !useWhenAway) {
                    prefs.edit().putBoolean("use_when_away", true).apply()
                    Log.i(TAG, "host Wi-Fi: switched on with the network just added")
                }
                done(r); release(); w()
            }
        }
    }

    fun forget(id: Int, done: () -> Unit) {
        val w = awake("forget", 30_000)
        exec.execute {
            root("cmd wifi forget-network $id")
            saved = listSaved(); savedReadAt = SystemClock.elapsedRealtime(); savedRead = true
            Log.i(TAG, "host Wi-Fi: forgot network $id")
            main.post { changed(); done(); w() }
        }
    }

    /**
     * The phone kept awake until the returned function is called, [maxMs] at the longest (a job that dies on the way
     * must not keep it awake for good). Taken on the caller's thread, before the job is handed to another one.
     */
    private fun awake(what: String, maxMs: Long): () -> Unit {
        val l = runCatching {
            app.getSystemService(PowerManager::class.java).newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "tosbisim:wifi-$what")
                .apply { setReferenceCounted(false); acquire(maxMs) }
        }.getOrNull()
        return { runCatching { if (l?.isHeld == true) l.release() } }
    }

    /**
     * Deep Doze off for a Wi-Fi job, until the returned function is called (see the top of the file). Nothing is done
     * on a phone that is not in it. Counted: jobs overlap (a scan, then the join of the network picked from it). Given
     * back by an alarm after 90 s whatever happens, and at the next start if this process dies first: a phone left
     * with Doze off would drain in its drawer. Background thread (root commands).
     */
    private var dozeHolds = 0
    private fun undoze(what: String): () -> Unit {
        val pm = app.getSystemService(PowerManager::class.java)
        synchronized(this) {
            if (dozeHolds == 0) {
                if (!runCatching { pm.isDeviceIdleMode }.getOrDefault(false)) return {}
                prefs.edit().putBoolean("doze_lifted", true).commit()
                val r = Root.sh("cmd deviceidle disable deep", 10_000)
                // Wi-Fi hears of it by a broadcast: a moment for that, or the scan asked next is held back as well
                for (i in 1..10) { if (!runCatching { pm.isDeviceIdleMode }.getOrDefault(false)) break; Thread.sleep(100) }
                Thread.sleep(300)
                Log.i(TAG, "host Wi-Fi: the phone was in deep Doze (scans wait there), lifted for the $what (${if (r.ok) "ok" else "failed: ${r.out.take(80)}"})")
                main.post { WakeAlarm.set(app, DOZE_ALARM, 90_000) { exec.execute { dozeBack("after 90 s") } } }
            }
            dozeHolds++
        }
        var given = false
        return {
            val last = synchronized(this) { if (given) false else { given = true; --dozeHolds <= 0 } }
            if (last) dozeBack("the $what is over")
        }
    }
    private fun dozeBack(why: String) {
        synchronized(this) {
            dozeHolds = 0
            if (!prefs.getBoolean("doze_lifted", false)) return
            val r = Root.sh("cmd deviceidle enable deep", 10_000)
            if (r.ok) prefs.edit().putBoolean("doze_lifted", false).commit()
            Log.i(TAG, "host Wi-Fi: deep Doze given back ($why${if (r.ok) "" else ", failed: ${r.out.take(80)}"})")
        }
        main.post { WakeAlarm.cancel(app, DOZE_ALARM) }
    }

    /** A set-up step that did not work, with what the phone says about its Wi-Fi: in the log and as a report. */
    private fun failed(what: String, since: Long) {
        val state = runCatching { app.getSystemService(WifiManager::class.java).wifiState }.getOrDefault(-1)
        val ms = SystemClock.elapsedRealtime() - since
        val pm = app.getSystemService(PowerManager::class.java)
        val awakeNow = runCatching { pm.isInteractive }.getOrDefault(false)
        val doze = runCatching { pm.isDeviceIdleMode }.getOrDefault(false)
        Log.w(TAG, "host Wi-Fi set-up: $what after $ms ms (Wi-Fi state $state, rule $reason, screen ${if (awakeNow) "on" else "off"}, " +
                "${if (doze) "in deep Doze" else "not in Doze"})")
        Diag.event("host_wifi_failed", org.json.JSONObject().put("what", what).put("ms", ms).put("wifi_state", state)
            .put("rule", reason.name).put("screen_on", awakeNow).put("doze", doze).put("doze_lifted", prefs.getBoolean("doze_lifted", false)))
    }

    /** Wi-Fi on for a scan or a join; kept for [SETUP_MS] after a scan so picking a network doesn't restart the radio. */
    private fun holdForSetup() {
        setupUntil = SystemClock.elapsedRealtime() + SETUP_MS
        // An alarm, not a main-thread timer: on a sleeping host that one ran minutes late and Wi-Fi stayed on (8 min
        // for the 90 s on a Redmi Note 8, 4 Dec 2026)
        WakeAlarm.set(app, SETUP_ALARM, SETUP_MS + 500) { evaluate("setup over") }
        evaluate("setup")
    }
    private fun release() { setupUntil = 0; WakeAlarm.cancel(app, SETUP_ALARM); evaluate("setup done") }

    /** Wi-Fi on for the set-up, up to 10 s. Called with the phone kept awake. */
    private fun awaitRadio(): Boolean {
        val t0 = SystemClock.elapsedRealtime()
        val wm = app.getSystemService(WifiManager::class.java)
        for (i in 1..40) {
            if (wifiOn()) { Thread.sleep(1500); return true }                                   // settle before scanning
            // The app's switch was taken and nothing is happening (not even "turning on" after 2.5 s): the root command,
            // where the rule wants Wi-Fi on (not in a call, not with the hotspot)
            if (i == 10 && reason == HostWifiMsg.Reason.SETUP && wm.wifiState == WifiManager.WIFI_STATE_DISABLED) {
                Log.w(TAG, "host Wi-Fi: still off 2.5 s after the app's switch: the root command")
                root("cmd wifi set-wifi-enabled enabled")
            }
            Thread.sleep(250)
        }
        if (wifiOn()) return true
        failed("radio", t0)
        return false
    }

    // ------------------------------------------------------------------ cmd wifi parsing

    private data class Seen(val ssid: String, val rssi: Int, val flags: String) {
        val psk get() = "PSK" in flags
        val sae get() = "SAE" in flags
        val enterprise get() = "EAP" in flags
        val secure get() = psk || sae || "WEP" in flags || "WPA" in flags || "RSN" in flags
    }

    //   BSSID  Frequency  RSSI  Age(sec)  SSID (may contain spaces, empty when hidden)  [flags]
    //   Samsung adds per-antenna RSSI: "-78(0:-80/1:-83)" (S20 FE, 18 Oct)
    private val scanLine = Regex("^\\s*([0-9a-f:]{17})\\s+(\\d+)\\s+(-?\\d+)\\S*\\s+(\\S+)\\s+(.*?)\\s*(\\[.*)$")

    private fun scanResults(): List<Seen> = root("cmd wifi list-scan-results").lines().mapNotNull { l ->
        scanLine.find(l)?.groupValues?.let { g -> Seen(g[5], g[3].toIntOrNull() ?: -100, g[6]) }
    }

    //   Network Id  SSID  Security type   (Samsung lists one id once per security type)
    private val netLine = Regex("^\\s*(\\d+)\\s+(.*?)\\s+(\\S+)$")

    private fun listSaved(): List<HostWifiMsg.Saved> = root("cmd wifi list-networks").lines().drop(1).mapNotNull { l ->
        netLine.find(l)?.groupValues?.let { g -> HostWifiMsg.Saved.newBuilder().setId(g[1].toInt()).setSsid(g[2]).build() }
    }.distinctBy { it.id }

    private fun level(rssi: Int) = when { rssi >= -55 -> 4; rssi >= -66 -> 3; rssi >= -77 -> 2; rssi >= -88 -> 1; else -> 0 }

    /** One root shell command's output (names and passwords go in through Root.q). */
    private fun root(cmd: String): String = Root.sh(cmd).out

    /** The network the station is joined to (cmd wifi status), null if none. */
    private fun joinedSsid(): String? = Regex("Wifi is connected to \"(.*)\"").find(root("cmd wifi status"))?.groupValues?.get(1)
}
