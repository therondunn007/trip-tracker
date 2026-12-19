package com.therondunn007.triptracker

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject
import java.io.File

object TripStore {
    private fun file(ctx: Context) = File(ctx.filesDir, "trips.json")
    @Synchronized fun load(ctx: Context): MutableList<Pair<Trip, List<RoutePoint>>> {
        val f = file(ctx); if (!f.exists()) return mutableListOf()
        return try {
            val arr = JSONArray(f.readText()); val out = mutableListOf<Pair<Trip, List<RoutePoint>>>()
            for (i in 0 until arr.length()) {
                val o = arr.getJSONObject(i)
                val pts = mutableListOf<RoutePoint>()
                val pa = o.optJSONArray("points") ?: JSONArray()
                for (j in 0 until pa.length()) { val p = pa.getJSONArray(j); pts.add(RoutePoint(p.getDouble(0), p.getDouble(1), p.getLong(2), if (p.length() > 3) p.getDouble(3) else 0.0, if (p.length() > 4 && !p.isNull(4)) p.getDouble(4) else Double.NaN)) }
                out.add(Trip(o.getLong("id"), o.getLong("start"), o.getLong("end"), o.getDouble("miles"), o.getDouble("max"), o.optDouble("gainFt", 0.0), o.optLong("movingMs", 0), o.optString("weather", "")) to pts)
            }
            out
        } catch (e: Exception) { mutableListOf() }
    }
    @Synchronized fun save(ctx: Context, trips: List<Pair<Trip, List<RoutePoint>>>) {
        val arr = JSONArray()
        for ((t, pts) in trips) {
            val o = JSONObject()
            o.put("id", t.id); o.put("start", t.startMs); o.put("end", t.endMs)
            o.put("miles", t.distanceMiles); o.put("max", t.maxMph); o.put("gainFt", t.elevGainFt); o.put("movingMs", t.movingMs); o.put("weather", t.weather)
            val pa = JSONArray()
            for (p in pts) pa.put(JSONArray().put(p.lat).put(p.lon).put(p.ms).put(p.mph).put(if (p.altM.isNaN()) JSONObject.NULL else p.altM))
            o.put("points", pa); arr.put(o)
        }
        file(ctx).writeText(arr.toString())
    }
    @Synchronized fun add(ctx: Context, trip: Trip, points: List<RoutePoint>) {
        val all = load(ctx); all.add(0, trip to points); save(ctx, all)
        LiveState.bumpSavedTrips() // open UI shows it immediately (v1.20)
    }
    @Synchronized fun delete(ctx: Context, id: Long) {
        save(ctx, load(ctx).filter { it.first.id != id })
        LiveState.bumpSavedTrips()
    }
}

/** Build a Google Maps directions URL. Maps URLs allow ~9 waypoints
 *  (more on desktop); sample evenly, always keep start + end. */
fun googleMapsRouteUrl(points: List<RoutePoint>): String? {
    if (points.isEmpty()) return null
    fun fmt(p: RoutePoint) = "%.6f,%.6f".format(p.lat, p.lon)
    if (points.size == 1) return "https://www.google.com/maps/search/?api=1&query=" + fmt(points[0])
    val maxWaypoints = 9
    val interior = points.subList(1, points.size - 1)
    val sampled = if (interior.size <= maxWaypoints) interior else {
        (0 until maxWaypoints).map { i -> interior[(i.toLong() * interior.size / maxWaypoints).toInt()] }
    }
    val sb = StringBuilder("https://www.google.com/maps/dir/?api=1")
    sb.append("&origin=").append(fmt(points.first()))
    sb.append("&destination=").append(fmt(points.last()))
    if (sampled.isNotEmpty()) sb.append("&waypoints=").append(sampled.joinToString("|") { fmt(it) })
    sb.append("&travelmode=driving")
    return sb.toString()
}

data class MileSplit(val mile: Int, val splitMs: Long, val avgMph: Double)
/** Per-mile splits from route points (cumulative haversine). */
fun mileSplits(points: List<RoutePoint>): List<MileSplit> {
    if (points.size < 2) return emptyList()
    val out = mutableListOf<MileSplit>()
    var cumM = 0.0; var nextMileM = 1609.344; var splitStartMs = points.first().ms; var mile = 1
    for (i in 1 until points.size) {
        cumM += DistanceAccumulator.haversineM(points[i-1].lat, points[i-1].lon, points[i].lat, points[i].lon)
        if (cumM >= nextMileM) {
            val splitMs = points[i].ms - splitStartMs
            out.add(MileSplit(mile, splitMs, if (splitMs > 0) 3600000.0 / splitMs else 0.0))
            mile++; nextMileM += 1609.344; splitStartMs = points[i].ms
        }
    }
    return out
}
fun tripToGpx(trip: Trip, points: List<RoutePoint>): String {
    val df = java.text.SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss'Z'", java.util.Locale.US).apply { timeZone = java.util.TimeZone.getTimeZone("UTC") }
    val sb = StringBuilder()
    sb.append("<?xml version=\"1.0\" encoding=\"UTF-8\"?>\n<gpx version=\"1.1\" creator=\"Trip Tracker\" xmlns=\"http://www.topografix.com/GPX/1/1\">\n<trk><name>Trip ")
    sb.append(df.format(java.util.Date(trip.startMs))).append("</name><trkseg>\n")
    for (p in points) {
        sb.append("<trkpt lat=\"%.6f\" lon=\"%.6f\">".format(p.lat, p.lon))
        if (!p.altM.isNaN()) sb.append("<ele>%.1f</ele>".format(p.altM))
        sb.append("<time>").append(df.format(java.util.Date(p.ms))).append("</time></trkpt>\n")
    }
    sb.append("</trkseg></trk></gpx>\n")
    return sb.toString()
}
