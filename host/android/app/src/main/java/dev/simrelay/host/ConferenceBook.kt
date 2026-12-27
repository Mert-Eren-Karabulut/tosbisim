// SIM Relay host. Copyright (C) 2026 SIM Relay authors. GPL-3.0-or-later.
package dev.simrelay.host

/**
 * Which of the phone's calls live on inside a conference when Android no longer has a call of their own for them.
 *
 * The phone (the client) knows each party of a conference as the call it was before the calls were joined: same id,
 * same number ([CallRegistry], CallEvent.conference). Android keeps it that way on a 2G/3G voice network: the joined
 * calls become children of a conference call and go on existing. On a 4G voice network (VoLTE) it does not: the
 * network builds a new conference call, the joined calls end ("merged", no one hung up), and a call per party comes
 * back only where the network sends the list of parties, as new calls. Passed on as it comes, the phone would see
 * both of its calls end and one or three unknown ones appear in the middle of a conversation.
 *
 * So a call that ends within [WINDOW_MS] of a join the phone asked for, by no one's hang-up, is not over: with the
 * conference there it is a member without a call of its own ("virtual"), without one yet it waits [LIMBO_MS] for it.
 * A party's own call that appears later takes the id over again ([adopt], by number).
 *
 * Pure (ConferenceBookTest): ids, numbers and clock readings only; [CallRegistry] owns Android's calls.
 */
class ConferenceBook {
    enum class Fate { ENDED, MEMBER, WAIT }

    private var askedAt = 0L
    private val asked = HashMap<String, String>()                 // id -> number, the calls a join was asked for
    private val limbo = LinkedHashMap<String, Pair<String, Long>>()   // id -> (number, since): ended, conference not seen yet
    private val virtual = LinkedHashMap<String, String>()         // id -> number: members without a call of their own

    /** The phone asked for these calls (id -> number, digits as they are known) to be joined. */
    @Synchronized fun mergeAsked(calls: Map<String, String>, now: Long) { askedAt = now; asked.clear(); asked.putAll(calls) }

    /**
     * One of the phone's calls is over. [plainEnd]: someone hung up, it was busy, it failed: an end like any other.
     * [merged]: Android itself says the call went into a conference. [conference]: a conference call exists now.
     */
    @Synchronized fun gone(id: String, plainEnd: Boolean, merged: Boolean, conference: Boolean, now: Long): Fate {
        val number = asked[id]
        if (number == null || now - askedAt > WINDOW_MS || (plainEnd && !merged)) return Fate.ENDED
        if (merged || conference) { virtual[id] = number; limbo.remove(id); return Fate.MEMBER }
        limbo[id] = number to now
        return Fate.WAIT
    }

    /** A conference call appeared: the calls that waited for one are its members. Their ids. */
    @Synchronized fun conferenceUp(): List<String> {
        val ids = limbo.keys.toList()
        limbo.forEach { (id, v) -> virtual[id] = v.first }
        limbo.clear()
        return ids
    }

    /** Waiting calls whose conference never came: over after all. Their ids. */
    @Synchronized fun expired(now: Long): List<String> {
        val ids = limbo.filterValues { now - it.second >= LIMBO_MS }.keys.toList()
        ids.forEach { limbo.remove(it) }
        return ids
    }

    /** A party's own call appeared inside the conference: the id it carries on, by its number; null for a new party. */
    @Synchronized fun adopt(number: String): String? {
        val n = tail(number)
        if (n.isEmpty()) return null
        val id = virtual.entries.firstOrNull { tail(it.value) == n }?.key ?: limbo.entries.firstOrNull { tail(it.value.first) == n }?.key ?: return null
        virtual.remove(id); limbo.remove(id)
        return id
    }

    /** The conference is over: its members without a call of their own end with it. Their ids. */
    @Synchronized fun conferenceOver(): List<String> {
        val ids = virtual.keys.toList()
        virtual.clear(); asked.clear()
        return ids
    }

    /** A join was asked for this call a moment ago: how it ends is not known before Android says why. */
    @Synchronized fun pending(id: String, now: Long) = id in asked && now - askedAt <= WINDOW_MS

    @Synchronized fun isVirtual(id: String) = id in virtual
    @Synchronized fun isWaiting(id: String) = id in limbo
    val virtualIds: List<String> @Synchronized get() = virtual.keys.toList()
    val waiting: Boolean @Synchronized get() = limbo.isNotEmpty()

    companion object {
        const val WINDOW_MS = 15_000L
        const val LIMBO_MS = 5_000L
        /** A number's last ten digits: the same party whether written with its country code or without. */
        fun tail(number: String): String = number.filter(Char::isDigit).takeLast(10)
    }
}
