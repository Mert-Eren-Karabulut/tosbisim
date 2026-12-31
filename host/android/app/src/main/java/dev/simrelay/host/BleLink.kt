// SIM Relay host. Copyright (C) 2026 SIM Relay authors. GPL-3.0-or-later.
package dev.simrelay.host

import android.Manifest
import android.annotation.SuppressLint
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothGatt
import android.bluetooth.BluetoothGattCharacteristic
import android.bluetooth.BluetoothGattDescriptor
import android.bluetooth.BluetoothGattServer
import android.bluetooth.BluetoothGattServerCallback
import android.bluetooth.BluetoothGattService
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothProfile
import android.bluetooth.BluetoothStatusCodes
import android.bluetooth.le.AdvertisingSet
import android.bluetooth.le.AdvertisingSetCallback
import android.bluetooth.le.AdvertisingSetParameters
import android.bluetooth.le.AdvertiseData
import android.content.Context
import android.os.Handler
import android.os.Looper
import android.os.ParcelUuid
import android.util.Log
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap

/** Length-prefixed frames over a byte stream (protocol/README.md): [u16 LE length][payload]. */
object Framing {
    const val MAX_FRAME = 4096

    fun frame(payload: ByteArray): ByteArray {
        require(payload.size <= MAX_FRAME) { "frame too large: ${payload.size}" }
        return byteArrayOf((payload.size and 0xff).toByte(), (payload.size shr 8).toByte()) + payload
    }

    class Reader {
        private var buf = ByteArray(0)

        /** Feed received bytes, get every complete frame. Returns null on a corrupt stream. */
        fun feed(bytes: ByteArray): List<ByteArray>? {
            buf += bytes
            val out = ArrayList<ByteArray>()
            while (buf.size >= 2) {
                val len = (buf[0].toInt() and 0xff) or ((buf[1].toInt() and 0xff) shl 8)
                if (len > MAX_FRAME) { buf = ByteArray(0); return null }
                if (buf.size < 2 + len) break
                out += buf.copyOfRange(2, 2 + len)
                buf = buf.copyOfRange(2 + len, buf.size)
            }
            return out
        }
    }
}

/**
 * BLE peripheral side of the control channel (protocol/README.md). Lessons from the M1 spike:
 * restart advertising after a real disconnect; verify DISCONNECTED against the stack (a short duplicate
 * connection produced a false one); persist CCCD state for bonded clients; one notification in flight
 * per device (Android drops the rest), so frames are chunked to MTU-3 and queued.
 */
@SuppressLint("MissingPermission") // runtime permissions are granted by the Magisk module (headless host)
class BleLink(
    private val ctx: Context,
    private val onFrame: (BluetoothDevice, ByteArray) -> Unit,
    private val onLink: (BluetoothDevice, Boolean) -> Unit,
    private val pairable: () -> Boolean = { false },
) {
    companion object {
        /** adb debug (AUDIO_LEAN --ez slow true): calls stay on the idle connection interval, to measure a slow link. */
        @Volatile var slowForced = false
        /** The link's connection interval as Android last reported it (ms; 0 = not yet). */
        @Volatile var lastIntervalMs = 0.0
        /** The interval the last call ran on: read as the call ends, before the idle rate is asked back (call_audio_poor). */
        @Volatile var callIntervalMs = 0.0
        /** What asking for a call's fast rate came to ("asked", "new client role", "client role replaced", "no client role"). */
        @Volatile var fastAsk = ""

        /** Advertised instead of [SERVICE] while the host is ready to pair; the iPhone's Add host sheet looks for it
         *  only. (A manufacturer-data mark under company 0xFFFF was ignored by iOS's sheet, 19 Oct.) */
        val PAIR_SERVICE: UUID = UUID.fromString("0e9c0002-0971-48af-ba0b-2c5c254faec0")
        private const val TAG = "SimRelayHost"
        val SERVICE: UUID = UUID.fromString("0e9c0001-0971-48af-ba0b-2c5c254faec0")
        val CTRL_TX: UUID = UUID.fromString("0e9c0002-0971-48af-ba0b-2c5c254faec0")
        val CTRL_RX: UUID = UUID.fromString("0e9c0003-0971-48af-ba0b-2c5c254faec0")
        val AUDIO_PSM: UUID = UUID.fromString("0e9c0004-0971-48af-ba0b-2c5c254faec0")
        val CCCD: UUID = UUID.fromString("00002902-0000-1000-8000-00805f9b34fb")
        /** A service that only exists to change the table ([tellServicesChanged]); nothing reads it. */
        val CHANGED: UUID = UUID.fromString("0e9c00fe-0971-48af-ba0b-2c5c254faec0")
    }

    private val main = Handler(Looper.getMainLooper())
    private val bt = ctx.getSystemService(BluetoothManager::class.java)
    private val prefs = ctx.getSharedPreferences("ble", Context.MODE_PRIVATE)
    private var gatt: BluetoothGattServer? = null
    private lateinit var tx: BluetoothGattCharacteristic
    private val readers = ConcurrentHashMap<String, Framing.Reader>()
    private val mtu = ConcurrentHashMap<String, Int>()
    private val queues = ConcurrentHashMap<String, ArrayDeque<ByteArray>>()
    private val inFlight = ConcurrentHashMap<String, Boolean>()
    private val notifyFails = ConcurrentHashMap<String, Int>()
    private val up = ConcurrentHashMap<String, BluetoothDevice>()     // links Android told us came up and not yet that they ended
    @Volatile var audioPsm = 0
    private val ATT_UNLIKELY = 0x0e               // the attribute protocol's "unlikely error": the request is fine, we cannot serve it now

    /**
     * A host without Bluetooth is unreachable near its iPhone, so it doesn't stay off: switched off by someone,
     * airplane mode or an OEM power saver, it comes back on after 10 s (as root; at most every 30 s). Our own reset
     * turns it back on within 2 s, so this only acts when nobody else will (audit, 19 Oct).
     */
    private var lastRadioKick = 0L
    private fun radioBack() { main.removeCallbacks(radioCheck); main.postDelayed(radioCheck, 10_000) }
    private val radioCheck: Runnable = Runnable {
        if (bt.adapter?.isEnabled == true) return@Runnable
        val now = android.os.SystemClock.elapsedRealtime()
        if (now - lastRadioKick < 30_000) { radioBack(); return@Runnable }
        lastRadioKick = now
        Log.i(TAG, "Bluetooth is off: switching it back on")
        Root.background("svc bluetooth enable")
        radioBack()                                    // checks again; the 30 s limit paces it
    }

    /**
     * Android 12+: without its Bluetooth permissions every GATT call throws. The module grants them at boot, but
     * TosbiSim's data cleared in Settings resets them: the service crashed at start, Android gave up after two
     * crashes, and the module's watchdog saw the process alive (its other parts), so the host stayed dead until
     * someone opened its screen (J7 Prime, 5 Nov 2026). Now the GATT service waits for them; self-repair grants them.
     */
    fun allowed(): Boolean = android.os.Build.VERSION.SDK_INT < 31 ||
        Onboarding.missing(ctx, listOf(Manifest.permission.BLUETOOTH_CONNECT, Manifest.permission.BLUETOOTH_ADVERTISE)).isEmpty()
    private var waitingPermission = false
    private val permissionCheck: Runnable = Runnable { if (gatt == null) start() }

    /** GATT service + advertising; with the radio off (left off, or mid-toggle) STATE_ON calls this again. */
    fun start() {
        if (!radioWatch) {
            radioWatch = true
            ctx.registerReceiver(radioReceiver, android.content.IntentFilter(android.bluetooth.BluetoothAdapter.ACTION_STATE_CHANGED))
        }
        if (!allowed()) {
            if (!waitingPermission) { waitingPermission = true; Log.w(TAG, "no Bluetooth permission: GATT service waits for self-repair") }
            Onboarding.selfHeal(ctx)                       // grants it as root now (then on its own back-off)
            main.removeCallbacks(permissionCheck); main.postDelayed(permissionCheck, 5_000)
            return
        }
        if (waitingPermission) { waitingPermission = false; Log.i(TAG, "Bluetooth permission back: starting the GATT service") }
        if (bt.adapter?.isEnabled != true) { Log.w(TAG, "Bluetooth is off: GATT service waits for it"); radioBack(); return }
        val service = BluetoothGattService(SERVICE, BluetoothGattService.SERVICE_TYPE_PRIMARY)
        tx = BluetoothGattCharacteristic(CTRL_TX, BluetoothGattCharacteristic.PROPERTY_NOTIFY,
            BluetoothGattCharacteristic.PERMISSION_READ_ENCRYPTED).apply {
            addDescriptor(BluetoothGattDescriptor(CCCD,
                BluetoothGattDescriptor.PERMISSION_READ_ENCRYPTED or BluetoothGattDescriptor.PERMISSION_WRITE_ENCRYPTED))
        }
        service.addCharacteristic(tx)
        service.addCharacteristic(BluetoothGattCharacteristic(CTRL_RX, BluetoothGattCharacteristic.PROPERTY_WRITE,
            BluetoothGattCharacteristic.PERMISSION_WRITE_ENCRYPTED))
        service.addCharacteristic(BluetoothGattCharacteristic(AUDIO_PSM, BluetoothGattCharacteristic.PROPERTY_READ,
            BluetoothGattCharacteristic.PERMISSION_READ_ENCRYPTED))
        val server = bt.openGattServer(ctx, callback) ?: run { Log.w(TAG, "GATT server unavailable (radio turning off?)"); return }
        server.addService(service)
        gatt = server
        advertise()
    }

    /**
     * Bluetooth switched off and on (our own link reset after a restart, the user, the stack): Android drops our GATT
     * service and advertising with the radio, and nothing brought them back, so the host stayed deaf until the app
     * restarted (19 Oct). Rebuild on STATE_ON; per-link state is stale after STATE_OFF.
     */
    @Volatile private var radioWatch = false
    private val radioReceiver = object : android.content.BroadcastReceiver() {
        override fun onReceive(c: android.content.Context, i: android.content.Intent) {
            when (i.getIntExtra(android.bluetooth.BluetoothAdapter.EXTRA_STATE, -1)) {
                android.bluetooth.BluetoothAdapter.STATE_TURNING_OFF -> main.post {
                    Log.i(TAG, "Bluetooth turning off: GATT server down")
                    PairWatch.bluetoothWentDown()
                    runCatching { gatt?.close() }; gatt = null; serviceHandle = 0
                    // Every link ends with the radio, and with the server closed nobody tells us: the phone stayed
                    // "served" here, so when it came back and nothing it sent arrived, the host never asked for a
                    // Hello and took none of a silent link's steps (seen on the emulator rig, 21 Nov 2026)
                    val ended = up.values.toList(); up.clear()
                    ended.forEach { runCatching { onLink(it, false) } }
                    advSet = null; registered = false; starting = false; replacing = false; enableTries = 0; failures = 0; advDisabled = false   // the radio drops it
                    advStatus = null
                    readers.clear(); queues.clear(); inFlight.clear(); mtu.clear(); notifyFails.clear()
                    dropClients()
                }
                android.bluetooth.BluetoothAdapter.STATE_OFF -> radioBack()
                android.bluetooth.BluetoothAdapter.STATE_ON -> main.post {
                    if (gatt != null) return@post
                    Log.i(TAG, "Bluetooth on again: rebuilding the GATT service and advertising")
                    start()
                }
            }
        }
    }

    fun stop() {
        runCatching { bt.adapter.bluetoothLeAdvertiser.stopAdvertisingSet(advCallback) }
        advSet = null; registered = false; starting = false; replacing = false
        gatt?.close()
        gatt = null
    }

    /** Devices the stack reports connected that have subscribed to CTRL_TX (now or in an earlier connection). */
    fun subscribers(): List<BluetoothDevice> {
        if (gatt == null) return emptyList()           // no service (radio off, or no permission: the stack would throw)
        return bt.getConnectedDevices(BluetoothProfile.GATT).filter { it.address in subscribed() }
    }

    fun send(device: BluetoothDevice, payload: ByteArray) {
        val bytes = Framing.frame(payload)
        // ATT caps an attribute value at 512 bytes: a 514-byte chunk (MTU 517) reached iOS 2 bytes short and broke
        // every message longer than one chunk ("corrupt stream", 18 Oct: the status with update notes).
        val chunk = minOf((mtu[device.address] ?: 23) - 3, 512)
        val q = queues.getOrPut(device.address) { ArrayDeque() }
        synchronized(q) { for (i in bytes.indices step chunk) q.addLast(bytes.copyOfRange(i, minOf(i + chunk, bytes.size))) }
        pump(device)
    }

    fun disconnect(device: BluetoothDevice) { gatt?.cancelConnection(device) }

    /** Links that are already up (they outlive an app restart: the Bluetooth stack keeps the connection). */
    @SuppressLint("MissingPermission")
    fun connectedDevices(): List<BluetoothDevice> = runCatching { bt.getConnectedDevices(BluetoothProfile.GATT_SERVER) }.getOrDefault(emptyList())

    // ---- Connection interval for calls ----
    // As the peripheral, Android can only ask for a faster link through a GATT *client* on the same ACL link
    // (BluetoothGatt.requestConnectionPriority). HIGH asks for ~11.25-15 ms; iOS grants within its own rules
    // (15 ms steps). A short interval cuts audio transit time and burstiness; BALANCED saves battery when idle.
    private val clients = ConcurrentHashMap<String, BluetoothGatt>()
    @Volatile private var wantHigh = false
    /**
     * Phones whose client role here was made for an earlier link: the phone has begun a new link and Android told this
     * app nothing of it. A Redmi Note 8 Pro (Android 11) whose iPhone lost the link and had it back 1.2 s later
     * (29 Dec 2026, 08:33: "link down Unknown error", "link up" in the iPhone's log) got no disconnect and no connect,
     * for its server or for its client role: only the new link's radio mode, the phone's MTU exchange and its
     * subscription. The client role of the old link stayed, so none was made, and no MTU request went out on the new
     * link: the one thing that makes a MediaTek chip send long radio packets ([askLongPackets]). The link ran at the
     * call's fast rate (15 ms, the old role's request still worked) and at 27-byte packets: the iPhone got 22 to 36
     * of 50 frames a half-second at -42 to -74 dBm in every call until the next announced link nine hours later (four
     * calls, all moved to the internet), where every call on a link with a client role of its own stayed on Bluetooth
     * (fifteen calls of 27 to 29 Dec). Four such links in that host's log in four days (27 to 30 Dec 2026), 7 of 151 in all.
     *
     * A phone exchanges the MTU once per link, as the link begins, before it subscribes: on an announced link no
     * client role exists yet at that moment (it is made at the subscription). One that does exist is the old link's.
     */
    private val staleClient: MutableSet<String> = ConcurrentHashMap.newKeySet()
    /** Disconnects ignored because the stack still listed the link: looked at again when our client role goes. */
    private val ignoredDown: MutableSet<String> = ConcurrentHashMap.newKeySet()

    /** A call is up: the link's signal is looked at every 5 s ([LinkSignal]; the answer comes to the client role). */
    @Volatile private var calling = false
    private val signalLook = object : Runnable {
        override fun run() {
            if (!calling) return
            for (g in clients.values) runCatching { g.readRemoteRssi() }
            // ... and this phone's mobile network beside it: a call over the internet rides on that ([MobileSignal])
            MobileSignal.look(ctx)?.let { Log.i(TAG, it) }
            main.postDelayed(this, 5_000)
        }
    }

    fun setCallPriority(asked: Boolean) {
        if (calling != asked) {
            calling = asked
            main.removeCallbacks(signalLook)
            if (asked) main.postDelayed(signalLook, 1_000)
        }
        val high = asked && !slowForced
        if (wantHigh == high) return
        if (!high) callIntervalMs = lastIntervalMs       // the call's own rate: the idle one is asked back right below
        wantHigh = high
        for (d in subscribers()) {
            applyPriority(d)
            // A call starts: its numbers say what the link runs on
            if (high) runCatching { gatt?.readPhy(d) }
        }
    }

    /**
     * Ask the link for the host's radio mode ([LinkRadio.mask]). A change comes to onPhyUpdate; not every stack passes
     * that on, and no change means no word at all, so the mode is read once the exchange has had its time.
     */
    private fun askPhy(d: BluetoothDevice, why: String) {
        val m = LinkRadio.mask
        LinkRadio.asked(m, why)
        runCatching { gatt?.setPreferredPhy(d, m, m, BluetoothDevice.PHY_OPTION_NO_PREFERRED) }
            .onFailure { Log.w(TAG, "BLE radio mode: asking failed: $it") }
        main.postDelayed({ runCatching { gatt?.readPhy(d) } }, 2_000)
    }

    /**
     * Long radio packets for the link, asked through the one door an app has: an MTU request on its client role.
     *
     * A Bluetooth LE link starts with radio packets of 27 bytes, and a frame of call audio with its headers is 30 to
     * 45: two packets each. The length grows only when a chip is told to (LE Set Data Length), and Android's Bluetooth
     * tells it at one moment alone, when an MTU exchange ends: on Android 14 and later, with the MTU an app on this
     * phone asked for, and 27 bytes when none did (gatt_cl.cc: max_user_mtu). Most chips lengthen their packets
     * anyway, at the other side's request. MediaTek's do not: they stay at what their own host last told them (the
     * same finding in Linux, "Bluetooth: request LE data length for MT7922", Nov 2026). A Redmi Note 8 Pro's chip says
     * it can send 251 bytes, starts every link at 27, and went to 251 within 60 ms of its Android 11 asking (9 Dec
     * 2026, read from its HCI log); the same phone on Android 15 and a Galaxy A13 on Android 14 were only ever seen
     * asking for 27, and their owners' phones got 52 to 72% of a call's audio.
     *
     * So this app asks: the largest MTU, once per client role. The stack then asks the chip for up to 251 bytes on
     * every Android version (11 to 13: at the end of the exchange; 14 and later: for the MTU asked here), and a later
     * request for less is not passed on. On a link that has long packets already nothing changes.
     */
    private fun askLongPackets(g: BluetoothGatt) {
        val ok = runCatching { g.requestMtu(517) }.getOrDefault(false)
        if (!ok) Log.w(TAG, "client role: the MTU request for long radio packets was refused")
        // A request that gets no answer has told the chip nothing. One host in the reports of 28 Nov to 15 Dec 2026
        // never got one: a Galaxy A31 (MediaTek, Android 12), three client roles up and no "client role: MTU" after
        // any, where every other host had its answer within the second; and that is the host whose phone gets about
        // 60 of a call's 100 frames a second at any signal as soon as the caller speaks (-26 to -68 dBm; 2 800 bytes
        // a second of speech against what 27-byte packets carry). Then the chip is asked the other way Android has:
        // the socket service's own request for the chip's longest packets, as root ([RootBt.longPackets])
        // One look per client role, and an answer once had stays had: a role that comes up twice within milliseconds
        // (most links: "client role up" at 16:52:33.977 and .989 on a Redmi Note 9 Pro, 16 Dec 2026) had two looks,
        // the first took the answer away and the second found none: 0.12.65 then asked the socket service on hosts
        // whose request had been answered within 10 ms, and said "no MTU answer" of them (four hosts that day)
        // 10 s, not 3: the request waits behind Android's own reading of the phone's services on a new client role,
        // and a Redmi Note 8 Pro's answers came 0.1 to 8.5 s after "client role up" (106 links, 19 Nov to 31 Dec 2026,
        // 48 of them later than 3 s, typically 2.8 s): hosts with an answer on its way asked the socket service too
        // and reported "no MTU answer" (six hosts in the first two days of 0.12.68)
        if (mtuAnswered.putIfAbsent(g, false) != null) return
        main.postDelayed({
            if (clients.values.none { it === g } || mtuAnswered[g] != false) return@postDelayed
            val mac = g.device.address
            Thread({
                val r = RootBt.longPackets(ctx, mac)
                Log.i(TAG, "client role: ${if (ok) "no answer to" else "no"} MTU request after 10 s: the chip asked for long radio packets through the socket service -> $r")
                Diag.event("long_packets_asked", org.json.JSONObject().put("what", r.substringBefore(':').take(60))
                    .put("why", if (ok) "no MTU answer" else "MTU request refused"), withLog = false, onceFor = Diag.version())
            }, "long-packets").apply { isDaemon = true }.start()
        }, 10_000)
    }
    private val mtuAnswered = ConcurrentHashMap<BluetoothGatt, Boolean>()

    private fun applyPriority(d: BluetoothDevice) {
        val prio = if (wantHigh) BluetoothGatt.CONNECTION_PRIORITY_HIGH else BluetoothGatt.CONNECTION_PRIORITY_BALANCED
        val existing = clients[d.address]
        var dead: BluetoothGatt? = null
        if (existing != null && staleClient.remove(d.address)) {
            // The old link's role ([staleClient]): its requests for the rate still work, but this link has had no
            // request for long radio packets. A new role asks both as it comes up; the old one is closed after it
            // stands, as a dead one is (below)
            Log.i(TAG, "client role of the earlier link replaced")
            clients.remove(d.address, existing)
            dead = existing
            if (wantHigh) fastAsk = "client role replaced"
            Diag.event("link_replaced_unannounced", org.json.JSONObject().put("what", "client role replaced"), withLog = false, onceFor = Diag.version())
        } else if (existing != null) {
            val ok = runCatching { existing.requestConnectionPriority(prio) }.getOrDefault(false)
            Log.i(TAG, "connection priority ${if (wantHigh) "HIGH" else "BALANCED"} -> $ok")
            if (ok) { if (wantHigh) fastAsk = "asked"; return }
            // Refused: Android only says no when this client role is gone on its side. Bluetooth restarted since it
            // was made (the host's own reset of a silent link, the user, the stack) and no disconnect ever reached it,
            // so it sat here and every later call ran on the idle rate: 45 ms with a Galaxy S23 Ultra, a third of each
            // half-second's audio late on both sides (a Redmi Note 10 Pro, 28 Nov 2026). A new one takes its place.
            Log.w(TAG, "connection priority: the client role is dead (Bluetooth restarted since): a new one")
            clients.remove(d.address, existing)
            dead = existing                                   // closed once the new one stands (below)
            if (wantHigh) fastAsk = "client role replaced"
        } else if (wantHigh) fastAsk = "new client role"
        // First use: attach a client role to the existing link; request priority once connected.
        // null while the Bluetooth service restarts (a call ringing then crashed the host: audit, 19 Oct)
        val g = runCatching { d.connectGatt(ctx, false, object : android.bluetooth.BluetoothGattCallback() {
            override fun onConnectionStateChange(g: BluetoothGatt, status: Int, newState: Int) {
                if (newState == BluetoothProfile.STATE_CONNECTED) {
                    val p = if (wantHigh) BluetoothGatt.CONNECTION_PRIORITY_HIGH else BluetoothGatt.CONNECTION_PRIORITY_BALANCED
                    Log.i(TAG, "client role up; connection priority ${if (wantHigh) "HIGH" else "BALANCED"} -> ${g.requestConnectionPriority(p)}")
                    askLongPackets(g)
                } else if (newState == BluetoothProfile.STATE_DISCONNECTED) {
                    if (clients.remove(d.address, g)) staleClient.remove(d.address)
                    mtuAnswered.remove(g); g.close()
                    // Our own client role was what kept the link listed: the iPhone's disconnect was real. Ignored, it left
                    // the host serving a dead link, advertising off and the iPhone in the room unserved (5 times, 20-24
                    // Oct 2026, after calls)
                    if (ignoredDown.remove(d.address) && bt.getConnectedDevices(BluetoothProfile.GATT).none { it.address == d.address }) {
                        Log.i(TAG, "BLE ${d.address}: down after all (our client role was holding the link)")
                        linkDown(d)
                    }
                }
            }
            override fun onMtuChanged(g: BluetoothGatt, mtu: Int, status: Int) {
                mtuAnswered[g] = true
                Log.i(TAG, "client role: MTU $mtu (status $status): this phone's Bluetooth has asked its chip for long radio packets")
            }
            override fun onReadRemoteRssi(g: BluetoothGatt, rssi: Int, status: Int) {
                if (status == BluetoothGatt.GATT_SUCCESS) LinkSignal.seen(rssi)?.let { Log.i(TAG, it) }
            }
            // Hidden in the SDK stubs but invoked by the framework (same signature = override at runtime).
            @Suppress("unused")
            fun onConnectionUpdated(g: BluetoothGatt, interval: Int, latency: Int, timeout: Int, status: Int) {
                Log.i(TAG, "BLE connection updated: interval ${interval * 1.25} ms, latency $latency, timeout ${timeout * 10} ms, status $status")
                if (status == BluetoothGatt.GATT_SUCCESS) lastIntervalMs = interval * 1.25
            }
        }, BluetoothDevice.TRANSPORT_LE) }.getOrNull()
        if (g != null) clients[d.address] = g else { Log.w(TAG, "connection priority: no GATT client right now"); if (wantHigh) fastAsk = "no client role" }
        dead?.let { mtuAnswered.remove(it); runCatching { it.close() } }
    }

    /**
     * adb debug ([HostService] LINK_TEST): take each subscribed phone's client role for an earlier link's and replace
     * it, as an unannounced new link does. The log then has "client role of the earlier link replaced", "client role
     * up" and the MTU answer. On a link that is not new this asks the phone for the MTU a second time.
     */
    fun debugReplaceRoles() {
        val ds = subscribers()
        Log.i(TAG, "LINK_TEST: ${ds.size} subscribed phone(s), ${clients.size} client role(s)")
        for (d in ds) if (clients[d.address] != null) { staleClient.add(d.address); applyPriority(d) }
    }

    /** Bluetooth goes off: every client role dies with the stack and is told nothing, so none may be kept for the next link. */
    private fun dropClients() {
        val gone = clients.values.toList(); clients.clear(); mtuAnswered.clear(); staleClient.clear()
        gone.forEach { runCatching { it.close() } }
        if (gone.isNotEmpty()) Log.i(TAG, "Bluetooth turning off: ${gone.size} client role(s) dropped")
    }

    private fun pump(device: BluetoothDevice) {
        val q = queues[device.address] ?: return
        synchronized(q) {
            if (inFlight[device.address] == true) return
            val chunk = q.removeFirstOrNull() ?: return
            inFlight[device.address] = true
            val rc = notify(device, chunk)
            if (rc != BluetoothStatusCodes.SUCCESS) {
                val n = (notifyFails[device.address] ?: 0) + 1
                inFlight[device.address] = false
                if (n > 100) {                       // ~5 s: the link is gone; its next Hello replays the state
                    Log.w(TAG, "notify to ${device.address} keeps failing (rc=$rc): dropping ${q.size + 1} queued frames")
                    q.clear(); notifyFails.remove(device.address)
                    return
                }
                if (n == 1 || n % 20 == 0) Log.w(TAG, "notify to ${device.address} rc=$rc, retrying (#$n)")
                notifyFails[device.address] = n
                q.addFirst(chunk)
                main.postDelayed({ pump(device) }, 50)
            } else notifyFails.remove(device.address)
        }
    }

    /** notifyCharacteristicChanged(device, char, confirm, value) is API 33; Android 11-12 set the value first. */
    @SuppressLint("MissingPermission")
    @Suppress("DEPRECATION")
    private fun notify(device: BluetoothDevice, chunk: ByteArray): Int? {
        val g = gatt ?: return null
        if (android.os.Build.VERSION.SDK_INT >= 33) return g.notifyCharacteristicChanged(device, tx, false, chunk)
        tx.value = chunk
        return if (g.notifyCharacteristicChanged(device, tx, false)) BluetoothStatusCodes.SUCCESS else -1
    }

    private fun subscribed(): Set<String> = prefs.getStringSet("cccd", emptySet()) ?: emptySet()

    private fun setSubscribed(address: String, on: Boolean) {
        val s = subscribed().toMutableSet()
        if (on) s.add(address) else s.remove(address)
        prefs.edit().putStringSet("cccd", s).apply()
    }

    private fun resetStream(address: String) {
        readers.remove(address)
        if (bt.getConnectedDevices(BluetoothProfile.GATT).none { it.address == address }) mtu.remove(address)
        queues[address]?.let { synchronized(it) { it.clear() } }
        inFlight.remove(address)
    }

    private fun linkDown(d: BluetoothDevice) {
        up.remove(d.address)
        resetStream(d.address)
        onLink(d, false)
        restartAdvertising()
    }

    /** Our GATT service is registered: notifications can reach clients from now on. */
    var onServiceReady: (() -> Unit)? = null

    /** A phone's link came up (before it subscribes or says anything). */
    var onConnected: ((BluetoothDevice) -> Unit)? = null

    /**
     * Where our service sits in the phone's table of Bluetooth services (its first attribute handle; 0: not added yet).
     * Android gives a service the next free place each time it is added: after a Bluetooth restart or a restart of this
     * app that can be another place than before, depending on which other apps registered theirs first. A phone that
     * paired keeps a copy of the table and writes by place.
     */
    @Volatile var serviceHandle = 0
        private set

    /** [serviceHandle] when the paired phone last said Hello over Bluetooth (0: never): Relay keeps it. */
    var handleAtHello: Int
        get() = prefs.getInt("handle_at_hello", 0)
        set(v) { if (v != handleAtHello) prefs.edit().putInt("handle_at_hello", v).apply() }

    /**
     * Tell every connected phone that our table of services changed, so it reads the table again instead of using its
     * copy: Android sends Bluetooth's "Service Changed" to connected phones whenever a service is added or removed, so
     * a service of no other use is added, or taken away if an earlier telling left it there. Ours keeps its place
     * either way.
     *
     * For a paired phone whose link is up and silent: on 21 Nov 2026 an iPhone connected 26 min after its host's
     * Bluetooth had restarted, subscribed and said Hello, and neither reached this app; the iPhone's log has "Writing is
     * not permitted" for the Hello. This app refuses no write. What fits is that the iPhone wrote to places that were
     * no longer ours, from a copy of the table made before the restart (not proven: no log had the places, which is
     * why they are logged now). The same silence followed host updates and the host's own Bluetooth reset on a Redmi
     * Note 9 Pro (11 and 12 Nov 2026). On the emulator rig a connected Android phone got the notice and read the
     * table again (21 Nov 2026); what an iPhone does with it is only known from real pairs (link_recovered).
     */
    fun tellServicesChanged(): Boolean {
        val g = gatt ?: return false
        return runCatching {
            val there = g.getService(CHANGED)
            if (there != null) g.removeService(there)
            else g.addService(BluetoothGattService(CHANGED, BluetoothGattService.SERVICE_TYPE_PRIMARY).apply {
                addCharacteristic(BluetoothGattCharacteristic(CHANGED, BluetoothGattCharacteristic.PROPERTY_READ, BluetoothGattCharacteristic.PERMISSION_READ))
            })
        }.onFailure { Log.w(TAG, "telling phones the services changed failed: $it") }.getOrDefault(false)
    }

    private val callback = object : BluetoothGattServerCallback() {
        override fun onServiceAdded(status: Int, service: BluetoothGattService) {
            if (service.uuid == CHANGED) return                           // [tellServicesChanged]: not ours to announce
            if (status == BluetoothGatt.GATT_SUCCESS) serviceHandle = service.instanceId
            val before = handleAtHello
            Log.i(TAG, "GATT service added status=$status" + if (status != BluetoothGatt.GATT_SUCCESS) "" else
                " at place ${service.instanceId}" + if (before != 0 && before != service.instanceId) " (the phone last said Hello with it at $before)" else "")
            if (status == BluetoothGatt.GATT_SUCCESS) main.post { onServiceReady?.invoke() }
        }

        override fun onConnectionStateChange(device: BluetoothDevice, status: Int, newState: Int) {
            if (newState == BluetoothProfile.STATE_CONNECTED) {
                Log.i(TAG, "BLE connected ${device.address} bond=${device.bondState}")
                PairWatch.note(device.address, "control link up, bond ${PairWatch.bondName(device.bondState)}")
                up[device.address] = device
                ignoredDown.remove(device.address)
                resetStream(device.address)
                LinkRadio.linkUp()
                askPhy(device, "connected")
                main.post { onConnected?.invoke(device) }
                return
            }
            // A false DISCONNECTED comes from a short duplicate connection while the real link stays up (M1 spike)
            val stillUp = bt.getConnectedDevices(BluetoothProfile.GATT).any { it.address == device.address }
            Log.i(TAG, "BLE disconnected ${device.address} status=$status (stack says ${if (stillUp) "STILL UP, ignored" else "down"})")
            PairWatch.note(device.address, "control link down (status $status${if (stillUp) ", Android says the phone is still connected" else ""})")
            if (stillUp) { ignoredDown.add(device.address); return }
            ignoredDown.remove(device.address)
            linkDown(device)
        }

        // Hidden in the SDK stubs but invoked by the framework: the link's actual connection parameters.
        @Suppress("unused")
        fun onConnectionUpdated(device: BluetoothDevice, interval: Int, latency: Int, timeout: Int, status: Int) {
            Log.i(TAG, "BLE link ${device.address}: interval ${interval * 1.25} ms, latency $latency, timeout ${timeout * 10} ms (status $status)")
            if (status == BluetoothGatt.GATT_SUCCESS) lastIntervalMs = interval * 1.25
        }

        // The link's radio mode, after a change and when read (askPhy, a call's start): a call's numbers say it
        override fun onPhyUpdate(device: BluetoothDevice, txPhy: Int, rxPhy: Int, status: Int) = LinkRadio.seen(txPhy, rxPhy, status, "changed")
        override fun onPhyRead(device: BluetoothDevice, txPhy: Int, rxPhy: Int, status: Int) = LinkRadio.seen(txPhy, rxPhy, status, "read")

        override fun onMtuChanged(device: BluetoothDevice, m: Int) {
            mtu[device.address] = m
            Log.i(TAG, "mtu ${device.address} = $m")
            // The phone's MTU exchange is how a link begins. A client role already here is the last link's, and
            // Android said nothing of the change: a fresh one is made as the phone subscribes ([staleClient])
            if (clients[device.address] != null && staleClient.add(device.address))
                Log.w(TAG, "a new link from ${device.address} that Android did not announce: its client role is the old link's, a new one at the subscription")
        }

        override fun onDescriptorWriteRequest(device: BluetoothDevice, requestId: Int, d: BluetoothGattDescriptor,
                                              prepared: Boolean, responseNeeded: Boolean, offset: Int, value: ByteArray) {
            if (d.uuid == CCCD) {
                val on = value.isNotEmpty() && value[0].toInt() and 1 == 1
                setSubscribed(device.address, on)
                Log.i(TAG, "CTRL_TX notify=$on for ${device.address}")
                if (on) {
                    resetStream(device.address); onLink(device, true)
                    // Subscribed during a call: the fast interval applies to it too (it was only asked for on a change)
                    // In a call: its fast rate. Always: the client role itself, which asks for long radio packets as it
                    // comes up ([askLongPackets]); before, a link had none until its first call
                    if (wantHigh || clients[device.address] == null || device.address in staleClient) applyPriority(device)
                }
            }
            if (responseNeeded) gatt?.sendResponse(device, requestId, BluetoothGatt.GATT_SUCCESS, 0, null)
        }

        override fun onCharacteristicReadRequest(device: BluetoothDevice, requestId: Int, offset: Int,
                                                 c: BluetoothGattCharacteristic) {
            val psm = audioPsm
            if (c.uuid == AUDIO_PSM && psm == 0) {
                // No audio channel to offer (the listener is not up, or this phone's system refuses it): say so with an
                // error. A channel number of 0 made the iPhone app up to 0.9.19 open channel 0, which iOS answers by
                // ending the app (12 Dec 2026: a call test on a host whose listener was refused); every version of
                // both apps takes a failed read as "no Bluetooth audio for now"
                Log.w(TAG, "the phone asked for the audio channel and there is none: answered with an error")
                gatt?.sendResponse(device, requestId, ATT_UNLIKELY, offset, null)
                return
            }
            val v = if (c.uuid == AUDIO_PSM) byteArrayOf((psm and 0xff).toByte(), (psm shr 8).toByte()) else ByteArray(0)
            gatt?.sendResponse(device, requestId, BluetoothGatt.GATT_SUCCESS, offset, v)
        }

        override fun onCharacteristicWriteRequest(device: BluetoothDevice, requestId: Int, c: BluetoothGattCharacteristic,
                                                  prepared: Boolean, responseNeeded: Boolean, offset: Int, value: ByteArray) {
            if (responseNeeded) gatt?.sendResponse(device, requestId, BluetoothGatt.GATT_SUCCESS, 0, null)
            if (c.uuid != CTRL_RX) return
            val frames = readers.getOrPut(device.address) { Framing.Reader() }.feed(value)
            if (frames == null) { Log.w(TAG, "corrupt stream from ${device.address}, resetting"); readers.remove(device.address); return }
            frames.forEach { onFrame(device, it) }
        }

        override fun onNotificationSent(device: BluetoothDevice, status: Int) {
            if (status != BluetoothGatt.GATT_SUCCESS) Log.w(TAG, "notification to ${device.address} status=$status")
            inFlight[device.address] = false
            pump(device)
        }
    }

    // ---------------------------------------------------------------- advertising

    // One advertising set for the host's life, enabled again after each disconnect. Android gives every new set a
    // new random address; before the iPhone bonds (no shared key to follow address changes), the host it picked in
    // Apple's accessory sheet then vanished at the first disconnect and the iPhone hung at "connecting" (19 Oct).
    //
    // A small state machine on the main thread: at most one start in flight; a set is replaced only after Android
    // confirms the old one stopped (or 2 s pass); each failure kind has its own answer, and none retries every 2 s
    // forever or leaves advertising off for good (audit, 19 Oct).
    @Volatile private var advSet: AdvertisingSet? = null
    private var registered = false               // our callback is attached to a set (started, not yet stopped)
    private var starting = false
    private var replacing = false
    private var enableTries = 0
    private var failures = 0
    private var withName = true                  // the name in the scan response, unless it doesn't fit
    private var advDisabled = false              // the controller can't advertise as we need: reported, not retried
    private val reportedAdv = HashSet<Int>()

    /** Android's last answer to our advertising: null before any (or while Bluetooth is off), ADVERTISE_SUCCESS, or the
     *  failure status. The setup screen shows this, the only real test: we run one advertising set, which every
     *  Bluetooth LE controller can do since Android 8; isMultipleAdvertisementSupported (several sets at once) said
     *  nothing about it and turned away older chips that work (1 Nov 2026). */
    @Volatile var advStatus: Int? = null
        private set

    private val advCallback = object : AdvertisingSetCallback() {
        override fun onAdvertisingSetStarted(set: AdvertisingSet?, txPower: Int, status: Int) {
            starting = false
            advStatus = status
            if (status == ADVERTISE_SUCCESS) { advSet = set; registered = true; failures = 0; enableTries = 0; Log.i(TAG, "advertising"); return }
            failures++
            Log.w(TAG, "advertising failed $status (try $failures)")
            report(status)
            when (status) {
                ADVERTISE_FAILED_DATA_TOO_LARGE -> { withName = false; retry(0) }       // a long Bluetooth name
                ADVERTISE_FAILED_ALREADY_STARTED -> replaceSet()
                ADVERTISE_FAILED_FEATURE_UNSUPPORTED -> { advDisabled = true; Log.e(TAG, "this Bluetooth can't advertise as a host") }
                ADVERTISE_FAILED_TOO_MANY_ADVERTISERS -> retry(60_000)                 // another app holds the only slot
                else -> retry(minOf(60_000L, 2_000L shl minOf(failures, 5)))
            }
        }
        override fun onAdvertisingEnabled(set: AdvertisingSet?, enable: Boolean, status: Int) {
            if (!enable) return
            if (status == ADVERTISE_SUCCESS) { enableTries = 0; advStatus = status; Log.i(TAG, "advertising again (same address)"); return }
            // Right after a disconnect the controller can still refuse (status 18 on the Redmi, 19 Oct): retry the same
            // set a few times (its address is what an unbonded iPhone knows), then replace it.
            enableTries++
            Log.w(TAG, "advertising again failed $status (try $enableTries)")
            if (enableTries < 5) retry(400L * enableTries) else replaceSet()
        }
        override fun onAdvertisingSetStopped(set: AdvertisingSet?) {
            if (advSet === set) advSet = null
            registered = false
            if (replacing) { replacing = false; retry(300) }
        }
    }

    private fun retry(ms: Long) { main.postDelayed({ advertise() }, ms) }

    private fun report(status: Int) {
        if (reportedAdv.add(status)) Diag.event("advertising_failed", org.json.JSONObject().put("what", "status $status")
            .put("multi_adv", bt.adapter?.isMultipleAdvertisementSupported).put("name_bytes", nameBytes()), withLog = false)
    }

    @Suppress("MissingPermission")
    private fun nameBytes(): Int = runCatching { bt.adapter?.name?.toByteArray()?.size ?: 0 }.getOrDefault(0)

    /** [PAIR_SERVICE] while [pairable] (the Add host sheet lists only those), else [SERVICE] (the paired iPhone's
     *  search). The GATT service is [SERVICE] either way. */
    private fun adData(): AdvertiseData =
        AdvertiseData.Builder().addServiceUuid(ParcelUuid(if (pairable()) PAIR_SERVICE else SERVICE)).build()

    /** The phone's name in the scan response when it fits (31 bytes - 2; Android 11/12 count the whole name, and
     *  refuse the set otherwise): nameless, the host still works, the iPhone's sheet shows TosbiSim Host. */
    private fun scanResponse(): AdvertiseData =
        AdvertiseData.Builder().setIncludeDeviceName(withName && nameBytes() <= 29).build()

    /** The pairable state changed: update the running set's data (same set, same address). */
    fun refreshAdvertising() = main.post {
        val set = advSet ?: return@post
        val p = pairable()
        runCatching { set.setAdvertisingData(adData()) }.onSuccess { Log.i(TAG, "advertising: ${if (p) "ready to pair" else "paired"}") }
    }

    /** Drop the set; a new one (new address) starts once Android confirms it stopped, or after 2 s without a word. */
    private fun replaceSet() {
        enableTries = 0
        val adv = bt.adapter?.bluetoothLeAdvertiser
        if (adv == null || !registered) { advSet = null; registered = false; retry(300); return }
        replacing = true
        if (runCatching { adv.stopAdvertisingSet(advCallback) }.isFailure) { replacing = false; advSet = null; registered = false; retry(300); return }
        main.postDelayed({ if (replacing) { replacing = false; advSet = null; registered = false; Log.w(TAG, "advertising: no stop confirmation"); advertise() } }, 2000)
    }

    private fun advertise() {
        if (gatt == null || advDisabled || starting || replacing) return
        val adv = bt.adapter?.bluetoothLeAdvertiser ?: run { Log.w(TAG, "no advertiser: Bluetooth is off"); return }
        advSet?.let { set ->
            if (runCatching { set.enableAdvertising(true, 0, 0) }.isSuccess) return
            advSet = null
        }
        if (registered) { replaceSet(); return }        // a set we lost track of still holds our callback
        val params = AdvertisingSetParameters.Builder()
            .setLegacyMode(true).setConnectable(true).setScannable(true)
            .setInterval(AdvertisingSetParameters.INTERVAL_LOW)
            .setTxPowerLevel(AdvertisingSetParameters.TX_POWER_MEDIUM)
            .build()
        starting = true
        runCatching { adv.startAdvertisingSet(params, adData(), scanResponse(), null, null, advCallback) }.onFailure { e ->
            starting = false
            Log.w(TAG, "advertising: $e")
            when {
                e.message?.contains("too big", ignoreCase = true) == true -> { withName = false; retry(0) }
                e.message?.contains("already associated", ignoreCase = true) == true -> { registered = true; replaceSet() }
                else -> { failures++; retry(minOf(60_000L, 2_000L shl minOf(failures, 5))) }
            }
        }
    }

    /** Connectable advertising stops once a central connects; enable it again after every real disconnect. */
    private fun restartAdvertising() = main.post { advertise() }
}
