// SIM Relay host. Copyright (C) 2026 SIM Relay authors. GPL-3.0-or-later.
package dev.simrelay.host

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.net.InetSocketAddress
import java.util.concurrent.ConcurrentLinkedQueue

/**
 * The host's relay client against a real relay server, when one runs on this machine (skipped otherwise):
 *   turnserver -n --listening-port 3489 --listening-ip 127.0.0.1 --relay-ip 127.0.0.1 --lt-cred-mech
 *     --user test:testpass --realm tosbisim.test --allow-loopback-peers --no-tls
 * What the standby of an internet call rests on (RemoteCall): the question that tells a live path ([Turn.ask]) is
 * answered while audio flows on the same socket, and two relays of the host's reach one phone relay and hear it.
 */
class TurnAskLocalTest {
    private val server = InetSocketAddress(InetAddress.getByName("127.0.0.1"), 3489)

    private fun serverThere(): Boolean = runCatching {
        DatagramSocket().use { s ->
            s.soTimeout = 500
            val q = ByteArray(20).also { it[1] = 1; it[4] = 0x21; it[5] = 0x12; it[6] = 0xA4.toByte(); it[7] = 0x42 }   // STUN Binding
            s.send(DatagramPacket(q, q.size, server))
            s.receive(DatagramPacket(ByteArray(200), 200))
        }
    }.isSuccess

    private fun <T> until(ms: Long = 2000, what: () -> T?): T? {
        val end = System.currentTimeMillis() + ms
        while (System.currentTimeMillis() < end) { what()?.let { return it }; Thread.sleep(20) }
        return null
    }

    @Test fun aLivePathAnswersWhileAudioFlowsAndBothHostRelaysServeThePhone() {
        assumeTrue("no relay server on 127.0.0.1:3489", serverThere())
        val phone = Turn(server, "test", "testpass")
        val wifi = Turn(server, "test", "testpass")
        val mobile = Turn(server, "test", "testpass")
        try {
            val p = phone.allocate(); val w = wifi.allocate(); val m = mobile.allocate()
            wifi.bind(p); mobile.bind(p)
            // The phone's side here is this same class: it can bind one host relay, the first
            phone.bind(w)
            val atPhone = ConcurrentLinkedQueue<String>(); val atWifi = ConcurrentLinkedQueue<String>()
            phone.start { b, off, len -> atPhone += String(b, off, len) }
            wifi.start { b, off, len -> atWifi += String(b, off, len) }
            mobile.start { _, _, _ -> }
            // The first question has no answer to report yet; each later one says the one before was answered
            assertNull(wifi.ask())
            assertNull(mobile.ask())
            for (i in 1..5) {
                wifi.send("frame $i".toByteArray())
                assertEquals("frame $i", until { atPhone.poll() })
                phone.send("back $i".toByteArray())
                assertEquals("back $i", until { atWifi.poll() })
                Thread.sleep(100)
                assertEquals("question $i over the first relay's path", true, wifi.ask())
            }
            Thread.sleep(100)
            assertEquals(true, mobile.ask())
            assertTrue("the standby's path was heard from just now", System.currentTimeMillis() - mobile.askedAt < 1000)
            // A refresh (allocation and channel) goes on working beside the questions
            wifi.refresh()
            wifi.send("after refresh".toByteArray())
            assertEquals("after refresh", until { atPhone.poll() })
        } finally {
            phone.close(); wifi.close(); mobile.close()
        }
    }

    @Test fun aPathNobodyAnswersOnIsToldByItsQuestions() {
        // A port where nothing listens: every question stays unanswered
        val dead = Turn(InetSocketAddress(InetAddress.getByName("127.0.0.1"), 3999), "test", "testpass")
        try {
            dead.start { _, _, _ -> }
            assertNull(dead.ask())
            Thread.sleep(150)
            assertEquals(false, dead.ask())
            assertEquals(0L, dead.askedAt)
            val f = FailOver()
            assertNull(f.answered(false)); assertNull(f.answered(false))
            assertEquals("no answer over Wi-Fi for 1.5 s", f.answered(dead.ask() ?: true))
        } finally { dead.close() }
    }
}
