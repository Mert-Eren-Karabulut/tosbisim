// SIM Relay host. Copyright (C) 2026 SIM Relay authors. GPL-3.0-or-later.
package dev.simrelay.host

import android.content.Context
import android.net.ConnectivityManager
import android.net.LocalSocket
import android.net.LocalSocketAddress
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.util.Log
import dev.simrelay.protocol.v1.RemoteAudio
import org.json.JSONObject
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.URI
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/**
 * Remote-mode call audio: the daemon's Opus packets <-> sealed UDP through our TURN allocation, bound to the
 * iPhone's relay address (protocol/README.md "Remote mode"). The internet twin of AudioBridge's L2CAP pump.
 *
 * One session at a time: offers run on one thread and carry a generation; a close (or a newer offer) during the
 * 1-3 s of setup wins, so a session can't outlive its call and keep the daemon's single audio client slot busy.
 *
 * A call that starts on the host's Wi-Fi gets a standby (7 Dec 2026): the host asks Android for its mobile network
 * beside the Wi-Fi (the phone's default network and its Wi-Fi are left as they are), makes a second relay over it and
 * tells the phone, which binds that one too. Twice a second the Wi-Fi path is asked whether it is alive ([FailOver]);
 * when it is not, or when Android reports the Wi-Fi gone, the host just starts sending over the standby, and the
 * phone, hearing audio from there, sends there as well. Nothing has to be said at that moment, when the Wi-Fi that
 * carries the control link is the bad one, and nothing of the phone's own network handling is touched. One way: a
 * call never moves back. Without a standby (mobile data off, a phone app from before, the call already on mobile
 * data) a lost path is rebuilt by the phone as before, after its three seconds of silence.
 */
object RemoteCall {
    private const val TAG = "SimRelayHost"
    private const val REFRESH_S = 240L
    private val setup = Bg.single("remote-call")
    private val timers = Executors.newSingleThreadScheduledExecutor()
    private val gen = AtomicInteger()
    @Volatile private var session: Session? = null
    /** The call's audio goes over the internet right now (a hotspot paused for the call comes back: HotspotPause). */
    val active: Boolean get() = session != null

    private class Session(val turn: Turn, val daemon: LocalSocket, val startedAt: Long) {
        @Volatile var alive = true
        @Volatile var rx = 0; @Volatile var tx = 0; @Volatile var bad = 0
        var refresh: java.util.concurrent.ScheduledFuture<*>? = null
        // The standby on mobile data: asked for, ready (the phone was told), and in use
        @Volatile var standby: Turn? = null
        @Volatile var out: Turn = turn                 // where our side of the call is sent
        @Volatile var moved = ""                       // why the audio moved to the standby, "" = it has not
        val failover = FailOver()
        var watch: java.util.concurrent.ScheduledFuture<*>? = null
        var mobile: ConnectivityManager.NetworkCallback? = null
        var cm: ConnectivityManager? = null
        var ticks = 0
        fun close() {
            alive = false
            refresh?.cancel(false)
            watch?.cancel(false)
            mobile?.let { cb -> runCatching { cm?.unregisterNetworkCallback(cb) } }
            mobile = null
            daemon.closeNow()
            val both = listOfNotNull(turn, standby)
            Thread { both.forEach { runCatching { it.close() } } }.start()
        }
    }

    private var creds: JSONObject? = null
    private var credsUntil = 0L

    /** TURN REST credentials, reused until an hour before they expire (saves an HTTPS round trip per call). */
    private fun credentials(ctx: Context, crypto: RemoteCrypto): JSONObject {
        creds?.let { if (System.currentTimeMillis() < credsUntil) return it }
        // The room too (1 Nov 2026 audit): the server may come to give credentials only to rooms in use. Our install
        // id marks the host's side of a call on the admin's Internet calls page.
        val c = Api.postJson("/turn", JSONObject().put("install_id", Api.installId(ctx))
            .put("room_token", RemoteCrypto.hex(crypto.roomToken))) ?: error("no TURN credentials")
        creds = c
        credsUntil = System.currentTimeMillis() + (c.optLong("ttl", 3600) - 3600).coerceAtLeast(60) * 1000
        return c
    }

    /** The iPhone's offer: set up our side and answer with our relay address. [standby]: the phone's app knows the
     *  standby relay (its Hello says protocol 2), so one is made when this call starts on Wi-Fi. */
    fun offer(ctx: Context, crypto: RemoteCrypto, peerIp: String, peerPort: Int, standby: Boolean = false, answer: (RemoteAudio) -> Unit) {
        close("new offer")
        val my = gen.incrementAndGet()
        setup.execute {
            var turn: Turn? = null
            var daemon: LocalSocket? = null
            try {
                val c = credentials(ctx, crypto)
                val url = (0 until c.getJSONArray("urls").length()).map { c.getJSONArray("urls").getString(it) }
                    .first { it.endsWith("transport=udp") }
                val hp = URI(url.substringBefore('?').replace("turn:", "turn://")).let { InetSocketAddress(InetAddress.getByName(it.host), it.port) }
                turn = Turn(hp, c.getString("username"), c.getString("credential"))
                val t0 = System.currentTimeMillis()
                val relay = turn.allocate()
                val peer = InetSocketAddress(InetAddress.getByName(peerIp), peerPort)
                turn.bind(peer)
                check(gen.get() == my) { "superseded during setup" }
                daemon = LocalSocket(LocalSocket.SOCKET_SEQPACKET)
                daemon.connect(LocalSocketAddress("simrelayd-audio", LocalSocketAddress.Namespace.ABSTRACT))
                val s = Session(turn, daemon, System.currentTimeMillis())
                synchronized(this) {
                    check(gen.get() == my) { "superseded during setup" }
                    session = s
                }
                HotspotPause.transportChanged("call audio over the internet")
                CallAudioCheck.internetUsed()
                // Refresh on a timer, not on packet flow: a stalled capture must not let the allocation expire.
                s.refresh = timers.scheduleWithFixedDelay({ if (s.alive) runCatching { s.turn.refresh() } }, REFRESH_S, REFRESH_S, TimeUnit.SECONDS)
                Log.i(TAG, "remote audio: relay ${relay.port} bound to the phone's relay in ${System.currentTimeMillis() - t0} ms")
                answer(RemoteAudio.newBuilder().setRelayIp(relay.address.hostAddress ?: "").setRelayPort(relay.port).build())
                Thread({ pump(s, crypto, answer) }, "remote-audio").start()
                if (standby) runCatching { askForStandby(ctx, s, crypto, hp, c.getString("username"), c.getString("credential"), peer, answer) }
                    .onFailure { e -> Log.w(TAG, "remote audio: no standby: $e") }
            } catch (e: Exception) {
                Log.e(TAG, "remote audio failed: ${e.message ?: e}")
                daemon?.closeNow()
                turn?.let { t -> Thread { runCatching { t.close() } }.start() }
                if (gen.get() == my) answer(RemoteAudio.newBuilder().setClose(true).build())
            }
        }
    }

    private fun pump(s: Session, crypto: RemoteCrypto, answer: (RemoteAudio) -> Unit) {
        var nextLog = System.currentTimeMillis() + 5000
        val buf = ByteArray(512)
        try {
            // Inside the try: a close() racing this start makes the streams throw, and on a raw thread that killed the
            // whole host mid-call (audit, 20 Oct 2026)
            s.turn.start(sink(s, crypto))
            val din = s.daemon.inputStream
            while (s.alive) {
                val n = din.read(buf)
                if (n <= 0) break
                s.out.send(crypto.sealAudio(buf, n))
                s.tx++
                val now = System.currentTimeMillis()
                if (now > nextLog) { nextLog = now + 5000; Log.i(TAG, "remote audio: sent=${s.tx} recv=${s.rx} bad=${s.bad} so far") }
            }
        } catch (_: Exception) {
        } finally {
            synchronized(this) { if (session === s) { session = null } }
            HotspotPause.transportChanged("internet call audio ended")
            if (s.alive) {
                s.close()
                Log.i(TAG, "remote audio closed (daemon side ended): sent=${s.tx} recv=${s.rx} bad=${s.bad}")
                // Tell the iPhone (usually Bluetooth took the daemon's audio slot): closed silently, its side waited 6 s
                // for audio, then rebuilt the path and broke the call's Bluetooth audio (20 Oct 2026)
                answer(RemoteAudio.newBuilder().setClose(true).build())
            }
        }
    }

    /** The phone's audio from either relay to the daemon (one writer at a time: each relay has its reader thread). */
    private fun sink(s: Session, crypto: RemoteCrypto): (ByteArray, Int, Int) -> Unit {
        val out = s.daemon.outputStream
        return { b, off, len ->
            val plain = crypto.openAudio(b.copyOfRange(off, off + len))
            if (plain == null) s.bad++
            else { s.rx++; synchronized(out) { runCatching { out.write(plain) } } }   // SEQPACKET: one write = one datagram
        }
    }

    // ------------------------------------------------------------------ the standby on mobile data

    private fun onWifi(cm: ConnectivityManager): Boolean =
        cm.activeNetwork?.let { cm.getNetworkCapabilities(it) }?.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) == true

    /**
     * This call's audio goes over the host's Wi-Fi: ask Android for the mobile network beside it. When it is there
     * (a second or so with mobile data on; never with it off, and then nothing happens), a second relay is made
     * over it and the phone is told. From then on the Wi-Fi path is watched.
     */
    private fun askForStandby(ctx: Context, s: Session, crypto: RemoteCrypto, server: InetSocketAddress, user: String, pass: String,
                              peer: InetSocketAddress, answer: (RemoteAudio) -> Unit) {
        val cm = ctx.getSystemService(ConnectivityManager::class.java) ?: return
        if (!onWifi(cm)) return                        // already on mobile data: nothing to fall back to
        val cb = object : ConnectivityManager.NetworkCallback() {
            override fun onAvailable(n: Network) {
                if (!s.alive || s.standby != null) return
                Thread({
                    var t: Turn? = null
                    try {
                        val t0 = System.currentTimeMillis()
                        t = Turn(server, user, pass, n)
                        val relay = t.allocate()
                        t.bind(peer)
                        synchronized(s) {
                            check(s.alive && s.standby == null) { "the call's audio is over" }
                            s.standby = t
                        }
                        t.start(sink(s, crypto))
                        Log.i(TAG, "remote audio: standby relay ${relay.port} on mobile data ready in ${System.currentTimeMillis() - t0} ms")
                        answer(RemoteAudio.newBuilder().setRelayIp(relay.address.hostAddress ?: "").setRelayPort(relay.port).setStandby(true).build())
                        s.watch = timers.scheduleWithFixedDelay({ runCatching { watch(s, cm) } }, 500, 500, TimeUnit.MILLISECONDS)
                    } catch (e: Exception) {
                        Log.w(TAG, "remote audio: standby on mobile data failed: ${e.message ?: e}")
                        if (s.standby !== t) t?.let { runCatching { it.close() } }
                    }
                }, "remote-standby").start()
            }
        }
        s.cm = cm
        s.mobile = cb
        cm.requestNetwork(NetworkRequest.Builder().addTransportType(NetworkCapabilities.TRANSPORT_CELLULAR)
            .addCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET).build(), cb)
        Log.i(TAG, "remote audio: the call is on Wi-Fi, asking for mobile data as a standby")
    }

    /** Twice a second while the standby is ready and unused: is the Wi-Fi path alive? Else the audio moves. */
    private fun watch(s: Session, cm: ConnectivityManager) {
        val standby = s.standby ?: return
        if (!s.alive || s.moved.isNotEmpty()) return
        s.ticks++
        // The standby too, every two seconds: its answers keep its way through the mobile network open, and a
        // standby that does not answer is nothing to move to
        if (s.ticks % 4 == 1) standby.ask()
        val ok = s.turn.ask() ?: return
        val why = s.failover.answered(ok) ?: if (!onWifi(cm)) "the host's Wi-Fi is gone" else return
        val fresh = System.currentTimeMillis() - standby.askedAt
        if (standby.askedAt == 0L || fresh > 6000) {
            if (s.ticks % 10 == 0) Log.w(TAG, "remote audio: $why, but the standby on mobile data does not answer either")
            return
        }
        s.moved = why
        s.out = standby
        val secs = (System.currentTimeMillis() - s.startedAt) / 1000
        Log.w(TAG, "remote audio: moved to mobile data after $secs s ($why); sent=${s.tx} recv=${s.rx} so far")
        Diag.event("audio_moved", org.json.JSONObject().put("what", "to mobile data").put("why", why).put("after_s", secs)
            .put("sent", s.tx).put("recv", s.rx), withLog = false)
    }

    /** Ends the current session, and any offer still being set up. */
    fun close(why: String) {
        gen.incrementAndGet()
        val s = synchronized(this) { session.also { session = null } } ?: return
        HotspotPause.transportChanged("internet call audio closed")
        s.close()
        Log.i(TAG, "remote audio closed ($why): sent=${s.tx} recv=${s.rx} bad=${s.bad}" +
            if (s.moved.isNotEmpty()) " (on mobile data since: ${s.moved})" else if (s.standby != null) " (standby unused)" else "")
    }
}
