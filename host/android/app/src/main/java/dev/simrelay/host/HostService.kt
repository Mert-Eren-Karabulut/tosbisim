// SIM Relay host. Copyright (C) 2026 SIM Relay authors. GPL-3.0-or-later.
package dev.simrelay.host

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.media.AudioManager
import android.os.IBinder
import android.provider.Settings
import android.util.Log

/** Long-lived foreground service: owns the daemon connection and the BLE relay. */
class HostService : Service() {
    companion object {
        private const val TAG = "SimRelayHost"
        @Volatile var running = false; private set

        /**
         * Start the host if it isn't running: from every way the system can wake this app (a call, an SMS, the
         * daemon's start-up broadcast). Once Android stops restarting a crashed service, nothing else brought it
         * back (audit, 19 Oct). Never throws.
         */
        fun ensure(ctx: Context) {
            if (running || !Compat.isHostInstalled(ctx) || Retire.givenBack(ctx)) return
            runCatching { ctx.startForegroundService(Intent(ctx, HostService::class.java)) }
                .onFailure { Log.w(TAG, "host start: $it") }
        }

        /** Silence policy: system, ring and notification volumes at minimum. Here, not in service.sh: on Android 11
         *  `cmd media_session volume` calls ActivityThread.systemMain() inside system_server, which then crashes on its
         *  next service bind (soft reboot ~25 s after every boot; Redmi Note 8 Pro, 18 Oct).
         *  Ring volume 0 moves the ringer from silent to vibrate, which turns Do Not Disturb off: total silence is put
         *  back afterwards (service.sh gives us DND access). Also Retire's roll-back after a failed removal. */
        fun silence(ctx: Context) {
            if (Retire.running) return
            val am = ctx.getSystemService(AudioManager::class.java) ?: return
            Retire.snapshotVolumes(ctx, am)                    // once: what "Stop using as host" gives back
            for (s in intArrayOf(AudioManager.STREAM_SYSTEM, AudioManager.STREAM_RING, AudioManager.STREAM_NOTIFICATION)) {
                runCatching { am.setStreamVolume(s, am.getStreamMinVolume(s), 0) }.onFailure { Log.w(TAG, "volume $s: $it") }
            }
            val nm = ctx.getSystemService(NotificationManager::class.java)
            runCatching { if (nm.isNotificationPolicyAccessGranted) nm.setInterruptionFilter(NotificationManager.INTERRUPTION_FILTER_NONE) }
            Log.i(TAG, "streams silenced; zen_mode=${Settings.Global.getInt(ctx.contentResolver, "zen_mode", -1)}")
            quietVibration(ctx)
        }

        /**
         * No vibration either: a host buzzed in its drawer each time the far end answered or hung up (a Poco X3 NFC
         * on an Android 17 ROM, 7 Dec 2026; ring and notification vibration were off already, total silence too).
         * That buzz is the phone software's own "vibrate when the call connects / ends", asked of the vibrator
         * directly, which neither Do Not Disturb nor the ringer mode stops. Android 13 and later have one switch
         * over every vibration ("Use vibration & haptics", system setting vibrate_on): off. The ROMs' own switches for
         * those two buzzes go off too where the phone has them (they are the only way before Android 13). What each
         * was is recorded once ([Retire.snapshotSystem]).
         */
        private val CALL_BUZZ_KEYS = listOf("vibrate_on_connect", "vibrate_on_callwaiting", "vibrate_on_disconnect", "incall_feedback_vibrate")
        fun quietVibration(ctx: Context) {
            val r = ctx.contentResolver
            val changed = ArrayList<String>()
            fun off(key: String, evenIfUnset: Boolean) {
                val cur = runCatching { Settings.System.getString(r, key) }.getOrNull()
                if (cur == "0" || (cur == null && !evenIfUnset)) return
                Retire.snapshotSystem(ctx, key, cur)
                val ok = runCatching { Settings.System.putString(r, key, "0") }.getOrDefault(false)
                if (!ok) Bg.single("quiet").execute { Root.sh("settings put system $key 0", 10_000) }
                changed += key
            }
            if (android.os.Build.VERSION.SDK_INT >= 33) off("vibrate_on", evenIfUnset = true)
            CALL_BUZZ_KEYS.forEach { off(it, evenIfUnset = false) }
            if (changed.isNotEmpty()) Log.i(TAG, "vibration off: ${changed.joinToString()}")
        }
    }

    override fun onBind(intent: Intent?): IBinder? = null
    override fun onDestroy() { running = false; super.onDestroy() }

    override fun onCreate() {
        super.onCreate()
        // Android 12+ refuses a background foreground-service start without an exemption (an OEM battery manager
        // that dropped ours): stop cleanly and let the module's watchdog start us as root, rather than crash-loop.
        try { startForeground(1, notification()) } catch (e: Exception) {
            Log.e(TAG, "startForeground refused: $e")
            Diag.event("host_start_refused", org.json.JSONObject().put("what", e.javaClass.simpleName), withLog = false)
            stopSelf(); return
        }
        if (!Compat.isHostInstalled(this)) {      // plain app install (before root): compatibility check only
            Log.i(TAG, "not installed as the host yet; service stays off")
            stopSelf(); return
        }
        if (Retire.givenBack(this)) {             // the removal ran: no host any more, until the app is gone
            Log.i(TAG, "given back to its owner (${Retire.givenBackState(this)}); service stays off")
            stopSelf(); return
        }
        Log.i(TAG, "build ${BuildConfigInfo.version(this)} signed by ${Compat.signer(this).take(16)}")
        Log.i(TAG, "host service up; silence: zen_mode=${Settings.Global.getInt(contentResolver, "zen_mode", -1)} " +
                "(2 = total silence)")
        silence(this)
        running = true
        Diag.milestone("host_running", org.json.JSONObject().apply { Compat.bleCaps(this@HostService)?.let { put("ble", it) } })
        Onboarding.hostRunning(this)
        Daemon.start(this)
        Relay.start(this)
        RootSms.set(this, "allow", "host start")
        android.os.Handler(mainLooper).postDelayed({ Onboarding.selfHeal(this) }, 30_000)   // after service.sh's own pass
        welcomeOnce()
    }

    /**
     * The first start after the Magisk install (a restart): the person who just installed it sees the home screen and
     * no sign of TosbiSim. Open the host's own screen once, at the "pair your iPhone" step (20 Oct 2026 rehearsal).
     */
    private fun welcomeOnce() {
        val p = getSharedPreferences("onboarding", MODE_PRIVATE)
        if (p.getBoolean("welcomed", false)) return
        p.edit().putBoolean("welcomed", true).apply()
        if (Relay.pairedClient() != null) return
        android.os.Handler(mainLooper).postDelayed({
            runCatching { startActivity(Intent(this, SetupActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) }
                .onFailure { Log.w(TAG, "welcome screen: $it") }
        }, 8_000)
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            "STATUS" -> {
                Daemon.status()
                val h = Hotspot.info(this)
                Log.i(TAG, "hotspot: supported=${h.supported} on=${h.on} band=${h.band} sec=${h.security} hidden=${h.hidden} " +
                        "max=${h.maxClients} autoOff=${h.autoOff}/${h.autoOffMinutes}min clients=${h.clientsCount} " +
                        "caps bands=${h.capabilities.bandsList} sec=${h.capabilities.securitiesList}")
                Log.i(TAG, "bluetooth: advertising status ${Relay.advertisingStatus()} (0 = works), client connected ${Relay.clientConnected()}")
            }
            "PAIR" -> Relay.openPairing()          // adb: re-pair a (new) client within 5 min
            "BOX" -> {                                              // adb debug: --ez on true|false
                Log.i(TAG, "box mode ${if (intent.getBooleanExtra("on", false)) "on" else "off"} asked by a command on the host itself")
                Box.set(intent.getBooleanExtra("on", false))
            }
            // adb debug: --ez on true|false, exactly what a SetHotspot from the iPhone does
            "REPORT" -> Api.sendCompatReport(this) { ok, d -> Log.i(TAG, "REPORT -> ok=$ok $d") }   // adb debug: same as the button
            // adb debug, the host's own Wi-Fi: -a WIFI --es op scan|add|forget|away [--es ssid S --es pass P | --ei id N | --ez on B]
            "WIFI" -> when (intent.getStringExtra("op")) {
                "scan" -> HostWifi.scan { r, why -> Log.i(TAG, "WIFI scan -> ${r?.networksList?.map { "${it.level}${if (it.secure) "*" else ""}${if (it.saved) "S" else ""}" } ?: why}") }
                "add" -> HostWifi.add(intent.getStringExtra("ssid").orEmpty(), intent.getStringExtra("pass").orEmpty()) { r -> Log.i(TAG, "WIFI add -> ok=${r.ok} ${r.problem}") }
                "forget" -> HostWifi.forget(intent.getIntExtra("id", -1)) { Log.i(TAG, "WIFI forget done") }
                "away" -> HostWifi.setUseWhenAway(intent.getBooleanExtra("on", false), remote = false)
                // test rig: --es state away|near|real
                "client" -> { HostWifi.clientOverride = when (intent.getStringExtra("state")) { "away" -> false; "near" -> true; else -> null }
                              HostWifi.evaluate("rig: client ${intent.getStringExtra("state")}") }
                else -> Log.i(TAG, "WIFI status: ${HostWifi.status().let { "on=${it.on} reason=${it.reason} away=${it.useWhenAway} saved=${it.savedCount} connected=${it.connectedSsid.isNotEmpty()}" }} " +
                    "hotspot=${Hotspot.isOn(this)} uplink=${HostWifi.uplinkKind()} override=${HostWifi.clientOverride}")
            }
            "HOTSPOT" -> { HotspotPause.userSwitched(intent.getBooleanExtra("on", false))
                Hotspot.set(this, intent.getBooleanExtra("on", false)) { ok, d -> Log.i(TAG, "HOTSPOT -> ok=$ok $d") } }
            // adb test of the call pause without a relayed call (emulators have no call audio): --es offered yes|no|real
            // (this process only) and/or --es call start|end (what CallRegistry reports for a relayed call)
            "PAUSE_TEST" -> {
                when (intent.getStringExtra("offered")) { "yes" -> Hotspot.testOffered = true; "no" -> Hotspot.testOffered = false; "real" -> Hotspot.testOffered = null }
                when (intent.getStringExtra("call")) { "start" -> HotspotPause.calls(true, true); "end" -> HotspotPause.calls(false, false) }
                Log.i(TAG, "PAUSE_TEST: offered=${Hotspot.callPauseOffered(this)} setting=${HotspotPause.setting} paused=${HotspotPause.paused} hotspot=${Hotspot.isOn(this)}")
                Relay.voiceChanged()
            }
            // adb debug: build the automatic profile even if a shipped one exists, and log it
            // adb debug: one raw daemon command, e.g. -a DAEMON --es cmd "TUNE 2 1 240"; the answer goes to the log
            "DAEMON" -> intent.getStringExtra("cmd")?.let { c -> Daemon.query(c) { r -> Log.i(TAG, "DAEMON $c -> $r") } }
            // adb debug: set the remote-mode key (hex) without the iPhone, or turn remote mode off (no extra)
            "REMOTE" -> RemoteLink.configure(intent.hasExtra("key"),
                intent.getStringExtra("key")?.chunked(2)?.map { it.toInt(16).toByte() }?.toByteArray())
            "AUTOPROFILE" -> Daemon.tryAutoProfile { p -> Log.i(TAG, "AUTOPROFILE -> ${p?.json?.toString() ?: "none"}") }
            // adb debug (root only): turn a SIM's PIN lock on/off. --ei slot N --es pin PIN --ez on true|false
            "SIM_LOCK" -> Sims.setLockEnabled(this, intent.getIntExtra("slot", -1), intent.getStringExtra("pin").orEmpty(),
                                              intent.getBooleanExtra("on", false))
            // adb debug: what a call's numbers would say about the Bluetooth radio now (mode in use, scans, the chip's record)
            "LINK_RADIO" -> Thread {
                val l = LinkRadio.look()
                Log.i(TAG, "LINK_RADIO: in use ${LinkRadio.inUse}, log [${LinkRadio.history()}], scans [${l.scans}], hci [${l.hci}], link [${l.link}]")
            }.start()
            // adb debug (root only), until the app restarts: --ez small true treats this host's link as one of small
            // radio packets (its Bluetooth call audio is then lean); --ez always true makes every Bluetooth audio channel
            // lean, to hear what lean sounds like on any host. Without extras: what holds now.
            "AUDIO_LEAN" -> {
                if (intent.hasExtra("small")) LinkRadio.smallForced = intent.getBooleanExtra("small", false)
                if (intent.hasExtra("always")) LeanAudio.always = intent.getBooleanExtra("always", false)
                if (intent.hasExtra("pairs")) LinkRadio.pairsForced = intent.getBooleanExtra("pairs", false)
                if (intent.hasExtra("pack")) LinkRadio.packForced = intent.getIntExtra("pack", 0).takeIf { it in 1..6 }
                if (intent.hasExtra("slow")) BleLink.slowForced = intent.getBooleanExtra("slow", false)
                Log.i(TAG, "AUDIO_LEAN: small packets ${LinkRadio.smallText()}, lean on every host ${LeanAudio.always}, pairs ${LinkRadio.pairs}, frames a write ${LinkRadio.pack}, calls on the idle interval ${BleLink.slowForced}")
            }
            // adb debug: what a pairing that brought no Hello would report now (its steps, the chip's record), into the log
            "PAIR_LOOK" -> PairWatch.debug()
            // adb debug (root only): replace the client role of each subscribed phone, as the host does for a new link
            // that Android did not announce ([BleLink.debugReplaceRoles])
            "LINK_TEST" -> Relay.debugReplaceRoles()
            // adb debug (root only): push a made-up call or text to the iPhone whatever the link. --es kind call|sms
            "PUSH_TEST" -> Push.test(intent.getStringExtra("kind") ?: "sms")
            // adb debug (root only): what the phone would be told of the calls now, and an action as the phone would
            // ask it (no client needed): --es what list|answer|hold|unhold|hangup|merge [--es call <start of its id>].
            // The log gets "calls now: ..." before and 600 ms after.
            "CALL_ACTION" -> CallRegistry.debug(intent.getStringExtra("what") ?: "list", intent.getStringExtra("call").orEmpty())
            // Debug (root only: this service is not exported): relay a synthetic SMS through the normal path.
            "INJECT_SMS" -> injectSms(intent.getStringExtra("from") ?: "+905550000000",
                                      intent.getStringExtra("body") ?: "Test")
            // adb debug (root only): send a text as the phone would (no client needed), e.g. to a short code:
            // --es to 12345 [--es body Test] [--ei slot 0]. The result is the log's "SMS <id> sent=..." line.
            "SEND_SMS" -> intent.getStringExtra("to")?.let { to ->
                SmsSender.send(this, dev.simrelay.protocol.v1.SmsSend.newBuilder().setClientMsgId("adb-" + System.currentTimeMillis())
                    .setTo(to).setBody(intent.getStringExtra("body") ?: "Test").setSlot(intent.getIntExtra("slot", -1)).build())
            }
            // adb debug: what SetAirplaneMode(off) from the phone app does
            "AIRPLANE_OFF" -> Thread { Log.i(TAG, "AIRPLANE_OFF -> ${Airplane.off(this)}") }.start()
            // adb debug (root only): Android's short-code question back on (--es answer ask) or answered (allow)
            "SHORT_CODES" -> RootSms.set(this, intent.getStringExtra("answer") ?: "allow", "adb")
        }
        return START_STICKY
    }

    private fun injectSms(from: String, body: String) {
        val msg = dev.simrelay.protocol.v1.SmsReceived.newBuilder()
            .setId(java.util.UUID.randomUUID().toString()).setFromRaw(from).setFromE164(from)
            .setBody(body).setReceivedMs(System.currentTimeMillis()).setSlot(1).build()
        SmsStore.add(this, msg)
        Log.i(TAG, "INJECTED test SMS ${msg.id.take(8)} (${body.length} chars)")
        Relay.smsReceived(msg)
    }

    private fun smallIcon(): android.graphics.drawable.Icon = runCatching {
        val d = getDrawable(R.drawable.ic_stat_host)!!
        val px = (24 * resources.displayMetrics.density).toInt().coerceIn(24, 192)
        val b = android.graphics.Bitmap.createBitmap(px, px, android.graphics.Bitmap.Config.ARGB_8888)
        d.setBounds(0, 0, px, px); d.draw(android.graphics.Canvas(b))
        android.graphics.drawable.Icon.createWithBitmap(b)
    }.getOrElse { android.graphics.drawable.Icon.createWithResource(this, R.drawable.ic_stat_host) }

    private fun notification(): Notification {
        val nm = getSystemService(NotificationManager::class.java)
        nm.createNotificationChannel(NotificationChannel("host", getString(R.string.notif_channel), NotificationManager.IMPORTANCE_MIN))
        return Notification.Builder(this, "host")
            .setContentTitle(getString(R.string.app_name))
            .setContentText(getString(R.string.notif_text))
            // As a picture, not as a resource of our package: the system's own app draws the icon, and where it cannot
            // open our package's files it cannot make one from a resource, and a notification without an icon ends
            // the app at once, again at each start. A OnePlus 8 Pro on KernelSU (which hides a module's files from
            // other apps) did that with Android's stat_sys_phone_call and still did with our own drawable
            // (25 and 30 Nov 2026): the resource was never the fault, reading it from outside was.
            .setSmallIcon(smallIcon())
            // Tapping it opens setup and status (after the module's restart this is how people find the next step)
            .setContentIntent(android.app.PendingIntent.getActivity(this, 0, Intent(this, SetupActivity::class.java),
                android.app.PendingIntent.FLAG_IMMUTABLE or android.app.PendingIntent.FLAG_UPDATE_CURRENT))
            .build()
    }
}

class BootReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action == Intent.ACTION_BOOT_COMPLETED)
            context.startForegroundService(Intent(context, HostService::class.java))
    }
}
