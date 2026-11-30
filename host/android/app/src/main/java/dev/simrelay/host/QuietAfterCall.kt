// SIM Relay host. Copyright (C) 2026 SIM Relay authors. GPL-3.0-or-later.
package dev.simrelay.host

/**
 * The host's own outputs after a call. Android plays a tone of its own into the earpiece once a call is over: four
 * seconds of "busy" when the far end was, "number unobtainable", a beep after any call. The controls that keep the
 * host's outputs silent were given back at the call's end with all the others, so a host on a desk was heard playing
 * the busy tone along with the phone in the user's hand (a Poco X3 NFC, 30 Nov 2026).
 *
 * Android's phone service keeps the phone's audio in the call's mode for as long as such a tone plays (Telecom's
 * CallAudioModeStateMachine: isTonePlaying, in Android 9 as in 16), so the mode leaving the call is the tone's end.
 * The daemon keeps those controls held past the call ("CALL_END quiet") until told here ("QUIET_END"): when the mode
 * has left the call, when another call needs the outputs, or after [MAX_MS] at the latest. A new relayed call takes
 * them over as they are ([over]).
 *
 * Every call here is on the daemon client's thread; what the phone gives is passed in, so the rules run in a test.
 *
 * @param inCall the phone's audio is in a call's mode now
 * @param watch tell of every change of that mode; gives back how to stop, or null where Android has no such
 *   callback (11): the mode is then asked [ASK_MS] apart
 * @param later run on this thread after so many ms
 * @param giveBack tell the daemon to give the outputs back
 */
internal class QuietAfterCall(
    private val inCall: () -> Boolean,
    private val watch: (changed: () -> Unit) -> (() -> Unit)?,
    private val later: (ms: Long, what: () -> Unit) -> Unit,
    private val giveBack: () -> Unit,
    private val now: () -> Long,
    private val log: (String) -> Unit,
) {
    companion object {
        const val MAX_MS = 15_000L
        const val ASK_MS = 200L
    }

    /** Which wait this is; 0: nothing is held after a call. A late callback of an earlier wait finds another number. */
    private var round = 0
    private var rounds = 0
    private var since = 0L
    private var stop: (() -> Unit)? = null

    val waiting: Boolean get() = round != 0

    /** The daemon kept [kept] controls held at a call's end. */
    fun begin(kept: Int) {
        over()
        round = ++rounds
        since = now()
        val mine = round
        if (!inCall()) return end("the phone's audio had left the call already")
        log("the host's outputs stay silent until the phone's audio has left the call ($kept controls held)")
        fun look() { if (round == mine && !inCall()) end("the phone's audio left the call") }
        stop = watch { look() }
        if (stop == null) {
            fun ask() { later(ASK_MS) { if (round == mine) { look(); if (round == mine) ask() } } }
            ask()
        } else {
            look()                                    // it may have left between the look above and the watch
        }
        later(MAX_MS) { if (round == mine) end("still in the call's audio mode after ${MAX_MS / 1000} s") }
    }

    /** Give the outputs back now. Nothing when none are held. */
    fun end(why: String) {
        if (round == 0) return
        val ms = now() - since
        over()
        giveBack()
        log("the host's outputs given back $ms ms after the call: $why")
    }

    /** The wait is over without a word to the daemon: it gave everything back, or a new call took them over. */
    fun over() {
        round = 0
        stop?.let { runCatching { it() } }
        stop = null
    }
}
