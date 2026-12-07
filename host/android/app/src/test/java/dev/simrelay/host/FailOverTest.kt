// SIM Relay host. Copyright (C) 2026 SIM Relay authors. GPL-3.0-or-later.
package dev.simrelay.host

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** When an internet call's audio leaves the host's Wi-Fi ([FailOver]): by the Wi-Fi path's answers, twice a second. */
class FailOverTest {
    private fun run(vararg answers: Boolean): List<String?> = FailOver().let { f -> answers.map { f.answered(it) } }

    @Test fun aPathThatAnswersNeverMoves() {
        assertTrue(run(*BooleanArray(600) { true }).all { it == null })                // five minutes
    }

    @Test fun oneOrTwoLostAnswersAreNoReason() {
        assertTrue(run(true, true, false, true, true, false, false, true, true, true).all { it == null })
    }

    @Test fun aDeadPathMovesAfterASecondAndAHalf() {
        val r = run(true, true, true, false, false, false)
        assertNull(r[4])
        assertEquals("no answer over Wi-Fi for 1.5 s", r[5])
    }

    @Test fun aPathDeadFromTheStartMovesToo() {
        assertEquals("no answer over Wi-Fi for 1.5 s", run(false, false, false).last())
    }

    @Test fun aPathThatLosesMostOfItsAnswersMoves() {
        // never three in a row, yet four of six gone
        val r = run(true, true, false, false, true, false, false)
        assertNull(r[5])                                                               // t t f f t f: three of six
        assertEquals("4 of the last 6 questions over Wi-Fi unanswered", r[6])           // t f f t f f
    }

    @Test fun halfTheAnswersLostIsNotEnough() {
        assertTrue(run(*BooleanArray(40) { it % 2 == 0 }).all { it == null })
    }
}
