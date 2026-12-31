// SIM Relay host. Copyright (C) 2026 SIM Relay authors. GPL-3.0-or-later.
package dev.simrelay.host

import android.content.Context
import android.util.Log
import dev.simrelay.protocol.v1.CallEvent
import org.json.JSONArray
import org.json.JSONObject

/**
 * Calls that rang and ended with no phone app to tell. A call's events go to whoever is connected at that moment and
 * are gone otherwise: a host out of its phone's reach (the phone off, out of Bluetooth range with no internet on
 * either side, a push that did not arrive) took calls its owner never heard of, and the phone app's call history was
 * the only place they would look ("calls missed on the host that the app does not show", a tester, 28 Dec 2026).
 * Such a call is kept here and handed over once after the phone app's next Hello (CallEvent.away).
 *
 * Kept: an incoming call that rang here, was never answered, ended by anything but this phone's own refusal, and of
 * which no event reached a phone app. At most [CAP] of them, for [KEEP_MS]. Handed over: each at most once in
 * [RESEND_MS] (a Hello comes twice where a call's audio runs over the internet), and let go once the link that took
 * it has stood for [SETTLE_MS] after; a link that fell before that gets them again.
 * Pure but for [AwayCalls]' storage (AwayBookTest).
 */
class AwayBook {
    data class Missed(val id: String, val raw: String, val e164: String, val withheld: Boolean, val slot: Int, val at: Long,
                      val sentAt: Long = 0)

    private val rang = HashMap<String, Long>()          // live incoming calls: when each began to ring
    private val told = HashSet<String>()                // ... of which a phone app heard
    private val answered = HashSet<String>()
    private val kept = ArrayList<Missed>()

    fun all(): List<Missed> = kept.toList()
    fun load(list: List<Missed>) { kept.clear(); kept.addAll(list) }

    /**
     * One event of a call as it goes out, [reached]: a phone app was there to take it. True when the kept list changed.
     * [state] and [cause] are CallEvent's names.
     */
    fun event(id: String, state: String, incoming: Boolean, cause: String, raw: String, e164: String, withheld: Boolean,
              slot: Int, now: Long, reached: Boolean): Boolean {
        if (!incoming) return false
        if (reached) told.add(id)
        when (state) {
            "RINGING" -> if (id !in rang) rang[id] = now
            "ACTIVE", "HOLDING" -> answered.add(id)
            "ENDED" -> {
                val at = rang.remove(id)
                val known = told.remove(id)
                val taken = answered.remove(id)
                if (at == null || known || taken || cause == "LOCAL" || cause == "REJECTED") return false
                kept.add(Missed(id, raw, e164, withheld, slot, at))
                prune(now)
                return true
            }
        }
        return false
    }

    /** What a Hello gets now; marked as handed over at [now]. */
    fun handOver(now: Long): List<Missed> {
        prune(now)
        val due = kept.filter { it.sentAt == 0L || now - it.sentAt >= RESEND_MS }
        for (m in due) kept[kept.indexOf(m)] = m.copy(sentAt = now)
        return due
    }

    /** [SETTLE_MS] after a hand-over: with the link still [up], what it took is let go. True when the list changed. */
    fun settled(now: Long, up: Boolean): Boolean {
        if (!up) return false
        return kept.removeAll { it.sentAt != 0L && now - it.sentAt >= SETTLE_MS }
    }

    private fun prune(now: Long) {
        kept.removeAll { now - it.at > KEEP_MS }
        while (kept.size > CAP) kept.removeAt(0)
    }

    companion object {
        const val CAP = 20
        const val KEEP_MS = 7 * 24 * 3600_000L
        const val RESEND_MS = 15_000L
        const val SETTLE_MS = 10_000L
    }
}

/** [AwayBook] with its list in the app's own storage: a call missed before a restart or an update is still handed over. */
object AwayCalls {
    private const val TAG = "SimRelayHost"
    private val book = AwayBook()
    private var app: Context? = null
    private val prefs get() = app?.getSharedPreferences("away_calls", Context.MODE_PRIVATE)

    @Synchronized fun init(ctx: Context) {
        app = ctx.applicationContext
        runCatching {
            val a = JSONArray(prefs?.getString("kept", "[]"))
            book.load((0 until a.length()).map { a.getJSONObject(it) }.map {
                AwayBook.Missed(it.getString("id"), it.optString("raw"), it.optString("e164"), it.optBoolean("withheld"), it.optInt("slot"), it.getLong("at"))
            })
        }.onFailure { Log.w(TAG, "calls missed while away: the kept list could not be read: $it") }
    }

    private fun save() {
        val a = JSONArray()
        book.all().forEach { a.put(JSONObject().put("id", it.id).put("raw", it.raw).put("e164", it.e164).put("withheld", it.withheld)
            .put("slot", it.slot).put("at", it.at)) }
        prefs?.edit()?.putString("kept", a.toString())?.apply()
    }

    /** A call's event on its way out ([reached]: to a phone app). */
    @Synchronized fun event(e: CallEvent, reached: Boolean) {
        val changed = book.event(e.callId, e.state.name, e.incoming, e.cause.name, e.numberRaw, e.numberE164, e.numberWithheld,
            e.slot, System.currentTimeMillis(), reached)
        if (!changed) return
        save()
        Log.i(TAG, "call ${e.callId.take(8)} rang and ended with no phone app to tell: kept for its next Hello (${book.all().size} kept)")
    }

    /** For a phone app that has just said Hello: the kept calls as events. */
    @Synchronized fun handOver(): List<CallEvent> {
        val due = book.handOver(System.currentTimeMillis())
        if (due.isNotEmpty()) Log.i(TAG, "calls missed while away: ${due.size} handed over")
        return due.map {
            CallEvent.newBuilder().setCallId(it.id).setState(CallEvent.State.ENDED).setIncoming(true)
                .setCause(CallEvent.DisconnectCause.MISSED).setNumberRaw(it.raw).setNumberE164(it.e164)
                .setNumberWithheld(it.withheld).setSlot(it.slot).setStateSinceMs(it.at).setAway(true).build()
        }
    }

    @Synchronized fun settled(up: Boolean) {
        if (book.settled(System.currentTimeMillis(), up)) { save(); Log.i(TAG, "calls missed while away: taken by the phone app, ${book.all().size} left") }
    }
}
