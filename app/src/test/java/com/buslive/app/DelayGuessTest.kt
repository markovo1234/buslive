package com.buslive.app

import com.buslive.app.domain.DelayGuess
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.Instant

class DelayGuessTest {
    // Monday 7 Dec 2026, Israel = UTC+2.
    private val now = Instant.parse("2026-12-07T10:00:00Z") // 12:00 local

    @Test
    fun liveDelayMattersSoonAndFadesLater() {
        val soon = DelayGuess.guess(Instant.parse("2026-12-07T10:10:00Z"), now, liveDelayMin = 8.0)
        val later = DelayGuess.guess(Instant.parse("2026-12-07T13:00:00Z"), now, liveDelayMin = 8.0) // 15:00 local
        assertTrue("soon keeps most of the live delay: ${soon.delayMin}", soon.delayMin > 6.5)
        // 3 h ahead: 8·e^-3 ≈ 0.4 of live delay + 95% of the typical 15:00 delay (2 min) ≈ 2.3 min.
        assertEquals(2.3, later.delayMin, 0.1)
    }

    @Test
    fun rangeGrowsWithHorizonAndRushHour() {
        val a = DelayGuess.guess(Instant.parse("2026-12-07T10:30:00Z"), now, null)
        val b = DelayGuess.guess(Instant.parse("2026-12-07T15:30:00Z"), now, null)
        val wa = a.high.epochSecond - a.low.epochSecond
        val wb = b.high.epochSecond - b.low.epochSecond
        assertTrue(wb > wa)
        assertTrue(!a.low.isBefore(Instant.parse("2026-12-07T10:29:00Z")))
        assertEquals(4.0, DelayGuess.typicalDelayMin(Instant.parse("2026-12-07T15:30:00Z")), 0.01) // 17:30 Mon
        assertEquals(1.0, DelayGuess.typicalDelayMin(Instant.parse("2026-12-12T15:30:00Z")), 0.01) // Saturday
    }
}
