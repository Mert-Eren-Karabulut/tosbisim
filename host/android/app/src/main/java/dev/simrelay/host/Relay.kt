// SIM Relay host. Copyright (C) 2026 SIM Relay authors. GPL-3.0-or-later.
package dev.simrelay.host

import android.annotation.SuppressLint
import android.bluetooth.BluetoothDevice
import android.content.Context
import android.os.BatteryManager
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.telephony.TelephonyManager
import android.util.Log
import dev.simrelay.protocol.v1.CallEvent
import dev.simrelay.protocol.v1.Envelope
import dev.simrelay.protocol.v1.Error
import dev.simrelay.protocol.v1.Hello
import dev.simrelay.protocol.v1.Unpair
import dev.simrelay.protocol.v1.HostStatus
import dev.simrelay.protocol.v1.Sim
import dev.simrelay.protocol.v1.Uplink
import dev.simrelay.protocol.v1.KeepAlive
import dev.simrelay.protocol.v1.Remote
import dev.simrelay.protocol.v1.SmsReceived
import dev.simrelay.protocol.v1.SmsSendResult
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger

/** One client connection: a Bluetooth link, or the remote (internet) room. */
sealed class Peer(val id: String) {
    abstract fun send(bytes: ByteArray)
    abstract fun drop()
    class Ble(val device: BluetoothDevice, private val ble: BleLink) : Peer(device.address) {
        override fun send(bytes: ByteArray) = ble.send(device, bytes)
        override fun drop() = ble.disconnect(device)
    }
    object Internet : Peer("remote") {
        override fun send(bytes: ByteArray) { RemoteLink.send(bytes) }
        override fun drop() {}
    }
}

/**
 * Protocol v1 session (protocol/README.md) on top of BleLink, and of RemoteLink in remote mode (Bluetooth wins
 * when both are up; pairing and the remote key only ever happen over Bluetooth).
 * Pairing: the first client to say Hello inside the pairing window has its install_id pinned; after
 * that only that install_id is served. The window is open for 10 min after the host starts while no
 * client is pinned, or for 5 min after `am start-foreground-service ... -a PAIR` (re-pairing).
 */
object Relay {
    private const val TAG = "SimRelayHost"
    private const val PROTOCOL_VERSION = 1
    private const val KEEPALIVE_MS = 60_000L
    private const val FIRST_PAIRING_WINDOW_MS = 10 * 60_000L
    private const val PAIRING_WINDOW_MS = 5 * 60_000L
    /** A paired phone's link that is up this long without a Hello is silent (a Hello normally comes within a second or two). */
    private const val SILENT_MS = 5000L

    private lateinit var app: Context
    private lateinit var ble: BleLink
    private var audio: AudioBridge? = null
    private val main = Handler(Looper.getMainLooper())
    private val seq = AtomicInteger()
    private val trusted = ConcurrentHashMap.newKeySet<String>()   // peer ids that passed Hello
    private val rejected = ConcurrentHashMap.newKeySet<String>()  // links told NOT_PAIRED since they connected
    private val droppedOnce = ConcurrentHashMap.newKeySet<String>()   // links dropped for a missing Hello since their phone's last one
    private val toldChanged = ConcurrentHashMap.newKeySet<String>()   // silent links told "our services changed", per connection
    private val silentSteps = ConcurrentHashMap<String, Pair<String, Int>>()   // a silent link's last step, and on which link it was taken
    private val linkNo = ConcurrentHashMap<String, Int>()             // a phone's links, counted as they come up
    private val seenAt = ConcurrentHashMap<String, Long>()            // when a link came up, or this app first saw it (elapsedRealtime)
    @Volatile private var pairingUntil = 0L
    private var kaN = 0
    private var lastHotspotOn = false
    private var lastHotspotRadio = false
    private val pairExec = Bg.single("pairing")

    private var relayStarted = false

    /** Once per process: a second start (the service recreated in a live process) would build a second GATT server,
     *  advertising set and audio bridge. */
    fun start(ctx: Context) {
        if (relayStarted) return
        relayStarted = true
        app = ctx.applicationContext
        CallRegistry.init(app)
        VoiceGate.init(app)
        Api.refreshSupportTable(app)          // newest phone tiers from api.tosbisim.com (bundled copy as fallback)
        if (pinned() == null) openPairing(FIRST_PAIRING_WINDOW_MS)
        ble = BleLink(app, ::onFrame, ::onLink, ::pairable)
        ble.onServiceReady = { askForHello() }
        // The paired phone's link is new: it says Hello by itself within a second or two. Still silent after
        // [SILENT_MS], the silent link's steps start now, not at the next keep-alive up to a minute later.
        ble.onConnected = { d ->
            // A link that has just come up has said nothing yet, whatever an earlier link of this phone did: one whose
            // end never reached us must not pass for it
            if (trusted.remove(d.address)) Log.i(TAG, "link ${d.address} is new: its phone has to say Hello again")
            if (d.address == app.getSharedPreferences("relay", Context.MODE_PRIVATE).getString("client_mac", null)) {
                seenAt[d.address] = SystemClock.elapsedRealtime()
                linkNo.merge(d.address, 1, Int::plus)
                toldChanged.remove(d.address)                // a new connection (one that ended with Bluetooth off told nobody)
                WakeAlarm.set(app, "hello-wait", SILENT_MS) { silentLink()?.let { helpSilent(it) } }
            }
        }
        ble.start()
        val adapter = (app.getSystemService(android.content.Context.BLUETOOTH_SERVICE) as android.bluetooth.BluetoothManager).adapter
        audio = AudioBridge(adapter, ble).also { it.start() }
        Push.start(app)
        RemoteLink.start(app, { bytes -> main.post { runCatching { onPeerFrame(Peer.Internet, bytes) }.onFailure { Log.e(TAG, "remote frame failed: $it") } } }) { present, wasThere ->
            main.post {
                // A room blip mid-call doesn't touch the call's audio (TURN carries it); it ends with the call.
                if (!present) { trusted.remove(Peer.Internet.id); if (CallRegistry.snapshot().none { it.state != CallEvent.State.ENDED }) RemoteCall.close("the phone left the room") }
                // The iPhone was already in the room when we (re)joined: it said Hello to an earlier us. A joining
                // iPhone says Hello by itself, so no request then (that doubled every Hello, 17 Oct).
                else if (wasThere && Peer.Internet.id !in trusted && pinned() != null) error(Peer.Internet, 0, Error.Code.HELLO_REQUIRED, "host restarted")
            }
        }
        MobileData.watch(app) { main.removeCallbacks(pushStatus); main.postDelayed(pushStatus, 800) }
        Updater.start(app) { main.removeCallbacks(pushStatus); main.postDelayed(pushStatus, 500) }

        // Hotspot on/off, connected clients and data usage -> push status to the client (debounced). Box mode and the
        // Wi-Fi rule see a hotspot paused for a call as on: no network-mode or Wi-Fi change in the middle of the call.
        val statusChanged = {
            val radio = Hotspot.isOn(app)
            if (radio != lastHotspotRadio) { lastHotspotRadio = radio; HotspotPause.hotspotChanged(radio) }
            val hsOn = radio || HotspotPause.paused
            if (hsOn != lastHotspotOn) { lastHotspotOn = hsOn; Box.hotspotChanged(hsOn); HostWifi.evaluate("hotspot ${if (hsOn) "on" else "off"}") }
            main.removeCallbacks(pushStatus); main.postDelayed(pushStatus, 250); Unit   // widgets: as fast as it's sane
        }
        HotspotPause.init(app, ::bleNear) { main.removeCallbacks(pushStatus); main.postDelayed(pushStatus, 250) }
        Box.start(app, statusChanged)
        // Battery level / charging changes reach the iPhone (app and widget) right away, not with the next other update.
        var lastBattery = -1 to false
        app.registerReceiver(object : android.content.BroadcastReceiver() {
            override fun onReceive(c: Context, i: android.content.Intent) {
                val level = i.getIntExtra(BatteryManager.EXTRA_LEVEL, -1)
                val plugged = i.getIntExtra(BatteryManager.EXTRA_STATUS, -1) == BatteryManager.BATTERY_STATUS_CHARGING
                if ((level to plugged) != lastBattery) { lastBattery = level to plugged; statusChanged() }
            }
        }, android.content.IntentFilter(android.content.Intent.ACTION_BATTERY_CHANGED))
        DataUsage.init(app, statusChanged)
        Airplane.watch(app, statusChanged)
        AwayCalls.init(app)
        Hotspot.watch(app, statusChanged)
        HostWifi.start(app, near = ::bleNear, inCall = { CallRegistry.snapshot().any { it.state != CallEvent.State.ENDED } },
            paired = { pinned() != null }, hotspotOn = { Hotspot.isOnOrStarting(app) }, changed = statusChanged)
        // Pairing window open: accept Bluetooth pairing by ourselves (headless hosts can't tap "Pair"). Also the paired
        // iPhone pairing again after iOS dropped its keys (accessory removed, network settings reset): with no screen,
        // nobody could tap "Pair" and the iPhone hung at "Connecting" (19 Oct). The Hello pin still decides who is
        // served; other requests outside the window are left to Android.
        app.registerReceiver(object : android.content.BroadcastReceiver() {
            override fun onReceive(c: Context, i: android.content.Intent) {
                val dev = i.getParcelableExtra<BluetoothDevice>(BluetoothDevice.EXTRA_DEVICE) ?: return
                val mac = dev.address
                val known = pinned() != null && mac == app.getSharedPreferences("relay", Context.MODE_PRIVATE).getString("client_mac", null)
                PairWatch.request(i, dev, pairable() || known)
                if (!pairable() && !known) return
                if (known && !pairable()) Log.i(TAG, "pairing request from the paired phone (its keys were reset): accepting")
                pairExec.execute { PairWatch.confirmed(mac, RootBt.confirm(app, mac)) }
            }
        }, android.content.IntentFilter(BluetoothDevice.ACTION_PAIRING_REQUEST).apply { priority = 1000 })
        PairWatch.place = { if (::ble.isInitialized) ble.serviceHandle else 0 }
        PairWatch.start(app)
        Sims.protectNewSims(app)
        Sims.volteOn(app)
        Sims.log(app)
        Sims.watch(app, changed = { Sims.protectNewSims(app); Sims.volteOn(app); Sims.log(app); statusChanged() }, radioChanged = statusChanged)
        Sims.attemptsKnown = { main.post { statusChanged() } }
        main.postDelayed(keepAlive, KEEPALIVE_MS)
        scheduleHeartbeat()
        main.postDelayed({ guardSmsRole(); guardDialerRole() }, 20_000)   // after the daemon is up (service.sh claims SMS 90 s after boot too)
        // This process may have been started by the call or the text itself (the host app had died): they reached Relay
        // before start(), when Push couldn't send yet, and the iPhone away never heard of them (audit, 1 Nov 2026).
        main.post {
            if (!bleNear()) CallRegistry.snapshot().filter { it.incoming && it.state == CallEvent.State.RINGING }.forEach(Push::call)
            val recent = System.currentTimeMillis() - 120_000
            SmsStore.pending(app).filter { it.receivedMs > recent }.forEach(Push::sms)
        }
        Log.i(TAG, "relay up; pinned client=${pinned() ?: "none"}")
        // A Bluetooth stack that goes deaf to a newer Android phone right after pairing gets its switch ([BtStackFix])
        Thread({ BtStackFix.apply(app, unpaired = { pinned() == null }, busy = { (::ble.isInitialized && ble.connectedDevices().isNotEmpty()) || CallRegistry.anyCall() }) }, "bt-stack-fix")
            .apply { isDaemon = true }.start()
    }

    /** For the setup screen: paired client model (null = not paired), connected now, pairing window open. */
    fun pairedClient(): String? = pinned()?.let {
        app.getSharedPreferences("relay", Context.MODE_PRIVATE).getString("client_model", null) ?: "your phone"
    }
    /** For the setup screen: Android's last answer to our advertising ([BleLink.advStatus]; null: none yet). */
    fun advertisingStatus(): Int? = if (::ble.isInitialized) ble.advStatus else null

    /** The paired client is here on Bluetooth (said Hello on a subscribed link). */
    private fun bleNear(): Boolean = ::ble.isInitialized && ble.subscribers().any { it.address in trusted }

    fun clientConnected(): Boolean = ::ble.isInitialized && ble.subscribers().any { it.address in trusted } ||
        (RemoteLink.peerPresent && Peer.Internet.id in trusted)

    /** Remote link up/down: the client's Host tab shows it. */
    fun remoteChanged() = main.post(pushStatus)
    /** A call-audio profile appeared (built after a daemon restart): the client can offer the call test. Before
     *  [start] there is no one to tell: the Hello's status carries it. */
    fun voiceChanged() { if (started()) main.post(pushStatus) }
    /** adb debug ([HostService] LINK_TEST). */
    fun debugReplaceRoles() { if (::ble.isInitialized) main.post { ble.debugReplaceRoles() } }
    fun pairingOpen(): Boolean = SystemClock.elapsedRealtime() < pairingUntil
    fun pairingSecondsLeft(): Int = ((pairingUntil - SystemClock.elapsedRealtime()) / 1000).coerceAtLeast(0).toInt()

    /**
     * An iPhone may pair now: the window is open, or no iPhone is paired (a new host, or one its iPhone forgot: no
     * pairing button to find on a phone without a screen). Hosts say so in their advertisement, and the iPhone's
     * "Add host" sheet lists only those, so a host paired to someone else never shows up there (19 Oct).
     */
    fun pairable(): Boolean = pinned() == null || pairingOpen()

    fun openPairing(ms: Long = PAIRING_WINDOW_MS) {
        pairingUntil = SystemClock.elapsedRealtime() + ms
        Log.i(TAG, "pairing window open for ${ms / 1000} s")
        pairableChanged()
        main.postDelayed({ pairableChanged() }, ms + 500)       // the window closes by itself
    }

    private fun pairableChanged() { if (::ble.isInitialized) ble.refreshAdvertising() }

    // ------------------------------------------------------------- host -> client

    fun callEvent(e: CallEvent) {
        // Fast BLE link while any call is ringing/dialing/active (alert latency + audio), relaxed when idle.
        if (::ble.isInitialized) {
            val othersLive = CallRegistry.snapshot().any { it.callId != e.callId && it.state != CallEvent.State.ENDED }
            runCatching { ble.setCallPriority(e.state != CallEvent.State.ENDED || othersLive) }
        }
        Log.i(TAG, "call ${e.callId.take(8)} ${e.state} incoming=${e.incoming} slot=${e.slot} cause=${e.cause}")
        if (e.state == CallEvent.State.ENDED && CallRegistry.snapshot().none { it.callId != e.callId && it.state != CallEvent.State.ENDED }) {
            RemoteCall.close("call ended")
            main.post { HostWifi.evaluate("call ended") }
        }
        AwayCalls.event(e, reached = targets().isNotEmpty())
        broadcast(Envelope.newBuilder().setCallEvent(e))
        // No iPhone on Bluetooth: the app may be closed, iOS only starts it for a push. One in the room gets the event
        // above as well; it rings the same call once.
        if (e.incoming && e.state == CallEvent.State.RINGING && !bleNear()) Push.call(e)
    }

    fun smsReceived(m: SmsReceived) {
        broadcast(Envelope.newBuilder().setSmsReceived(m))
        Push.sms(m)
    }

    fun smsSendResult(r: SmsSendResult) = broadcast(Envelope.newBuilder().setSmsSendResult(r))

    /** Bluetooth clients when any is serving, else the remote room. */
    private fun targets(): List<Peer> {
        if (!::ble.isInitialized) return emptyList()
        val viaBle = ble.subscribers().filter { it.address in trusted }.map { Peer.Ble(it, ble) }
        if (viaBle.isNotEmpty()) return viaBle
        return if (RemoteLink.peerPresent && Peer.Internet.id in trusted) listOf(Peer.Internet) else emptyList()
    }

    private fun broadcast(b: Envelope.Builder) {
        val targets = targets()
        if (b.bodyCase == Envelope.BodyCase.HOST_STATUS && targets.isNotEmpty()) Updater.informed()
        if (targets.isEmpty()) Log.i(TAG, "no client connected; ${b.bodyCase} not sent (SMS stay queued)")
        targets.forEach { send(it, b) }
    }

    private fun send(p: Peer, b: Envelope.Builder, replyTo: Int = 0) {
        var bytes = b.setSeq(seq.incrementAndGet()).setReplyTo(replyTo).build().toByteArray()
        // A status that outgrew one frame (release notes, many saved networks or hotspot clients) is never dropped:
        // the iPhone would hear nothing from this host again. Shed the optional parts until it fits (audit, 19 Oct).
        if (bytes.size > Framing.MAX_FRAME && b.bodyCase == Envelope.BodyCase.HOST_STATUS) {
            val s = b.hostStatus.toBuilder()
            val steps = listOf<() -> Unit>(
                { s.setUpdate(s.update.toBuilder().clearNotes()) },
                { s.setHotspot(s.hotspot.toBuilder().clearClients()) },
                { s.setHostWifi(s.hostWifi.toBuilder().clearSaved()) },
            )
            for (step in steps) {
                step(); b.setHostStatus(s)
                bytes = b.build().toByteArray()
                if (bytes.size <= Framing.MAX_FRAME) break
            }
            Log.w(TAG, "status trimmed to ${bytes.size} bytes")
        }
        if (bytes.size > Framing.MAX_FRAME) { Log.e(TAG, "${b.bodyCase} is ${bytes.size} bytes: too big to send, dropped"); return }
        runCatching { p.send(bytes) }.onFailure { Log.e(TAG, "send ${b.bodyCase} to ${p.id} failed: $it") }
    }

    // ------------------------------------------------------------- client -> host

    private fun onLink(d: BluetoothDevice, up: Boolean) {
        rejected.remove(d.address)
        if (!up) {
            toldChanged.remove(d.address); seenAt.remove(d.address)   // per connection: the next one may need telling again
            val wasServed = trusted.remove(d.address)
            Log.i(TAG, "client ${d.address} gone")
            main.post {
                HostWifi.evaluate("Bluetooth gone")
                HotspotPause.transportChanged("Bluetooth gone")
                // The internet room serves now. What Bluetooth still had queued, or would have carried meanwhile, went with
                // the link, and the iPhone, already in the room, says no new Hello there: a call's end or a text was lost
                // until the next one (audit, 1 Nov 2026).
                if (wasServed && targets().singleOrNull() === Peer.Internet) {
                    Log.i(TAG, "Bluetooth gone, the internet room serves: sending it the state")
                    replay(Peer.Internet)
                }
            }
        } else { PairWatch.subscribed(d.address); Log.i(TAG, "client ${d.address} subscribed; waiting for Hello") }
    }

    /** BLE frames arrive on binder threads: handle them on main, and never let one take the process down. */
    private fun onFrame(dev: BluetoothDevice, bytes: ByteArray) {
        main.post { runCatching { onPeerFrame(Peer.Ble(dev, ble), bytes) }.onFailure { Log.e(TAG, "frame from ${dev.address} failed: $it") } }
    }

    private fun onPeerFrame(d: Peer, bytes: ByteArray) {
        val env = runCatching { Envelope.parseFrom(bytes) }.getOrElse { Log.w(TAG, "bad frame: $it"); return }
        if (env.bodyCase == Envelope.BodyCase.HELLO) return hello(d, env)
        if (d.id !in trusted) {
            // A paired host whose app restarted while the link stayed up: ask for a fresh Hello instead of
            // rejecting (the client would otherwise sit on "not paired" until restarted, seen 16 Oct).
            if (pinned() != null) return error(d, env.seq, Error.Code.HELLO_REQUIRED, "say hello first")
            return reject(d, env.seq)
        }
        // Test rig running (adb override): the real client's switches would fight the scenario.
        if (HostWifi.clientOverride != null && env.bodyCase in setOf(Envelope.BodyCase.SET_HOTSPOT,
                Envelope.BodyCase.SET_HOST_WIFI, Envelope.BodyCase.SET_MOBILE_DATA))
            return Log.i(TAG, "rig running: ${env.bodyCase} from the client ignored").let { }
        when (env.bodyCase) {
            Envelope.BodyCase.KEEP_ALIVE -> Log.i(TAG, "keep-alive ack n=${env.keepAlive.n}")
            // Basic mode (no measured call audio yet): TosbiSim stays out of calls, except the guided call test.
            // A call answered without relayed audio would play through the host itself (18 Oct).
            Envelope.BodyCase.CALL_ACTION ->
                if (env.callAction.action == dev.simrelay.protocol.v1.CallAction.Action.ANSWER && !VoiceGate.fullVoice)
                    error(d, env.seq, Error.Code.BAD_REQUEST, "no call audio on this host yet: run the call test")
                else CallRegistry.action(env.callAction)?.let {
                    // "No such call" ends the call on the phone: only for a call this host does not have. A join the
                    // network or the SIM will not do is a refusal, and both calls go on (27 Dec 2026)
                    error(d, env.seq, if (it.startsWith("no such call")) Error.Code.NO_SUCH_CALL else Error.Code.BAD_REQUEST, it)
                }
            Envelope.BodyCase.DIAL ->
                if (!VoiceGate.fullVoice && !env.dial.voiceTest)
                    error(d, env.seq, Error.Code.BAD_REQUEST, "no call audio on this host yet: run the call test")
                else if (env.dial.voiceTest && !Daemon.hasProfile())   // no audio routes: a test call would unsilence the host
                    error(d, env.seq, Error.Code.BAD_REQUEST, "this host has no audio profile: the call test can't run")
                else CallRegistry.dial(env.dial)?.let { error(d, env.seq, Error.Code.BAD_REQUEST, it) }
            Envelope.BodyCase.SMS_ACK -> { SmsStore.ack(app, env.smsAck.id); Log.i(TAG, "SMS ${env.smsAck.id.take(8)} acked") }
            Envelope.BodyCase.SMS_SEND -> SmsSender.send(app, env.smsSend)
            Envelope.BodyCase.SET_HOTSPOT_CONFIG -> Hotspot.configure(app, env.setHotspotConfig.config) { ok, detail ->
                if (!ok) error(d, env.seq, Error.Code.BAD_REQUEST, "hotspot: $detail")
                main.postDelayed({ broadcast(Envelope.newBuilder().setHostStatus(status())) }, 1500)
            }
            Envelope.BodyCase.SET_SIM -> {
                Sims.apply(app, env.setSim)?.let { error(d, env.seq, Error.Code.BAD_REQUEST, "SIM: $it") }
                // Switching a SIM on/off or moving data takes a few seconds to settle.
                main.postDelayed(pushStatus, 1500); main.postDelayed(pushStatus, 6000)
            }
            Envelope.BodyCase.SET_BOX -> {
                if (env.setBox.hasChargeLimit()) Box.setChargeLimit(env.setBox.chargeLimit)
                if (env.setBox.hasOn()) {
                    // Said in the log: a host whose box mode went off and on every five minutes had no line that
                    // told who asked (8 Dec 2026)
                    Log.i(TAG, "box mode ${if (env.setBox.on) "on" else "off"} asked by the phone's app (${if (d is Peer.Ble) "Bluetooth" else "internet"})")
                    Box.set(env.setBox.on)
                }
                main.postDelayed(pushStatus, 1500)
            }
            Envelope.BodyCase.UNLOCK_SIM -> Sims.unlock(app, env.unlockSim) { r ->
                main.post {
                    send(d, Envelope.newBuilder().setUnlockSimResult(r), env.seq)
                    main.postDelayed(pushStatus, 2000); main.postDelayed(pushStatus, 8000)   // SIM loads, then registers
                }
            }
            Envelope.BodyCase.VOICE_TEST_CHECK -> VoiceGate.check { r ->
                main.post { send(d, Envelope.newBuilder().setVoiceTestHostResult(r), env.seq) }
            }
            Envelope.BodyCase.VOICE_TEST_VERDICT -> {
                val refusal = VoiceGate.verdict(env.voiceTestVerdict)
                refusal?.let { error(d, env.seq, Error.Code.BAD_REQUEST, "call test: $it") }
                VoiceGate.report(env.voiceTestVerdict, refusal)
                main.post(pushStatus)
            }
            Envelope.BodyCase.DIAGNOSTICS_REQUEST -> sendDiagnostics(d, env.diagnosticsRequest.maxBytes)
            Envelope.BodyCase.UNPAIR -> unpair(d, env.seq)
            Envelope.BodyCase.SET_HOTSPOT -> {
                if (!env.setHotspot.on && env.setHotspot.offWhenUnusedS > 0) {     // the host keeps the timer
                    Hotspot.offWhenUnused(app, env.setHotspot.offWhenUnusedS); return
                }
                Hotspot.cancelOffWhenUnused()
                // Starting the hotspot can take the host off Wi-Fi, which may carry this internet call (18 Oct).
                if (env.setHotspot.on && !bleNear() && CallRegistry.snapshot().any { it.state != CallEvent.State.ENDED })
                    return error(d, env.seq, Error.Code.BAD_REQUEST, "hotspot: after the call")
                HotspotPause.userSwitched(env.setHotspot.on)        // the user's switch wins over a call pause
                Hotspot.set(app, env.setHotspot.on) { ok, detail ->
                    if (!ok) error(d, env.seq, Error.Code.INTERNAL, "hotspot: $detail")
                    // The AP state change itself pushes status (Hotspot.watch); this catches a settle without one.
                    main.postDelayed(pushStatus, 1500)
                }
                main.post(pushStatus)                   // "Starting…" / off right away, not after the AP settles
                // A start Android accepted can still die before the AP is up (no state change then): end "Starting…"
                // as soon as its 15 s window closes.
                if (env.setHotspot.on) main.postDelayed(pushStatus, 15_500)
            }
            Envelope.BodyCase.SET_HOTSPOT_CALL_PAUSE -> {
                if (env.setHotspotCallPause.on && !Hotspot.callPauseOffered(app))
                    return error(d, env.seq, Error.Code.BAD_REQUEST, "hotspot: pausing during calls is only for hosts whose hotspot can only use 2.4 GHz")
                HotspotPause.setSetting(env.setHotspotCallPause.on)
            }
            Envelope.BodyCase.SET_HOST_WIFI -> HostWifi.setUseWhenAway(env.setHostWifi.useWhenAway, remote = d !is Peer.Ble)
            // Network names and passwords travel over Bluetooth only (18 Oct).
            Envelope.BodyCase.WIFI_SCAN, Envelope.BodyCase.WIFI_ADD, Envelope.BodyCase.WIFI_FORGET -> {
                if (d !is Peer.Ble) return error(d, env.seq, Error.Code.BAD_REQUEST, "Wi-Fi networks: over Bluetooth only")
                when (env.bodyCase) {
                    Envelope.BodyCase.WIFI_SCAN -> HostWifi.scan { r, why ->
                        if (r != null) send(d, Envelope.newBuilder().setWifiScanResult(r), env.seq)
                        else error(d, env.seq, Error.Code.BAD_REQUEST, "Wi-Fi scan: $why")
                    }
                    Envelope.BodyCase.WIFI_ADD -> HostWifi.add(env.wifiAdd.ssid, env.wifiAdd.passphrase) { r ->
                        send(d, Envelope.newBuilder().setWifiAddResult(r), env.seq); main.post(pushStatus)
                    }
                    else -> HostWifi.forget(env.wifiForget.id) { main.post(pushStatus) }
                }
            }
            Envelope.BodyCase.REMOTE_SETUP -> {
                // The key only ever travels over Bluetooth (the encrypted, bonded link next to the host); turning
                // remote mode off is fine from anywhere.
                if (d !is Peer.Ble && env.remoteSetup.enabled) return error(d, env.seq, Error.Code.BAD_REQUEST, "remote setup over Bluetooth only")
                RemoteLink.configure(env.remoteSetup.enabled, env.remoteSetup.key.toByteArray())
                main.postDelayed(pushStatus, 500)
            }
            Envelope.BodyCase.PUSH_SETUP -> {
                // Like remote mode's key: it only ever travels over Bluetooth. Forgetting it is fine from anywhere.
                val k = env.pushSetup.key.toByteArray()
                if (d !is Peer.Ble && k.isNotEmpty()) return error(d, env.seq, Error.Code.BAD_REQUEST, "push setup over Bluetooth only")
                Push.setKey(k)
                main.postDelayed(pushStatus, 300)
            }
            Envelope.BodyCase.UPDATE_ACTION -> Updater.action(env.updateAction.action) { why ->
                main.post {
                    if (why != null) error(d, env.seq, Error.Code.BAD_REQUEST, "update: $why")
                    pushStatus.run()
                }
            }
            Envelope.BodyCase.SET_MOBILE_DATA -> {
                // Off over the internet would cut this very link (remote mode runs on the host's mobile data).
                if (!env.setMobileData.on && d is Peer.Internet) return error(d, env.seq, Error.Code.BAD_REQUEST,
                    "mobile data can only be turned off over Bluetooth: it carries this connection")
                if (!MobileData.set(app, env.setMobileData.on)) error(d, env.seq, Error.Code.INTERNAL, "could not change mobile data")
                main.postDelayed(pushStatus, 1500)
            }
            Envelope.BodyCase.SET_AIRPLANE_MODE -> {
                if (env.setAirplaneMode.on) return error(d, env.seq, Error.Code.BAD_REQUEST, "airplane mode can only be turned off from the phone")
                pairExec.execute {                                  // a root shell: off the main thread
                    val ok = Airplane.off(app)
                    main.post {
                        if (!ok) error(d, env.seq, Error.Code.INTERNAL, "could not turn airplane mode off")
                        pushStatus.run()
                        main.postDelayed(pushStatus, 8000)         // the SIM registers again: signal, VoLTE
                    }
                }
            }
            Envelope.BodyCase.REMOTE_AUDIO -> {
                val ra = env.remoteAudio
                val c = RemoteLink.crypto
                if (ra.close || c == null) RemoteCall.close("client closed")
                else RemoteCall.offer(app, c, ra.relayIp, ra.relayPort, standby = internetProtocol >= 2) { answer ->
                    main.post { send(d, Envelope.newBuilder().setRemoteAudio(answer), env.seq) }
                }
            }
            else -> error(d, env.seq, Error.Code.BAD_REQUEST, "unexpected ${env.bodyCase}")
        }
    }

    private fun hello(d: Peer, env: Envelope) {
        val id = env.hello.installId
        val pin = pinned()
        val windowOpen = SystemClock.elapsedRealtime() < pairingUntil
        when {
            id.isEmpty() -> return reject(d, env.seq)
            pin == id -> if (windowOpen && d is Peer.Ble) { pairingUntil = 0; pairableChanged() }   // ours again: close it
            (windowOpen || pin == null) && d is Peer.Ble -> {
                app.getSharedPreferences("relay", Context.MODE_PRIVATE).edit().putString("pinned_install_id", id).apply()
                pairingUntil = 0
                pairableChanged()
                Log.i(TAG, "PAIRED with client ${env.hello.deviceModel} install_id=${id.take(8)}")
            }
            else -> return reject(d, env.seq)
        }
        trusted.add(d.id)
        if (d is Peer.Ble) {
            noHelloSince = 0
            PairWatch.hello(d.id)
            saidHello(d.id)
            // What the link agreed on (LinkRadio): well after the Hello, when the link serves and nothing is being set up
            main.postDelayed({ if (d.id in trusted) LinkRadio.linkLook() }, 20_000)
            HostWifi.evaluate("Bluetooth up")
            HotspotPause.transportChanged("Bluetooth back")
            // Remembered so the same iPhone can pair again on its own after iOS dropped its keys (see the receiver)
            app.getSharedPreferences("relay", Context.MODE_PRIVATE).edit().putString("client_mac", d.id).apply()
        }
        app.getSharedPreferences("relay", Context.MODE_PRIVATE).edit().putString("client_model", env.hello.deviceModel).apply()
        Diag.milestone("paired", org.json.JSONObject().put("client", env.hello.deviceModel.substringBefore(' ')))
        Log.i(TAG, "Hello from ${env.hello.deviceModel} app ${env.hello.appVersion} (protocol ${env.hello.protocolVersion}) via ${if (d is Peer.Ble) "Bluetooth" else "internet"}")
        if (d !is Peer.Ble) internetProtocol = env.hello.protocolVersion      // what the phone's app knows of the internet audio
        send(d, Envelope.newBuilder().setHello(Hello.newBuilder()
            .setProtocolVersion(PROTOCOL_VERSION).setAppVersion(BuildConfigInfo.version(app))
            .setDeviceModel("${Build.MANUFACTURER} ${Build.MODEL}")), env.seq)
        // Also to an iPhone Bluetooth serves, saying Hello in the room for a call's audio: it ends the calls a Hello isn't
        // followed by (its reconcile), and it takes the copies that come late (iOS 0.9.5 (29) drops stale ones).
        replay(d)
    }

    /** All a client may have missed: the status, live calls, texts it hasn't stored yet. */
    private fun replay(d: Peer) {
        send(d, Envelope.newBuilder().setHostStatus(status()))
        Updater.informed()
        CallRegistry.snapshot().forEach { send(d, Envelope.newBuilder().setCallEvent(it)) }
        SmsStore.pending(app).forEach { send(d, Envelope.newBuilder().setSmsReceived(it)) }
        // Calls that rang while no phone app was there: once, and let go when this link has stood a while (AwayCalls)
        val away = AwayCalls.handOver()
        away.forEach { send(d, Envelope.newBuilder().setCallEvent(it)) }
        if (away.isNotEmpty()) main.postDelayed({ AwayCalls.settled(clientConnected()) }, AwayBook.SETTLE_MS + 500)
    }

    /**
     * This phone stops being a host (Retire): the iPhone gets an Unpair it didn't ask for, which tells it the host is
     * gone for good, then the host forgets it as after any Unpair and stops advertising. [done] runs off main.
     */
    fun retire(done: () -> Unit) = main.post {
        val p = app.getSharedPreferences("relay", Context.MODE_PRIVATE)
        val mac = p.getString("client_mac", null)
        broadcast(Envelope.newBuilder().setUnpair(Unpair.getDefaultInstance()))
        main.postDelayed({
            targets().forEach { it.drop() }
            p.edit().remove("pinned_install_id").remove("client_model").remove("client_mac").apply()
            Push.setKey(ByteArray(0))
            RemoteLink.configure(false, null)
            trusted.clear()
            if (::ble.isInitialized) runCatching { ble.stop() }
            Log.i(TAG, "RETIRED: the phone was told, pairing forgotten")
            pairExec.execute { if (mac != null) RootBt.unbond(app, mac); done() }
        }, 1500)                                               // time for the Unpair to reach the iPhone
    }

    /** [start] ran in this process (Retire can run from a host whose service never came up). */
    fun started(): Boolean = ::app.isInitialized

    @Volatile private var internetProtocol = 1

    /** The last step taken for a link without a Hello ("services changed", "drop", "Bluetooth reset"), "" when none. */
    fun lastSilentStep(): String = silentSteps.values.lastOrNull()?.first ?: ""

    /** The paired phone's Bluetooth address as it was when it paired, null when none is paired. */
    fun clientMac(): String? =
        if (started() && pinned() != null) app.getSharedPreferences("relay", Context.MODE_PRIVATE).getString("client_mac", null) else null

    /**
     * Retire failed after [retire]: Bluetooth back as a host's (GATT service and advertising), so the phone isn't left
     * deaf until someone restarts it. The pairing stays forgotten (the iPhone was told): it pairs again like a new host.
     */
    fun unretire() = main.post {
        if (!::ble.isInitialized) return@post
        runCatching { ble.start() }.onFailure { Log.w(TAG, "unretire: $it") }
        pairableChanged()
        Log.i(TAG, "retire rolled back: advertising as an unpaired host")
    }

    /** The paired iPhone forgot this host: forget it too (pin, Bluetooth bond), so a new pairing starts clean. A
     *  stale bond made the next pairing fail ("encryption is insufficient", 19 Oct). */
    private fun unpair(d: Peer, replyTo: Int) {
        val p = app.getSharedPreferences("relay", Context.MODE_PRIVATE)
        val mac = p.getString("client_mac", null) ?: (d as? Peer.Ble)?.id
        send(d, Envelope.newBuilder().setUnpair(Unpair.getDefaultInstance()), replyTo)   // the iPhone waits for this
        p.edit().remove("pinned_install_id").remove("client_model").remove("client_mac").apply()
        // Both keys go: a room key kept here kept the host in a room nobody holds a key for, and pushing calls and
        // texts there (Push falls back to it) for a forgotten iPhone (audit, 1 Nov 2026)
        Push.setKey(ByteArray(0))
        RemoteLink.configure(false, null)
        trusted.clear()
        pairableChanged()                                       // unpaired: ready for the next iPhone
        Log.i(TAG, "UNPAIRED: the phone forgot this host")
        Diag.event("unpaired", org.json.JSONObject().put("what", "client_forgot"), withLog = false)
        main.postDelayed({
            d.drop()
            if (mac != null) pairExec.execute { RootBt.unbond(app, mac) }
            main.post(pushStatus)
        }, 500)
    }

    private fun reject(d: Peer, replyTo: Int) {
        Log.w(TAG, "rejecting ${d.id}: not the paired client")
        if (d is Peer.Ble) rejected.add(d.id)
        error(d, replyTo, Error.Code.NOT_PAIRED, "not paired; open the pairing window on the host")
        main.postDelayed({ d.drop() }, 500)
    }

    private fun error(d: Peer, replyTo: Int, code: Error.Code, detail: String) {
        Log.w(TAG, "error to ${d.id}: $code $detail")
        send(d, Envelope.newBuilder().setError(Error.newBuilder().setCode(code).setDetail(detail)), replyTo)
    }

    // The setup screen can ask before the service has started (fresh install: crashed on the Redmi, 18 Oct).
    private fun pinned(): String? = if (!::app.isInitialized) null else
        app.getSharedPreferences("relay", Context.MODE_PRIVATE).getString("pinned_install_id", null)

    /**
     * The host must stay the default SMS app, or incoming SMS go to another app and never reach the client (Redmi,
     * 19 Oct: Google Messages had taken the role back after the SIM went in; "Hello" from the S20 FE was never relayed).
     * Checked at start and every keep-alive; taken back as root when lost.
     */
    /**
     * The host is the phone app from the moment it runs, not only in box mode (20 Oct 2026: during setup the
     * phone's own call screen came up for the call test, as if the host weren't in charge). Its non-UI InCallService
     * then sees every call and no call screen lights the host up. The app that had the role is kept for "Stop using
     * this phone as a host" (Retire), which hands it back.
     */
    /** Role requests that didn't stick wait longer each time (1, 2, 4 ... up to 60 minutes): a phone that refuses a
     *  role must not get a root command every minute for ever. Holding the role again resets it. */
    private val roleRetryAt = HashMap<String, Long>()
    private val roleRetryGap = HashMap<String, Long>()
    @Synchronized private fun roleRequestDue(role: String, held: Boolean): Boolean {
        val now = SystemClock.elapsedRealtime()
        if (held) { roleRetryAt.remove(role); roleRetryGap.remove(role); return false }
        if (now < (roleRetryAt[role] ?: 0L)) return false
        val gap = ((roleRetryGap[role] ?: 30_000L) * 2).coerceAtMost(3_600_000L)
        roleRetryGap[role] = gap
        roleRetryAt[role] = now + gap
        return true
    }

    /** Self-repair's SMS role request (Onboarding.selfHeal, off main) waits on the same backoff as the guard: two
     *  schedules sent a phone that refuses the role a root command every 10 minutes (audit, 20 Oct 2026). */
    fun smsRoleRequestDue(): Boolean = roleRequestDue("sms", false)

    private fun guardDialerRole() {
        if (Retire.running) return
        val tm = app.getSystemService(android.telecom.TelecomManager::class.java) ?: return
        val holder = tm.defaultDialerPackage
        if (!roleRequestDue("dialer", holder == app.packageName)) return
        Retire.rememberDialer(app, holder)
        Log.w(TAG, "not the phone app (${holder ?: "none"}): taking the role")
        Daemon.role("android.app.role.DIALER", app.packageName)
    }

    private fun guardSmsRole() {
        if (Retire.running) return                              // giving the phone back: the role goes to its old app
        val rm = app.getSystemService(android.app.role.RoleManager::class.java) ?: return
        if (!roleRequestDue("sms", rm.isRoleHeld(android.app.role.RoleManager.ROLE_SMS))) return
        Log.w(TAG, "not the default SMS app any more: taking the role back")
        Daemon.role(android.app.role.RoleManager.ROLE_SMS, app.packageName)
    }

    private fun uplink(sims: List<Sim>): Uplink {
        val cm = app.getSystemService(android.net.ConnectivityManager::class.java)
        val caps = runCatching { cm.activeNetwork?.let { cm.getNetworkCapabilities(it) } }.getOrNull()
        val kind = when {
            caps == null || !caps.hasCapability(android.net.NetworkCapabilities.NET_CAPABILITY_INTERNET) -> Uplink.Kind.NONE
            caps.hasTransport(android.net.NetworkCapabilities.TRANSPORT_WIFI) -> Uplink.Kind.WIFI
            caps.hasTransport(android.net.NetworkCapabilities.TRANSPORT_CELLULAR) -> Uplink.Kind.MOBILE
            else -> Uplink.Kind.OTHER
        }
        val name = when (kind) {
            Uplink.Kind.WIFI -> HostWifi.connectedSsid
            Uplink.Kind.MOBILE -> sims.firstOrNull { it.defaultData }?.operatorName.orEmpty()
            else -> ""
        }
        return Uplink.newBuilder().setKind(kind).setName(name).build()
    }

    // Runs on the main thread after every change: a failure here must cost one status, not the process.
    private val pushStatus = Runnable { Bg.guard("status") { broadcast(Envelope.newBuilder().setHostStatus(status())) } }

    /**
     * This process may be new while a client's link stayed up (app update or crash): the client doesn't know
     * we forgot its Hello, so ask for one rather than wait for it to speak (seen 16 Oct). Sent once the GATT
     * service is up and again with every keep-alive until the client answers.
     */
    private fun askForHello() {
        val d = silentLink()
        watchSilent(d)
        if (d != null) askForHello(d)
    }

    /**
     * The paired phone's link when it is up and hasn't said Hello, else null. Only the paired phone, and not after it
     * was told it isn't paired: the phone's other LE links (a watch, a band) aren't ours to ask, and asking a rejected
     * iPhone looped Hello / NOT_PAIRED every minute (29 Oct 2026, 23 times).
     */
    private fun silentLink(): BluetoothDevice? {
        val ours = app.getSharedPreferences("relay", Context.MODE_PRIVATE).getString("client_mac", null)
        if (pinned() == null || ours == null) return null
        return ble.connectedDevices().firstOrNull { it.address == ours && it.address !in trusted && it.address !in rejected }
    }

    @Volatile private var noHelloSince = 0L

    /**
     * The paired phone's Bluetooth link is up and the phone doesn't say Hello, keep-alive after keep-alive: the phone
     * shows "connecting" meanwhile and nothing works over Bluetooth. An iPhone sat like that for three minutes after its
     * host updated itself, until its owner paired again, and no report held the host's side of those minutes (a Redmi
     * Note 9 Pro, 11 Nov 2026). So the host reports it by itself, with its log. [d]: the silent link, null when none.
     */
    private fun watchSilent(d: BluetoothDevice?) {
        val now = SystemClock.elapsedRealtime()
        if (d == null || pairingOpen() || runCatching { d.bondState }.getOrDefault(0) == BluetoothDevice.BOND_BONDING) { noHelloSince = 0; return }
        if (noHelloSince == 0L) { noHelloSince = now; return }
        val s = (now - noHelloSince) / 1000
        if (s < 90) return
        Log.w(TAG, "link ${d.address} has been up for $s s without a Hello")
        Diag.event("link_no_hello", org.json.JSONObject().put("what", "bluetooth").put("seconds", s)
            .put("bond", runCatching { d.bondState }.getOrDefault(-1))
            .put("subscribed", ble.subscribers().any { it.address == d.address })
            .put("dropped_once", d.address in droppedOnce)
            // Whether our service moved in the table since this phone last used it, and what was tried
            .put("place", ble.serviceHandle).put("place_at_hello", ble.handleAtHello)
            .put("tried", silentSteps[d.address]?.first ?: "nothing")
            // What Android said of this phone's links and bond in the last ten minutes
            .put("steps", org.json.JSONArray(PairWatch.steps())))
    }

    private fun askForHello(d: BluetoothDevice) {
        Log.i(TAG, "link ${d.address} is up without a Hello: asking for one")
        seenAt.putIfAbsent(d.address, SystemClock.elapsedRealtime())     // a link that outlived this app's restart
        error(Peer.Ble(d, ble), 0, Error.Code.HELLO_REQUIRED, "host restarted")
        // After an app restart the iPhone's subscription belongs to the old process: our request may never reach it
        // (18 Oct, after a self-update: 3 min of silence). No Hello in [SILENT_MS]: the silent link's steps.
        // By alarm, not by the main thread's timer: that one stops while the host sleeps, and a host that restarts in
        // a drawer goes back to sleep at once. A Redmi Note 9 Pro dropped the link 24 s after asking instead of 5, and
        // reset Bluetooth two minutes after that instead of 3 s; its iPhone showed "connecting" all that time (11 Nov 2026).
        if (d.address in toldChanged || WakeAlarm.pending("hello-wait")) return     // this connection had its steps, or they are due
        WakeAlarm.set(app, "hello-wait", SILENT_MS) { silentLink()?.let { helpSilent(it) } }
    }

    /**
     * The paired phone's link has been up for [SILENT_MS] without a Hello. In order, each only if the one before
     * brought no Hello:
     *
     * 1. Tell the phone our services changed ([BleLink.tellServicesChanged]), once per connection. A phone using an
     *    old copy of the table writes to places that aren't ours any more, and nothing it sends reaches this app; told,
     *    it reads the table again and says Hello. Nothing is disconnected.
     * 2. [SILENT_MS] later, drop the link so it reconnects fresh.
     * 3. 3 s after that, switch Bluetooth off and on (never in a call): the iPhone owns the link (it's the central),
     *    cancelConnection rarely drops it, and a locked iPhone's app then hears nothing for minutes (19 Oct, after a
     *    self-update: 170 s+, reproduced). A real disconnect is one iOS always delivers.
     *
     * 2 and 3 run once until the phone's next Hello over Bluetooth, not every minute. They used to run once in this
     * app's life: a host that had dropped a link days before did nothing for the next silent one, and its iPhone
     * stayed unserved over Bluetooth for ten minutes until a call's push woke it (a Xiaomi 11 Lite 5G NE, 21 Nov 2026).
     *
     * Only for a phone Android holds pairing keys for, and never with the pairing window open: a phone that is pairing
     * (the first time, or again after its keys were reset) may be in iOS's pairing dialog, and it cannot say Hello
     * before that is done. A Redmi Note 10S host dropped its link and reset Bluetooth 6 s after its iPhone had asked
     * to pair with it again (19 Nov 2026).
     */
    private fun helpSilent(d: BluetoothDevice) {
        val silent = { silentLink()?.address == d.address && !pairingOpen() && runCatching { d.bondState }.getOrDefault(0) == BluetoothDevice.BOND_BONDED }
        if (!silent()) return
        val since = { (SystemClock.elapsedRealtime() - (seenAt[d.address] ?: SystemClock.elapsedRealtime())) / 1000 }
        if (toldChanged.add(d.address)) {
            // A phone that is subscribed and only has to say Hello again answers this at once (asked already when the
            // silence was found by a keep-alive, not when this link is new)
            error(Peer.Ble(d, ble), 0, Error.Code.HELLO_REQUIRED, "host restarted")
            val told = ble.tellServicesChanged()
            silentSteps[d.address] = (if (told) "services changed" else "services changed (refused)") to (linkNo[d.address] ?: 0)
            Log.i(TAG, "no Hello from ${d.address} ${since()} s after its link came up: " +
                "telling it our services changed (ours is at place ${ble.serviceHandle}, at ${ble.handleAtHello} when it last said Hello)" +
                if (told) "" else ": Android refused")
        }
        if (!droppedOnce.add(d.address)) return                      // once until its next Hello, not every minute
        WakeAlarm.set(app, "hello-drop", SILENT_MS) {
            if (silent()) {
                Log.i(TAG, "still no Hello from ${d.address} after ${since()} s: dropping the link so it reconnects fresh")
                silentSteps[d.address] = "drop" to (linkNo[d.address] ?: 0)
                ble.disconnect(d)
                WakeAlarm.set(app, "hello-reset", 3000) {
                    if (d.address !in trusted && ble.connectedDevices().any { it.address == d.address } &&
                        CallRegistry.snapshot().none { it.state != CallEvent.State.ENDED }) {
                        // Not where a Bluetooth restart drops the pairing itself: the cure would be the end of it
                        if (PairWatch.restartDropsBond()) {
                            Log.i(TAG, "link ${d.address} still up without a Hello: no Bluetooth reset (a restart would drop this phone's pairing)")
                            silentSteps[d.address] = "no reset (it would drop the pairing)" to (linkNo[d.address] ?: 0)
                            return@set
                        }
                        Log.i(TAG, "link ${d.address} still up without a Hello: resetting Bluetooth so the phone reconnects")
                        silentSteps[d.address] = "Bluetooth reset" to (linkNo[d.address] ?: 0)
                        // Detached: if this app dies in those 2 s, Bluetooth must still come back on
                        Root.background("setsid sh -c 'svc bluetooth disable; sleep 2; svc bluetooth enable' </dev/null >/dev/null 2>&1 &")
                    }
                }
            }
        }
    }

    /**
     * The paired phone said Hello over Bluetooth: its link serves. The next silent one gets every step again, and a
     * Hello that followed a step says which (link_recovered): whether telling the phone is what brings it back is only
     * known from real pairs. "Followed": on the same link for the telling, on the very next link for a drop or a
     * reset; a Hello on a later link came by itself.
     */
    private fun saidHello(address: String) {
        droppedOnce.remove(address)
        val step = silentSteps.remove(address)
        val before = ble.handleAtHello
        ble.handleAtHello = ble.serviceHandle
        val now = linkNo[address] ?: 0
        val after = step?.first?.takeIf { if (it.startsWith("services changed")) step.second == now else step.second + 1 == now } ?: return
        val s = (SystemClock.elapsedRealtime() - (seenAt[address] ?: SystemClock.elapsedRealtime())) / 1000
        Log.i(TAG, "Hello from $address after: $after ($s s after its link came up)")
        Diag.event("link_recovered", org.json.JSONObject().put("what", after).put("seconds", s)
            .put("place", ble.serviceHandle).put("place_at_hello", before), withLog = false)
    }

    /** The host's half of a problem report from the iPhone: scrubbed log + facts, in parts (frames are <= 4 KB). */
    /**
     * The host's side of the client's problem report. The client waits a limited time for it (25 s since 8 Nov 2026,
     * 10 s before): a Galaxy A13's answer missed that, and the report went without the host's side (#262). [Diag.recentLog]
     * runs fast here (4 s + 6 s at most).
     */
    private const val GENTLE_LOG = 8_000
    private const val GENTLE_PIECE = 200
    private const val GENTLE_MS = 200L

    private fun sendDiagnostics(d: Peer, maxBytes: Int) = Thread {
        val t0 = SystemClock.elapsedRealtime()
        // While a call's audio runs over Bluetooth the answer shares its link, and Android's Bluetooth sends what is
        // on the control channel before any audio: the 16 000 bytes of an answer stopped the phone's audio for four
        // seconds, twice in one call, on a link that passed about 4 000 bytes a second (a report asked during a call
        // on a Galaxy A31 host carried in a pocket, 11 Dec 2026: no frame at the phone from 19:19:39.5 to 19:19:43.6,
        // then the backlog at once). So then: half the log, the facts trimmed, and the log in pieces of GENTLE_PIECE
        // bytes, one every GENTLE_MS (about 1 000 bytes a second, each piece one notification), which a link with room
        // to spare does not notice. The phone waits 25 s for the whole answer: 8 000 bytes take 8 s.
        val gentle = AudioBridge.carrying && d is Peer.Ble
        val asked = if (maxBytes in 1..32_000) maxBytes else 16_000
        val log = Diag.recentLog(if (gentle) minOf(asked, GENTLE_LOG) else asked, fast = true)
        val facts = factsThatFit(Diag.facts("event").apply {
            remove("install_id"); remove("kind")
            Compat.bleCaps(app)?.let { put("ble", it) }
            CallAudioCheck.lastForReport()?.let { put("last_call", it) }     // the last call's audio numbers, poor or not
        }, if (gentle) 900 else 3_900)
        // Each part one frame: the first holds the facts and what of the log they leave room for
        val parts = if (gentle) diagnosticsParts(log, facts.toByteArray().size, piece = GENTLE_PIECE) else diagnosticsParts(log, facts.toByteArray().size)
        // Gathering the log took long (a slow logcat): the pieces go twice as fast, the phone's wait is the limit
        val gap = if (!gentle) 0L else if (SystemClock.elapsedRealtime() - t0 > 8_000) GENTLE_MS / 2 else GENTLE_MS
        parts.forEachIndexed { i, chunk ->
            val m = dev.simrelay.protocol.v1.Diagnostics.newBuilder().setLog(chunk).setPart(i + 1).setParts(parts.size)
            if (i == 0) m.setFactsJson(facts)
            main.postDelayed({ send(d, Envelope.newBuilder().setDiagnostics(m)) }, i * gap)
        }
        Log.i(TAG, "diagnostics sent to the client: ${log.length} chars in ${parts.size} parts, ready after ${SystemClock.elapsedRealtime() - t0} ms" +
            if (gentle) " (a call's audio is on Bluetooth: a piece every $gap ms)" else "")
    }.start()

    /**
     * The keep-alive is the iPhone's wake-up call too (its automatic hotspot and liveness checks run on it), but the
     * main-thread timer stops while the host is in deep sleep: it ran ~3 times an hour, and the iPhone's automatic
     * hotspot waited for something else to wake it (22 Oct 2026). An alarm allowed while idle runs it every few
     * minutes in deep sleep; while awake the timer runs it and the alarm does nothing.
     */
    @Volatile private var lastKeepAliveAt = 0L
    private const val HEARTBEAT_MS = 3 * 60_000L
    private fun heartbeat() {
        if (SystemClock.elapsedRealtime() - lastKeepAliveAt > KEEPALIVE_MS + 30_000L) {
            Log.i(TAG, "heartbeat: keep-alive while asleep")
            main.removeCallbacks(keepAlive)
            keepAlive.run()
        }
        scheduleHeartbeat()
    }
    private fun scheduleHeartbeat() = WakeAlarm.set(app, "heartbeat", HEARTBEAT_MS, ::heartbeat)

    private val keepAlive = object : Runnable {
        override fun run() {
            lastKeepAliveAt = SystemClock.elapsedRealtime()
            // Each step on its own: one that throws (Android's system process dying under a role question took the
            // whole app down, 6 Dec 2026) must not stop the others, nor the next keep-alive
            Bg.guard("keep-alive: hello") { askForHello() }
            Bg.guard("keep-alive: Wi-Fi rule") { HostWifi.evaluate("keep-alive") }
            Bg.guard("keep-alive: roles") { guardSmsRole(); guardDialerRole() }
            Bg.guard("keep-alive: self-repair") { Onboarding.selfHeal(app) }
            Bg.guard("keep-alive: reports") { Diag.retry() }  // reports queued while offline
            Bg.guard("keep-alive: daemon") {
                if (Box.blocksPowerKey) Daemon.powerKey(true)    // the daemon's dead-man: an unconfirmed block lapses in 15 min
                // The level Android shows, for the charge limit: the daemon goes by the lower of this and the kernel's own
                val level = app.getSystemService(BatteryManager::class.java).getIntProperty(BatteryManager.BATTERY_PROPERTY_CAPACITY)
                if (level in 0..100) Daemon.battery(level)
            }
            Bg.guard("keep-alive: send") { broadcast(Envelope.newBuilder().setKeepAlive(KeepAlive.newBuilder().setN(++kaN))) }
            main.postDelayed(this, KEEPALIVE_MS)
        }
    }

    @SuppressLint("MissingPermission")
    private fun status(): HostStatus {
        val bm = app.getSystemService(BatteryManager::class.java)
        val tm = app.getSystemService(TelephonyManager::class.java)
        val b = HostStatus.newBuilder()
            .setBatteryPercent(bm.getIntProperty(BatteryManager.BATTERY_PROPERTY_CAPACITY))
            .setCharging(bm.isCharging)
            .setSignalLevel(tm.signalStrength?.level ?: 0)
            .setVoiceTier(if (VoiceGate.fullVoice) HostStatus.VoiceTier.FULL_VOICE else HostStatus.VoiceTier.BASIC)
            .setVoice(VoiceGate.status())
        val hs = Hotspot.info(app)
        b.setHotspotOn(hs.on).setHotspot(hs)
        b.addAllSims(Sims.status(app))
        b.setBox(dev.simrelay.protocol.v1.Box.newBuilder()
            .setOn(Box.on).setSuspended(Box.pausedNow).setSuspendedUntilMs(if (Box.pausedNow) Box.suspendedUntil else 0)
            .setChargeLimit(Box.chargeLimit).setChargeLimitSupported(Box.chargeSupported)
            .setCallScreenHidden(Box.callScreenHidden()))
        b.setRemote(Remote.newBuilder().setEnabled(RemoteLink.enabled).setOnline(RemoteLink.online))
        b.setMobileData(MobileData.isOn(app))
        b.setAirplaneMode(Airplane.isOn(app))
        b.setHostWifi(HostWifi.status())
        b.setUplink(uplink(b.simsList))
        Push.keyId()?.let { b.setPushKeyId(com.google.protobuf.ByteString.copyFrom(it)) }
        b.setUpdate(Updater.status())
        return b.build()
    }
}

object BuildConfigInfo {
    fun version(ctx: Context): String =
        runCatching { ctx.packageManager.getPackageInfo(ctx.packageName, 0).versionName }.getOrNull() ?: "?"
}
