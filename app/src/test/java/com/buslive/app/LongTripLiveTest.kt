package com.buslive.app

import com.buslive.app.data.api.GtfsRideStopDto
import com.buslive.app.data.repo.toArrival
import com.buslive.app.data.repo.toRideStop
import com.buslive.app.domain.model.GeoPoint
import com.buslive.app.domain.model.RideStop
import com.buslive.app.domain.model.Stop
import com.buslive.app.domain.planner.LongTripSearch
import com.buslive.app.domain.planner.TransitSource
import com.buslive.app.domain.planner.TripLeg
import com.buslive.app.domain.util.Geo
import com.buslive.app.domain.util.TimeUtil
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.double
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.io.File
import java.net.URI
import java.net.URLEncoder
import java.time.Instant
import java.time.ZoneId

/**
 * City-to-city planning against the real Stride API. Off by default (network, ~1 min per trip):
 *   LIVE_API=1 ./gradlew :app:testDebugUnitTest --tests '*LongTripLiveTest*'
 */
class LongTripLiveTest {
    private val json = Json { ignoreUnknownKeys = true; explicitNulls = false; coerceInputValues = true; isLenient = true }

    private val stops: List<Stop> by lazy {
        val f = listOf(File("../web/data/stops.json"), File("web/data/stops.json")).first { it.exists() }
        json.parseToJsonElement(f.readText()).jsonArray.map {
            val r = it.jsonArray
            Stop(r[0].jsonPrimitive.int, r[1].jsonPrimitive.content, r[2].jsonPrimitive.content, r[3].jsonPrimitive.double, r[4].jsonPrimitive.double)
        }
    }

    private fun get(path: String, q: Map<String, Any>): List<GtfsRideStopDto> {
        val qs = q.entries.joinToString("&") { "${it.key}=${URLEncoder.encode(it.value.toString(), "UTF-8")}" }
        val text = URI("https://open-bus-stride-api.hasadna.org.il$path?$qs").toURL().readText()
        return json.decodeFromString<List<GtfsRideStopDto>>(text)
    }

    private val source = object : TransitSource {
        override suspend fun nearestStops(p: GeoPoint, count: Int, radiusM: Double) =
            stops.map { it to Geo.distanceM(p, it.point) }.filter { it.second <= radiusM }.sortedBy { it.second }.take(count)

        override suspend fun hubStops(p: GeoPoint, radiusM: Double) =
            stops.filter { (it.name.contains("מרכזית") || it.city.isBlank()) && Geo.distanceM(p, it.point) <= radiusM }

        override suspend fun arrivals(stopCode: Int, from: Instant, to: Instant, limit: Int) =
            get("/gtfs_ride_stops/list", mapOf(
                "gtfs_stop__code" to stopCode, "arrival_time_from" to TimeUtil.toApi(from),
                "arrival_time_to" to TimeUtil.toApi(to), "limit" to limit, "order_by" to "arrival_time asc",
            )).mapNotNull { it.toArrival() }.sortedBy { it.planned }

        override suspend fun rideStops(rideIds: Collection<Long>, around: Instant): Map<Long, List<RideStop>> =
            rideIds.distinct().chunked(40).flatMap { c ->
                get("/gtfs_ride_stops/list", mapOf(
                    "gtfs_ride_ids" to c.joinToString(","), "arrival_time_from" to TimeUtil.toApi(around.minusSeconds(8 * 3600)),
                    "arrival_time_to" to TimeUtil.toApi(around.plusSeconds(14 * 3600)), "limit" to 15000,
                ))
            }.groupBy { it.rideId }.mapValues { (_, r) -> r.mapNotNull { it.toRideStop() }.sortedBy { it.sequence } }
    }

    private fun trip(name: String, a: GeoPoint, b: GeoPoint) = runBlocking {
        val t0 = System.currentTimeMillis()
        val opts = LongTripSearch(source).search(a, b, Instant.now())
        val z = ZoneId.of("Asia/Jerusalem")
        println("== $name: ${opts.size} options in ${(System.currentTimeMillis() - t0) / 1000}s")
        opts.forEach { o ->
            println("  ${o.departure.atZone(z).toLocalTime()} → ${o.arrival.atZone(z).toLocalTime()}  " +
                o.legs.joinToString(" › ") { if (it is TripLeg.Bus) "${it.shortName}(${it.from.name}→${it.to.name})" else "walk ${(it as TripLeg.Walk).distanceM}m" })
        }
        assertTrue("$name: no trip", opts.any { it.busLegs.isNotEmpty() })
    }

    @Test
    fun cityToCity() {
        assumeTrue(System.getenv("LIVE_API") == "1")
        trip("Haifa Hadar → Tel Aviv Azrieli", GeoPoint(32.8106, 34.9983), GeoPoint(32.0740, 34.7922))
        trip("Tel Aviv → Jerusalem Beit HaKerem", GeoPoint(32.0853, 34.7818), GeoPoint(31.7700, 35.1900))
        trip("Netanya → Jerusalem center", GeoPoint(32.3215, 34.8532), GeoPoint(31.7830, 35.2170))
        trip("Ashdod → Beer Sheva", GeoPoint(31.8014, 34.6435), GeoPoint(31.2520, 34.7915))
    }
}
