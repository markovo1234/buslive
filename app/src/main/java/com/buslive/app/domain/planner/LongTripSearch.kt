package com.buslive.app.domain.planner

import com.buslive.app.domain.model.Arrival
import com.buslive.app.domain.model.GeoPoint
import com.buslive.app.domain.model.RideStop
import com.buslive.app.domain.model.Stop
import com.buslive.app.domain.util.Geo
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import java.time.Duration
import java.time.Instant

/** What the long-trip search needs from the app (the Stride API + the local stop list). Faked in tests. */
interface TransitSource {
    suspend fun nearestStops(p: GeoPoint, count: Int, radiusM: Double): List<Pair<Stop, Double>>

    /** Central bus stations and train stations within [radiusM] of [p]. */
    suspend fun hubStops(p: GeoPoint, radiusM: Double): List<Stop>

    /** Planned calls at a stop, sorted by time (drop-off-only calls included). */
    suspend fun arrivals(stopCode: Int, from: Instant, to: Instant, limit: Int): List<Arrival>

    suspend fun rideStops(rideIds: Collection<Long>, around: Instant): Map<Long, List<RideStop>>
}

/**
 * Planner for trips between cities (straight line ≥ [LONG_TRIP_M]).
 *
 * The short-trip planner looks only at the earliest buses near A and B, so for city-to-city trips
 * it filled its list with local buses and never saw the intercity bus or the train. This search:
 *  1. reads the boards near A (next 90 min) and near B (in the time a trip of that length can arrive);
 *  2. at B keeps "long" rides (already ≥ half the trip distance on the road, or trains) plus later local rides;
 *  3. loads the full stop lists of all those rides in a few batched requests;
 *  4. finds direct rides, rides with one change, and, through the central bus / train stations near B,
 *     rides with two changes (local → intercity/train → local, or walk at either end).
 */
class LongTripSearch(private val src: TransitSource) {

    private data class Board(val stop: Stop, val walkM: Double, val a: Arrival)

    /** One ride used from [board] to [alight]. [info] gives line number, operator, headsign. */
    private data class Seg(val info: Arrival, val board: RideStop, val alight: RideStop, val slice: List<RideStop>)

    suspend fun search(from: GeoPoint, to: GeoPoint, departAt: Instant): List<TripOption> = coroutineScope {
        val d = Geo.distanceM(from, to)
        val originStops = async { src.nearestStops(from, STOPS, WALK_M) }
        val destStops = async { src.nearestStops(to, STOPS, WALK_M) }
        val destFrom = departAt.plusSeconds((d / FASTEST_MS).toLong())
        val destTo = departAt.plus(Duration.ofHours(3)).plusSeconds((d / SLOWEST_MS).toLong())

        val originBoards = originStops.await().map { (stop, w) ->
            async {
                runCatching { src.arrivals(stop.code, departAt, departAt.plus(ORIGIN_WINDOW), 600) }
                    .getOrDefault(emptyList())
                    .filter { it.pickupAllowed && it.planned >= departAt.plusSeconds(Geo.walkSeconds(w)) }
                    .map { Board(stop, w, it) }
            }
        }
        val destBoards = destStops.await().map { (stop, w) ->
            async {
                runCatching { src.arrivals(stop.code, destFrom, destTo, 2000) }
                    .getOrDefault(emptyList())
                    .filter { it.dropOffAllowed }
                    .map { Board(stop, w, it) }
            }
        }
        val origins = originBoards.awaitAll().flatten()
        val dests = destBoards.awaitAll().flatten()

        val first = pick(origins, perLine = 1, max = 40)
        val longs = dests.filter { isLong(it.a, d) && reachesAInTime(it.a, d, departAt) }
        val locals = dests.filter {
            !isLong(it.a, d) && it.a.planned >= departAt.plusSeconds((d / LOCAL_MIN_MS).toLong())
        }
        val second = pick(longs.filter { !isRail(it.a) }, 2, 45) +
            pick(longs.filter { isRail(it.a) }, 1, 15) +
            pick(locals, 4, 80)

        val stops = HashMap(src.rideStops((first + second).map { it.a.rideId }, departAt))
        val found = mutableListOf<List<Seg>>()

        // --- direct: a ride from near A that later stops near B (or found at B and passing near A)
        for (o in first) {
            val st = stops[o.a.rideId] ?: continue
            val boardStop = st.firstOrNull { it.sequence == o.a.stopSequence } ?: continue
            st.filter { it.sequence > o.a.stopSequence && it.dropOffAllowed && Geo.distanceM(it.point, to) <= WALK_M }
                .minByOrNull { it.arrival.plusSeconds(Geo.walkSeconds(Geo.distanceM(it.point, to))) }
                ?.let { found += listOf(seg(o.a, st, boardStop, it)) }
        }
        for (b in second) {
            val st = stops[b.a.rideId] ?: continue
            val alight = st.firstOrNull { it.sequence == b.a.stopSequence } ?: continue
            st.filter {
                it.sequence < b.a.stopSequence && it.pickupAllowed &&
                    Geo.distanceM(it.point, from).let { w -> w <= WALK_M && it.departure >= departAt.plusSeconds(Geo.walkSeconds(w)) }
            }.minByOrNull { Geo.distanceM(it.point, from) }
                ?.let { found += listOf(seg(b.a, st, it, alight)) }
        }

        // --- one change
        for (o in first) {
            val aSt = stops[o.a.rideId] ?: continue
            val aBoard = aSt.firstOrNull { it.sequence == o.a.stopSequence } ?: continue
            val down = aSt.filter { it.sequence > o.a.stopSequence && it.dropOffAllowed }
            for (b in second) {
                if (b.a.lineRef == o.a.lineRef) continue
                val bSt = stops[b.a.rideId] ?: continue
                val bAlight = bSt.firstOrNull { it.sequence == b.a.stopSequence } ?: continue
                val up = bSt.filter { it.sequence < b.a.stopSequence && it.pickupAllowed }
                val (x, y) = change(down, up) ?: continue
                found += listOf(seg(o.a, aSt, aBoard, x), seg(b.a, bSt, y, bAlight))
            }
        }

        // --- two changes through the central / train stations near B
        if (found.map { lineKey(it) }.distinct().size < 3) {
            found += viaHubs(from, to, d, departAt, first, locals.let { pick(it, 4, 80) }, stops)
        }

        found
            .map { build(from, to, it) }
            .groupBy { o -> o.busLegs.joinToString("+") { "${it.lineRef}" } }
            .map { (_, list) -> list.minWith(compareBy<TripOption> { it.arrival }.thenBy { it.walkSeconds }) }
            .sortedWith(compareBy<TripOption> { it.arrival }.thenBy { it.transfers }.thenBy { it.walkSeconds })
            .take(8)
    }

    private suspend fun viaHubs(
        from: GeoPoint, to: GeoPoint, d: Double, departAt: Instant,
        first: List<Board>, locals: List<Board>, stops: MutableMap<Long, List<RideStop>>,
    ): List<List<Seg>> = coroutineScope {
        val cand = src.hubStops(to, HUB_MAX_M)
            .map { it to Geo.distanceM(it.point, to) }
            .filter { it.second >= HUB_MIN_M }
        val central = cand.filter { it.first.city.isNotBlank() }
            .sortedWith(compareBy<Pair<Stop, Double>> { !it.first.name.contains("הורדה") }.thenBy { it.second })
            .take(2)
        val rail = cand.filter { it.first.city.isBlank() }.sortedBy { it.second }.take(1)
        val hubs = (central + rail).map { it.first }
        if (hubs.isEmpty()) return@coroutineScope emptyList()

        val hubFrom = departAt.plusSeconds((d / HUB_FASTEST_MS).toLong())
        val hubTo = departAt.plus(Duration.ofHours(3)).plusSeconds((d / HUB_SLOWEST_MS).toLong())
        val mids = hubs.map { h ->
            async {
                runCatching { src.arrivals(h.code, hubFrom, hubTo, 2000) }.getOrDefault(emptyList())
                    .filter { it.dropOffAllowed && isLong(it, d) }
                    .map { Board(h, 0.0, it) }
            }
        }.awaitAll().flatten().let { pick(it, 2, 50) }
        stops.putAll(src.rideStops(mids.map { it.a.rideId }.filter { it !in stops }, departAt))

        val out = mutableListOf<List<Seg>>()
        for (m in mids) {
            val mSt = stops[m.a.rideId] ?: continue
            val mDown = mSt.filter { it.sequence >= m.a.stopSequence && it.dropOffAllowed }
            val mUp = mSt.filter { it.sequence < m.a.stopSequence && it.pickupAllowed }

            // Last part: walk from the hub, or the local ride that gets to B first.
            var bestEnd: Pair<Instant, (RideStop) -> List<Seg>>? = null
            mDown.filter { Geo.distanceM(it.point, to) <= HUB_WALK_M }.forEach { x ->
                val t = x.arrival.plusSeconds(Geo.walkSeconds(Geo.distanceM(x.point, to)))
                if (bestEnd == null || t < bestEnd!!.first) bestEnd = t to { mb -> listOf(seg(m.a, mSt, mb, x)) }
            }
            for (b in locals) {
                if (b.a.lineRef == m.a.lineRef) continue
                val bSt = stops[b.a.rideId] ?: continue
                val bAlight = bSt.firstOrNull { it.sequence == b.a.stopSequence } ?: continue
                val up = bSt.filter { it.sequence < b.a.stopSequence && it.pickupAllowed }
                val (x, y) = change(mDown, up) ?: continue
                val t = bAlight.arrival.plusSeconds(Geo.walkSeconds(b.walkM))
                if (bestEnd == null || t < bestEnd!!.first) {
                    bestEnd = t to { mb -> listOf(seg(m.a, mSt, mb, x), seg(b.a, bSt, y, bAlight)) }
                }
            }
            val end = bestEnd?.second ?: continue

            // First part: walk to the intercity bus / train, or a local ride to it.
            mUp.filter {
                Geo.distanceM(it.point, from).let { w -> w <= WALK_M && it.departure >= departAt.plusSeconds(Geo.walkSeconds(w)) }
            }.minByOrNull { Geo.distanceM(it.point, from) }?.let { out += end(it) }
            for (o in first) {
                if (o.a.lineRef == m.a.lineRef) continue
                val aSt = stops[o.a.rideId] ?: continue
                val aBoard = aSt.firstOrNull { it.sequence == o.a.stopSequence } ?: continue
                val down = aSt.filter { it.sequence > o.a.stopSequence && it.dropOffAllowed }
                val (x, y) = change(down, mUp) ?: continue
                out += listOf(seg(o.a, aSt, aBoard, x)) + end(y)
                break
            }
        }
        out
    }

    // ---------------------------------------------------------------- helpers

    /** Earliest place on [down] where you can walk to a stop on [up] and catch it. */
    private fun change(down: List<RideStop>, up: List<RideStop>): Pair<RideStop, RideStop>? {
        for (x in down) {
            for (y in up) {
                val walk = if (x.stopCode == y.stopCode) 0.0 else Geo.distanceM(x.point, y.point)
                if (walk > CHANGE_M) continue
                if (x.arrival.plusSeconds(Geo.walkSeconds(walk) + CHANGE_BUFFER_S) > y.departure) continue
                return x to y
            }
        }
        return null
    }

    private fun isRail(a: Arrival) = a.routeType == "2"

    /** Already far on the road at B (came from another city), or a train. */
    private fun isLong(a: Arrival, d: Double) = isRail(a) || (a.shapeDistM ?: 0) >= LONG_SHARE * d

    /** Rough time the ride passes near A, from its start time and distance; it must still be ahead of us. */
    private fun reachesAInTime(a: Arrival, d: Double, departAt: Instant): Boolean {
        if (!a.rideStartKnown) return true
        val shape = a.shapeDistM ?: return true
        if (shape <= 0) return true
        val share = (1 - d / shape).coerceAtLeast(0.0)
        val runS = Duration.between(a.rideStart, a.planned).seconds
        return a.rideStart.plusSeconds((runS * share).toLong()) >= departAt.plus(Duration.ofMinutes(8))
    }

    private fun pick(list: List<Board>, perLine: Int, max: Int): List<Board> =
        list.sortedWith(compareBy<Board> { it.a.planned }.thenBy { it.walkM })
            .groupBy { it.a.lineRef }
            .flatMap { (_, l) -> l.distinctBy { it.a.rideId }.take(perLine) }
            .sortedBy { it.a.planned }
            .take(max)

    private fun seg(info: Arrival, stops: List<RideStop>, board: RideStop, alight: RideStop) =
        Seg(info, board, alight, stops.filter { it.sequence in board.sequence..alight.sequence })

    private fun lineKey(segs: List<Seg>) = segs.joinToString("+") { "${it.info.lineRef}" }

    private fun build(from: GeoPoint, to: GeoPoint, segs: List<Seg>): TripOption {
        val legs = mutableListOf<TripLeg>()
        var here = from
        var hereName = ""
        for ((i, s) in segs.withIndex()) {
            val w = Geo.distanceM(here, s.board.point)
            if (w > 15) {
                val start = if (i == 0) s.board.departure.minusSeconds(Geo.walkSeconds(w) + BOARD_BUFFER_S) else legs.last().end
                legs += walk(here, s.board.point, hereName, s.board.name, w, start)
            }
            legs += TripLeg.Bus(
                lineRef = s.info.lineRef,
                shortName = s.info.shortName,
                operatorRef = s.info.operatorRef,
                agencyName = s.info.agencyName,
                headsign = s.info.destination,
                rideId = s.info.rideId,
                rideStart = if (s.info.rideStartKnown) s.info.rideStart else null,
                tripNumber = s.info.tripNumber,
                from = StopRef(s.board.stopCode, s.board.name, s.board.lat, s.board.lon),
                to = StopRef(s.alight.stopCode, s.alight.name, s.alight.lat, s.alight.lon),
                start = s.board.departure,
                end = s.alight.arrival,
                stopsCount = s.alight.sequence - s.board.sequence,
                stops = s.slice,
            )
            here = s.alight.point
            hereName = s.alight.name
        }
        val w = Geo.distanceM(here, to)
        if (w > 15) legs += walk(here, to, hereName, "", w, legs.last().end)
        val id = "l-" + segs.joinToString("-") { "${it.info.rideId}.${it.board.stopCode}.${it.alight.stopCode}" }
        return TripOption(id, legs, TripOption.Source.LOCAL)
    }

    private fun walk(a: GeoPoint, b: GeoPoint, an: String, bn: String, m: Double, start: Instant) =
        TripLeg.Walk(a, b, an, bn, m.toInt(), start, start.plusSeconds(Geo.walkSeconds(m)))

    companion object {
        /** From this straight-line distance the trip is planned as city-to-city. */
        const val LONG_TRIP_M = 12_000.0
        private const val STOPS = 10
        private const val WALK_M = 1_300.0
        private const val HUB_WALK_M = 1_600.0
        private const val HUB_MIN_M = 1_000.0
        private const val HUB_MAX_M = 15_000.0
        private const val CHANGE_M = 400.0
        private const val CHANGE_BUFFER_S = 120L
        private const val BOARD_BUFFER_S = 60L
        private const val LONG_SHARE = 0.5
        private val ORIGIN_WINDOW: Duration = Duration.ofMinutes(90)
        /** Straight-line speeds (m/s) that bound when a trip of this length can arrive. */
        private const val FASTEST_MS = 25.0
        private const val SLOWEST_MS = 9.0
        private const val LOCAL_MIN_MS = 14.0
        private const val HUB_FASTEST_MS = 28.0
        private const val HUB_SLOWEST_MS = 12.0
    }
}
