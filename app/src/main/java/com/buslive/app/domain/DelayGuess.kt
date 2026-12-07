package com.buslive.app.domain

import com.buslive.app.domain.model.Arrival
import com.buslive.app.domain.model.Guess
import com.buslive.app.domain.util.TimeUtil
import java.time.DayOfWeek
import java.time.Duration
import java.time.Instant
import kotlin.math.abs
import kotlin.math.exp
import kotlin.math.max
import kotlin.math.roundToLong

/**
 * "When will the bus really come at 15:00?" – a simple, explainable model:
 *
 *   delay(h) = liveDelay · e^(−h/60) + typicalDelay(time of day) · (1 − e^(−h/60))
 *   range    = ±(1 + 0.04·h + 0.3·|delay|) minutes
 *
 * h = minutes from now until the planned arrival. Today's live delay of the line counts a lot for the next
 * half hour and fades out; further ahead the typical delay for that hour takes over. The range grows the further
 * ahead you look. Always shown as a guess, never as live data.
 */
object DelayGuess {

    /** Typical delay in minutes by time of day (Israeli work week Sun–Thu has rush hours). */
    fun typicalDelayMin(at: Instant): Double {
        val local = at.atZone(TimeUtil.ZONE)
        val h = local.hour + local.minute / 60.0
        val workday = local.dayOfWeek != DayOfWeek.FRIDAY && local.dayOfWeek != DayOfWeek.SATURDAY
        return when {
            h < 6 || h >= 22 -> 0.5
            workday && (h in 7.0..9.5 || h in 15.5..19.0) -> 4.0
            workday -> 2.0
            else -> 1.0
        }
    }

    fun guess(planned: Instant, now: Instant, liveDelayMin: Double?): Guess {
        val hMin = max(0.0, Duration.between(now, planned).seconds / 60.0)
        val typical = typicalDelayMin(planned)
        val w = exp(-hMin / 60.0)
        val delay = if (liveDelayMin != null) liveDelayMin.coerceIn(-5.0, 30.0) * w + typical * (1 - w) else typical
        val spread = 1.0 + 0.04 * hMin + 0.3 * abs(delay)
        fun plus(min: Double) = planned.plusSeconds((min * 60).roundToLong())
        val low = maxOf(plus(delay - spread), planned.minusSeconds(60))
        return Guess(eta = plus(delay), low = low, high = plus(delay + spread), delayMin = delay)
    }

    /** Current delay per line (minutes, median), measured from arrivals that have a live estimate. */
    fun liveDelaysByLine(arrivals: List<Arrival>): Map<Long, Double> =
        arrivals.mapNotNull { a -> a.live?.let { a.lineRef to Duration.between(a.planned, it.eta).seconds / 60.0 } }
            .groupBy({ it.first }, { it.second })
            .mapValues { (_, v) -> v.sorted()[v.size / 2] }

    /** Planned arrivals around [at] with a guessed real time each. */
    fun apply(future: List<Arrival>, liveNow: List<Arrival>, now: Instant): List<Arrival> {
        val perLine = liveDelaysByLine(liveNow)
        val overall = perLine.values.sorted().let { if (it.isEmpty()) null else it[it.size / 2] }
        return future.map { a -> a.copy(guess = guess(a.planned, now, perLine[a.lineRef] ?: overall)) }
    }
}
