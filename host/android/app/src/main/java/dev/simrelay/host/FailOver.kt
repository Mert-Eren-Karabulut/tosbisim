// SIM Relay host. Copyright (C) 2026 SIM Relay authors. GPL-3.0-or-later.
package dev.simrelay.host

/**
 * When an internet call's audio leaves the host's Wi-Fi for its mobile data (RemoteCall): judged by the Wi-Fi path's
 * own answers, not by the Wi-Fi signal and not by how much audio arrives (a phone that is muted sends none). Twice a
 * second the host asks the relay server a question over the path the audio uses; an answer that is not there by the
 * next question counts as lost. The audio moves when the last three went unanswered (a second and a half of a dead
 * path), or four of the last six (a path that loses most of what it carries). Once: a call never moves back.
 * Pure (FailOverTest).
 */
class FailOver {
    private val recent = ArrayDeque<Boolean>()

    /** One question's outcome, in order; the reason to move now, or null. */
    fun answered(ok: Boolean): String? {
        recent.addLast(ok)
        if (recent.size > 6) recent.removeFirst()
        if (recent.size >= 3 && recent.takeLast(3).none { it }) return "no answer over Wi-Fi for 1.5 s"
        if (recent.size == 6 && recent.count { !it } >= 4) return "4 of the last 6 questions over Wi-Fi unanswered"
        return null
    }
}
