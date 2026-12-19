package com.therondunn007.triptracker

import kotlin.math.*

/** Pure trip state machine — no Android deps, unit-testable on JVM. */
object TripRules {
    const val START_MPH = 5.0
    /** Auto-start needs >= START_MPH sustained this long (brief spikes don't start). */
    const val START_SUSTAIN_MS = 10 * 1000L
    const val STOP_BELOW_MS = 5 * 60 * 1000L
    const val MAX_ACCURACY_M = 50f
    const val MAX_PLAUSIBLE_MPH = 160.0
}

enum class TripEvent { NONE, STARTED, STOPPED }

/** One recorded GPS point. Pure data, shared by store/service/replay. */
data class RoutePoint(val lat: Double, val lon: Double, val ms: Long, val mph: Double = 0.0, val altM: Double = Double.NaN)

class TripStateMachine {
    var recording = false; private set
    private var belowAccumMs: Long = 0
    private var lastFeedMs: Long = -1
    private var prevBelow = false
    private var aboveSinceMs: Long = -1
    private fun resetStopTimer() { belowAccumMs = 0; lastFeedMs = -1; prevBelow = false }
    /**
     * When the sustained-speed window that just auto-started a trip began
     * (first fix >=5 mph), so the trip start can be backdated to include
     * those 10 seconds. -1 for manual starts / no auto-start yet.
     */
    var autoStartWindowStartMs: Long = -1; private set

    fun manualStart(): TripEvent {
        if (recording) return TripEvent.NONE
        recording = true; resetStopTimer(); aboveSinceMs = -1; autoStartWindowStartMs = -1
        return TripEvent.STARTED
    }
    fun manualStop(): TripEvent {
        if (!recording) return TripEvent.NONE
        recording = false; resetStopTimer(); aboveSinceMs = -1; return TripEvent.STOPPED
    }
    /**
     * Feed current speed. Auto-starts once speed stays >=5 mph for 10
     * continuous seconds (a dip below 5 resets that timer, so brief
     * spikes don't start a trip); auto-stops after 5 continuous
     * minutes below 5.
     */
    fun onSpeed(mph: Double, nowMs: Long): TripEvent {
        if (!recording) {
            if (mph < TripRules.START_MPH) { aboveSinceMs = -1; return TripEvent.NONE }
            if (aboveSinceMs < 0) { aboveSinceMs = nowMs; return TripEvent.NONE }
            if (nowMs - aboveSinceMs >= TripRules.START_SUSTAIN_MS) {
                recording = true; resetStopTimer()
                autoStartWindowStartMs = aboveSinceMs; aboveSinceMs = -1
                return TripEvent.STARTED
            }
            return TripEvent.NONE
        }
        // Auto-stop accumulates time below 5 mph. A brief spike at/above
        // 5 (GPS multipath / accel phantom while parked — v1.16 bug: one
        // 250ms tick reset the whole 5 minutes, so it never fired) only
        // PAUSES the timer. Only sustained >=5 mph for 10 continuous
        // seconds (same rule as auto-start) resets it: real riding.
        if (lastFeedMs > 0 && prevBelow && nowMs > lastFeedMs)
            belowAccumMs += nowMs - lastFeedMs
        lastFeedMs = nowMs
        if (belowAccumMs >= TripRules.STOP_BELOW_MS) {
            recording = false; resetStopTimer(); aboveSinceMs = -1; return TripEvent.STOPPED
        }
        if (mph >= TripRules.START_MPH) {
            prevBelow = false
            if (aboveSinceMs < 0) aboveSinceMs = nowMs
            else if (nowMs - aboveSinceMs >= TripRules.START_SUSTAIN_MS) belowAccumMs = 0
            return TripEvent.NONE
        }
        prevBelow = true; aboveSinceMs = -1
        return TripEvent.NONE
    }
    fun belowForMs(nowMs: Long): Long = belowAccumMs + if (prevBelow && lastFeedMs > 0 && nowMs > lastFeedMs) nowMs - lastFeedMs else 0
}

data class Trip(
    val id: Long, val startMs: Long, val endMs: Long,
    val distanceMiles: Double, val maxMph: Double,
    val elevGainFt: Double = 0.0, val movingMs: Long = 0, val weather: String = ""
) {
    val durationMs get() = max(0L, endMs - startMs)
    /** Overall average: distance / total time (drops while parked). */
    val avgMph get() = if (durationMs > 0) distanceMiles / (durationMs / 3600000.0) else 0.0
    /** Moving average: distance / moving time (holds still while parked). */
    val movingAvgMph get() = if (movingMs > 0) distanceMiles / (movingMs / 3600000.0) else avgMph
}

/** Accumulates distance with jitter filtering. */
class DistanceAccumulator {
    var meters = 0.0; private set
    private var lastLat = Double.NaN; private var lastLon = Double.NaN; private var lastMs = 0L
    fun reset() { meters = 0.0; lastLat = Double.NaN; lastLon = Double.NaN; lastMs = 0 }
    /** Returns segment meters accepted (0 if filtered). */
    fun add(lat: Double, lon: Double, accuracyM: Float, nowMs: Long, speedMph: Double): Double {
        if (accuracyM > TripRules.MAX_ACCURACY_M) return 0.0
        if (lastLat.isNaN()) { lastLat = lat; lastLon = lon; lastMs = nowMs; return 0.0 }
        val seg = haversineM(lastLat, lastLon, lat, lon)
        val dt = (nowMs - lastMs) / 1000.0
        if (dt <= 0) return 0.0
        val impliedMph = seg / dt * 2.236936
        // GPS jump / teleport: reject, but move anchor so we don't stay stuck.
        if (impliedMph > TripRules.MAX_PLAUSIBLE_MPH) { lastLat = lat; lastLon = lon; lastMs = nowMs; return 0.0 }
        // Parked jitter: tiny segments at near-zero speed don't count, and
        // don't move the anchor (so real movement still measures from here).
        if (speedMph < 1.0 && seg < 10.0) return 0.0
        if (seg < 2.0) return 0.0
        meters += seg; lastLat = lat; lastLon = lon; lastMs = nowMs
        return seg
    }
    companion object {
        fun haversineM(lat1: Double, lon1: Double, lat2: Double, lon2: Double): Double {
            val r = 6371000.0
            val dLat = Math.toRadians(lat2 - lat1); val dLon = Math.toRadians(lon2 - lon1)
            val a = sin(dLat / 2).pow(2) + cos(Math.toRadians(lat1)) * cos(Math.toRadians(lat2)) * sin(dLon / 2).pow(2)
            return 2 * r * asin(sqrt(a))
        }
    }
}

/** One GPS fix buffered while watching (before a trip auto-starts). */
data class BufferedFix(
    val lat: Double, val lon: Double, val ms: Long,
    val mph: Double, val altM: Double = Double.NaN, val accuracyM: Float = 999f
)

/**
 * Rolling buffer of recent fixes while armed but not recording, so when
 * the sustained-5mph trigger fires the trip can include the trigger
 * window's time, distance, and route points. Keeps a little more than
 * the sustain window; older fixes are pruned.
 */
class TriggerBuffer(private val keepMs: Long = TripRules.START_SUSTAIN_MS + 20000L) {
    private val fixes = mutableListOf<BufferedFix>()
    fun add(fix: BufferedFix) {
        fixes.add(fix)
        fixes.removeAll { it.ms < fix.ms - keepMs }
    }
    fun clear() = fixes.clear()
    fun since(fromMs: Long): List<BufferedFix> = fixes.filter { it.ms >= fromMs }
}

data class TriggerReplay(val points: List<RoutePoint>, val maxMph: Double, val elevGainM: Double)

/**
 * Replay buffered trigger-window fixes into a fresh distance accumulator:
 * distance counts, route points are thinned to ~5s like live recording.
 */
fun replayTriggerWindow(fixes: List<BufferedFix>, dist: DistanceAccumulator): TriggerReplay {
    val points = mutableListOf<RoutePoint>()
    var maxMph = 0.0
    var elevGainM = 0.0
    var gainBaseAltM = Double.NaN
    var lastPointMs = Long.MIN_VALUE / 2
    for (f in fixes) {
        dist.add(f.lat, f.lon, f.accuracyM, f.ms, f.mph)
        if (f.mph > maxMph) maxMph = f.mph
        if (!f.altM.isNaN()) {
            if (gainBaseAltM.isNaN()) gainBaseAltM = f.altM
            val diff = f.altM - gainBaseAltM
            if (diff >= 3.0) { elevGainM += diff; gainBaseAltM = f.altM }
            else if (diff <= -3.0) gainBaseAltM = f.altM
        }
        if (f.ms - lastPointMs >= 5000) {
            points.add(RoutePoint(f.lat, f.lon, f.ms, f.mph, f.altM)); lastPointMs = f.ms
        }
    }
    return TriggerReplay(points, maxMph, elevGainM)
}

/**
 * When a trip saves and no destination pin is set, the pin auto-drops at
 * the trip's end (last recorded point). An existing pin is never moved.
 * Returns the point to pin, or null to leave the pin as-is.
 */
fun autoPinOnTripEnd(hasPin: Boolean, points: List<RoutePoint>): RoutePoint? =
    if (hasPin) null else points.lastOrNull()

/**
 * v1.19 (Theron's call): tapping Start watching clears any existing
 * destination pin, so a stale finish pin from the last ride never
 * carries into the next one. Clearing happens only when arming —
 * not on app open and not on Stop watching — and a pin dropped
 * after arming stays until removed or the next Start watching.
 * Returns the pin (lat to lon) that remains after arming: none.
 */
fun destinationPinAfterStartWatching(@Suppress("UNUSED_PARAMETER") pin: Pair<Double, Double>?): Pair<Double, Double>? = null

/**
 * v1.20: decides when the saved-trip list (and lifetime odometer) must
 * reload. TripStore bumps a version counter on every save/delete; the
 * 1s UI ticker compares it through this gate instead of re-parsing
 * trips.json every second. First check always refreshes (fresh screen /
 * fold-unfold recreate); after that only a changed version refreshes.
 * A trivial blip that is not saved never bumps the version, so it
 * causes no spurious reload.
 */
class HistoryRefreshGate {
    private var seenVersion = -1L
    /** True (once) when [currentVersion] differs from the last seen. */
    fun shouldRefresh(currentVersion: Long): Boolean {
        if (currentVersion == seenVersion) return false
        seenVersion = currentVersion
        return true
    }
    /** Record that the list now reflects [version] (explicit reloads:
     *  onResume, toggle, delete, weight change). */
    fun markSeen(version: Long) { seenVersion = version }
}

/**
 * Speed-gradient trail color (ARGB): stopped/slow = red, trip average =
 * yellow, trip max/best = green, smooth gradient between. Relative to
 * the trip's own speeds so it works for a bike ride or a drive.
 */
fun speedColorArgb(mph: Double, avgMph: Double, maxMph: Double): Int {
    val red = intArrayOf(230, 40, 30)
    val yellow = intArrayOf(245, 200, 30)
    val green = intArrayOf(35, 190, 70)
    val avg = if (avgMph > 0) avgMph else maxMph / 2
    val max = if (maxMph > avg) maxMph else avg * 1.5 + 1
    val (from, to, f) = when {
        mph <= 0 -> Triple(red, red, 0.0)
        mph < avg -> Triple(red, yellow, mph / avg)
        mph >= max -> Triple(green, green, 0.0)
        else -> Triple(yellow, green, (mph - avg) / (max - avg))
    }
    val t = f.coerceIn(0.0, 1.0)
    fun ch(i: Int) = (from[i] + (to[i] - from[i]) * t).roundToInt().coerceIn(0, 255)
    return (0xFF shl 24) or (ch(0) shl 16) or (ch(1) shl 8) or ch(2)
}

/** Average (distance/duration) and max speed of a route, for trail coloring. */
fun routeSpeedScale(points: List<RoutePoint>): Pair<Double, Double> {
    if (points.size < 2) return 0.0 to (points.firstOrNull()?.mph ?: 0.0)
    var meters = 0.0
    for (i in 1 until points.size)
        meters += DistanceAccumulator.haversineM(points[i - 1].lat, points[i - 1].lon, points[i].lat, points[i].lon)
    val hours = (points.last().ms - points.first().ms) / 3600000.0
    val avg = if (hours > 0) meters / 1609.344 / hours else 0.0
    return avg to points.maxOf { it.mph }
}

/**
 * Stops in a route, ONE red dot per stop (at the stop's centroid).
 * Derived from the recorded points every time the trail is drawn, so
 * improved detection also fixes dots on already-saved trips/replays.
 *
 * Why v1.17 missed a traffic-light stop: route points are thinned to
 * ~5s and GPS callbacks can stop entirely while stationary (2m minimum
 * distance), so a real light stop may leave only ONE point below 1 mph
 * — or none, just a long time gap between two nearby points. The old
 * rule (run below 1 mph spanning >=10s = 3 slow points) missed both.
 *
 * A stop is now any of:
 *  1. A run of points below 1.5 mph spanning >=5s (2 thinned points),
 *     staying in one place (slow rolling away is not a stop).
 *  2. A single point below 1.5 mph whose neighbouring segments both
 *     average slow (braking in / pulling away around a ~7s light).
 *  3. A time gap >=8s between points that barely moved (<25m and
 *     implied speed <2 mph): GPS went quiet because he was stopped.
 * Nearby detections merge into one dot.
 */
fun stopMarkers(points: List<RoutePoint>, minStopMs: Long = 5000L, maxMph: Double = 1.5): List<RoutePoint> {
    if (points.size < 2) return emptyList()
    fun distM(a: RoutePoint, b: RoutePoint) =
        DistanceAccumulator.haversineM(a.lat, a.lon, b.lat, b.lon)
    fun segMph(a: RoutePoint, b: RoutePoint): Double {
        val dt = (b.ms - a.ms) / 1000.0
        return if (dt > 0) distM(a, b) / dt * 2.236936 else Double.MAX_VALUE
    }
    // Candidate stops as (centroid point, startMs, endMs).
    val found = mutableListOf<Triple<RoutePoint, Long, Long>>()
    fun addStop(run: List<RoutePoint>) {
        if (run.isEmpty()) return
        found.add(Triple(
            RoutePoint(run.map { it.lat }.average(), run.map { it.lon }.average(),
                run[run.size / 2].ms, 0.0),
            run.first().ms, run.last().ms))
    }
    // 1+2: runs of slow points.
    var runStart = -1
    fun flush(runEnd: Int) {
        if (runStart < 0) return
        val run = points.subList(runStart, runEnd + 1)
        val span = run.last().ms - run.first().ms
        // Stayed in one place? (kills slow-rolling / creeping queues
        // that drift tens of metres while under the speed threshold)
        val cLat = run.map { it.lat }.average(); val cLon = run.map { it.lon }.average()
        val near = run.count {
            DistanceAccumulator.haversineM(it.lat, it.lon, cLat, cLon) <= 20.0 }
        val stayedPut = near >= (run.size + 1) / 2 &&
            distM(run.first(), run.last()) <= 30.0
        val singleLightStop = run.size == 1 && runStart > 0 && runEnd < points.size - 1 &&
            segMph(points[runStart - 1], run[0]) < 3.0 &&
            segMph(run[0], points[runEnd + 1]) < 3.0
        if (stayedPut && (span >= minStopMs || singleLightStop)) addStop(run)
        runStart = -1
    }
    for (i in points.indices) {
        if (points[i].mph < maxMph) { if (runStart < 0) runStart = i }
        else flush(i - 1)
    }
    flush(points.size - 1)
    // 3: GPS-quiet gaps while stopped.
    for (i in 1 until points.size) {
        val a = points[i - 1]; val b = points[i]
        if (b.ms - a.ms >= 8000 && distM(a, b) <= 25.0 && segMph(a, b) < 2.0)
            addStop(listOf(a, b))
    }
    // Merge detections of the same stop (overlap / near in time+place).
    val out = mutableListOf<RoutePoint>()
    var lastEnd = Long.MIN_VALUE / 2
    for ((marker, startMs, endMs) in found.sortedBy { it.second }) {
        val prev = out.lastOrNull()
        if (prev != null && startMs - lastEnd <= 30000 && distM(prev, marker) <= 40.0) {
            lastEnd = maxOf(lastEnd, endMs); continue
        }
        out.add(marker); lastEnd = endMs
    }
    return out
}

fun fmtDuration(ms: Long): String {
    val s = ms / 1000; val h = s / 3600; val m = (s % 3600) / 60; val sec = s % 60
    return if (h > 0) "%d:%02d:%02d".format(h, m, sec) else "%d:%02d".format(m, sec)
}

/** Slippy-map tile math (OpenStreetMap). Pure, unit-testable. */
object TileMath {
    const val MIN_ZOOM = 12
    /** Deepest zoom the map view allows. Past TILE_MAX_ZOOM the cached
     *  tiles are upscaled (z18 = 2x, z19 = 4x, z20 = 8x) so streets and
     *  the route get bigger without a bigger download. */
    const val MAX_ZOOM = 20
    /** Deepest zoom actually downloaded/cached. z18 for the 10 sq mi area
     *  would add ~1,600 tiles (nearly tripling the ~600-tile download),
     *  so deeper zooms upscale z17 tiles instead. */
    const val TILE_MAX_ZOOM = 17
    /** Lowest zoom cached as wide-area context. At display Zoom 12 the
     *  screen spans 15-30 miles — far beyond the downloaded ~3.2 mi box —
     *  so z8-11 tiles covering a much wider box are cached too and drawn
     *  underneath (ancestor fallback) so the map never shows blank void
     *  around the detailed area. Only a few dozen extra tiles. */
    const val TILE_MIN_ZOOM = 8
    /** Side of the wide context box cached at zooms below MIN_ZOOM. */
    const val CONTEXT_SIDE_MILES = 40.0
    /** Tile layers to draw for a display zoom, lowest first: each layer's
     *  cached tiles are drawn scaled to the display zoom, detailed tiles
     *  on top, so a missing detailed tile shows its ancestor beneath
     *  instead of blank background. Capped 5 levels below the tile zoom —
     *  deeper ancestors are covered by the layers above them. */
    fun fallbackLayers(displayZoom: Double): List<Int> {
        val tz = tileZoomFor(displayZoom)
        return (max(TILE_MIN_ZOOM, tz - 5)..tz).toList()
    }
    /** Ancestor of tile (z,x,y) at lower zoom bz (bz <= z). */
    fun ancestorOf(z: Int, x: Int, y: Int, bz: Int): Triple<Int, Int, Int> {
        val s = z - bz
        return Triple(bz, x shr s, y shr s)
    }
    /** On-screen size (px) of a tile cached at [tileZoom] when the map is
     *  displayed at [displayZoom]: 256 at equal zoom, doubling per level. */
    fun layerTilePx(displayZoom: Double, tileZoom: Int): Double =
        256.0 * 2.0.pow(displayZoom - tileZoom)
    /** Tile zoom to draw for a display zoom (capped at cached depth). */
    fun tileZoomFor(displayZoom: Int): Int = min(displayZoom, TILE_MAX_ZOOM)
    /** Fractional (pinch) zoom: draw tiles at floor(zoom), capped 12..17. */
    fun tileZoomFor(displayZoom: Double): Int =
        floor(displayZoom).toInt().coerceIn(MIN_ZOOM, TILE_MAX_ZOOM)
    /** Clamp any requested/persisted zoom into the allowed range. */
    fun clampZoom(z: Int): Int = z.coerceIn(MIN_ZOOM, MAX_ZOOM)
    fun clampZoom(z: Double): Double =
        if (z.isNaN()) 15.0 else z.coerceIn(MIN_ZOOM.toDouble(), MAX_ZOOM.toDouble())
    /** Upscale factor for tiles at a display zoom (1 at/below tile max). */
    fun upscaleFor(displayZoom: Int): Int = 1 shl max(0, displayZoom - TILE_MAX_ZOOM)
    /** Fractional upscale: z17.5 tiles drawn at 2^0.5 ≈ 1.41x, z20 at 8x. */
    fun upscaleFor(displayZoom: Double): Double =
        2.0.pow(displayZoom - tileZoomFor(displayZoom))
    /** Tile index range (x0..x1, y0..y1) at tile zoom [bz] whose drawn
     *  rects fully cover a [widthPx]x[heightPx] viewport centered on
     *  lat/lon at fractional [displayZoom]. Pure — harness-verified to
     *  cover the viewport at zooms 12, 12.5, 15, 17, 17.5, 20. */
    fun tilesCoveringViewport(
        centerLat: Double, centerLon: Double, displayZoom: Double,
        widthPx: Double, heightPx: Double, bz: Int
    ): IntArray {
        val tilePx = layerTilePx(displayZoom, bz)
        val cxWorld = (centerLon + 180.0) / 360.0 * 256.0 * 2.0.pow(displayZoom)
        val r = Math.toRadians(centerLat.coerceIn(-85.0511, 85.0511))
        val cyWorld = (1.0 - ln(tan(r) + 1.0 / cos(r)) / Math.PI) / 2.0 *
            256.0 * 2.0.pow(displayZoom)
        val x0 = floor((cxWorld - widthPx / 2) / tilePx).toInt()
        val x1 = floor((cxWorld + widthPx / 2) / tilePx).toInt()
        val y0 = floor((cyWorld - heightPx / 2) / tilePx).toInt()
        val y1 = floor((cyWorld + heightPx / 2) / tilePx).toInt()
        return intArrayOf(x0, x1, y0, y1)
    }
    fun lonToTileX(lon: Double, z: Int): Int = floor((lon + 180.0) / 360.0 * (1 shl z)).toInt()
    fun latToTileY(lat: Double, z: Int): Int {
        val r = Math.toRadians(lat)
        return floor((1.0 - ln(tan(r) + 1.0 / cos(r)) / Math.PI) / 2.0 * (1 shl z)).toInt()
    }
    fun tileXToLon(x: Int, z: Int): Double = x.toDouble() / (1 shl z) * 360.0 - 180.0
    fun tileYToLat(y: Int, z: Int): Double {
        val n = Math.PI - 2.0 * Math.PI * y / (1 shl z)
        return Math.toDegrees(atan(sinh(n)))
    }
    /** Tiles for a download centered on lat/lon: detailed zooms
     *  MIN..TILE_MAX cover a [sideMiles] square (~10 sq mi); context
     *  zooms TILE_MIN..MIN-1 cover a [CONTEXT_SIDE_MILES] square so
     *  zooming out / panning past the detailed box still shows map
     *  (ancestor fallback) instead of blank void. */
    fun tilesForArea(lat: Double, lon: Double, sideMiles: Double = 3.2): List<Triple<Int, Int, Int>> {
        val out = mutableListOf<Triple<Int, Int, Int>>()
        for (z in TILE_MIN_ZOOM..TILE_MAX_ZOOM) {
            val side = if (z < MIN_ZOOM) max(sideMiles, CONTEXT_SIDE_MILES) else sideMiles
            val halfKm = side / 2 * 1.609344
            val dLat = halfKm / 110.574
            val dLon = halfKm / (111.320 * cos(Math.toRadians(lat)))
            val x0 = lonToTileX(lon - dLon, z); val x1 = lonToTileX(lon + dLon, z)
            val y0 = latToTileY(lat + dLat, z); val y1 = latToTileY(lat - dLat, z)
            for (x in x0..x1) for (y in y0..y1) out.add(Triple(z, x, y))
        }
        return out
    }
}

/** Pure map gesture / projection math — pinch, pan, pin hit-test.
 *  World pixels at fractional zoom z: scale = 256 * 2^z. No Android
 *  deps, unit-testable on JVM. */
object MapMath {
    fun worldScale(zoom: Double): Double = 256.0 * 2.0.pow(TileMath.clampZoom(zoom))
    fun worldX(lon: Double, zoom: Double): Double = (lon + 180.0) / 360.0 * worldScale(zoom)
    fun worldY(lat: Double, zoom: Double): Double {
        val r = Math.toRadians(lat.coerceIn(-85.0511, 85.0511))
        return (1.0 - ln(tan(r) + 1.0 / cos(r)) / Math.PI) / 2.0 * worldScale(zoom)
    }
    fun lonForWorldX(x: Double, zoom: Double): Double =
        (x / worldScale(zoom) * 360.0 - 180.0).coerceIn(-180.0, 180.0)
    fun latForWorldY(y: Double, zoom: Double): Double {
        val n = Math.PI - 2.0 * Math.PI * y / worldScale(zoom)
        return Math.toDegrees(atan(sinh(n))).coerceIn(-85.0511, 85.0511)
    }
    /** Pinch: spreading fingers (span grows) zooms in; pinching zooms out. */
    fun pinchZoom(startZoom: Double, startSpanPx: Double, currentSpanPx: Double): Double {
        if (startSpanPx <= 0.0 || currentSpanPx <= 0.0) return TileMath.clampZoom(startZoom)
        return TileMath.clampZoom(startZoom + ln(currentSpanPx / startSpanPx) / ln(2.0))
    }
    /** Pan: finger drags by (dxPx, dyPx); map follows the finger, so the
     *  center moves the opposite way in world pixels. Returns lat to lon. */
    fun pannedCenter(centerLat: Double, centerLon: Double,
                     dxPx: Double, dyPx: Double, zoom: Double): Pair<Double, Double> {
        val cx = worldX(centerLon, zoom) - dxPx
        val cy = worldY(centerLat, zoom) - dyPx
        return latForWorldY(cy, zoom) to lonForWorldX(cx, zoom)
    }
    /** Lat/lon under a screen point, given map center + view size. */
    fun screenToLatLon(xPx: Double, yPx: Double, viewW: Double, viewH: Double,
                       centerLat: Double, centerLon: Double, zoom: Double): Pair<Double, Double> {
        val wx = worldX(centerLon, zoom) + (xPx - viewW / 2.0)
        val wy = worldY(centerLat, zoom) + (yPx - viewH / 2.0)
        return latForWorldY(wy, zoom) to lonForWorldX(wx, zoom)
    }
    /** Center that keeps [focusLat]/[focusLon] under the pinch focus point
     *  after zooming to [newZoom] (focal pinch zoom). Returns lat to lon. */
    fun centerForFocus(focusLat: Double, focusLon: Double,
                       focusXPx: Double, focusYPx: Double,
                       viewW: Double, viewH: Double, newZoom: Double): Pair<Double, Double> {
        val cx = worldX(focusLon, newZoom) - (focusXPx - viewW / 2.0)
        val cy = worldY(focusLat, newZoom) - (focusYPx - viewH / 2.0)
        return latForWorldY(cy, newZoom) to lonForWorldX(cx, newZoom)
    }
    /** Screen point of a lat/lon, given map center + view size. x to y. */
    fun latLonToScreen(lat: Double, lon: Double, viewW: Double, viewH: Double,
                       centerLat: Double, centerLon: Double, zoom: Double): Pair<Double, Double> =
        (worldX(lon, zoom) - worldX(centerLon, zoom) + viewW / 2.0) to
            (worldY(lat, zoom) - worldY(centerLat, zoom) + viewH / 2.0)

    enum class LongPressAction { DROP_OR_MOVE, REMOVE }
    /** The pin is removed ONLY by long-pressing directly on the pin
     *  itself; a long-press anywhere else drops/moves it there. */
    fun longPressAction(hasPin: Boolean, touchOnPin: Boolean): LongPressAction =
        if (hasPin && touchOnPin) LongPressAction.REMOVE else LongPressAction.DROP_OR_MOVE
    /** Generous circular hit test around the pin's visual center. */
    fun isOnPin(touchX: Double, touchY: Double, pinCenterX: Double, pinCenterY: Double,
                radiusPx: Double): Boolean {
        val dx = touchX - pinCenterX; val dy = touchY - pinCenterY
        return dx * dx + dy * dy <= radiusPx * radiusPx
    }
    /** Straight-line distance in miles (for the destination label). */
    fun straightLineMiles(lat1: Double, lon1: Double, lat2: Double, lon2: Double): Double =
        DistanceAccumulator.haversineM(lat1, lon1, lat2, lon2) / 1609.344

    enum class PinLabelPlacement { ABOVE_PIN, BOTTOM_RIGHT }
    /**
     * Where the '🏁 X mi' destination-distance label goes (v1.13):
     * while the checkered pin is on screen the label sits above the pin
     * (as before, clamped inside the map edges); once the user scrolls /
     * pans / zooms so the pin leaves the viewport, the label pins to the
     * map's bottom-right corner instead (legend is top-right, zoom badge
     * top-left, attribution bottom-left, so it overlaps none of them).
     * Scrolling the pin back into view returns the label above the pin.
     * Pin visibility is judged by the pin tip point inside the viewport
     * (edges inclusive). Returns placement to (textLeftX, baselineY).
     */
    fun pinDistanceLabel(pinX: Double, pinY: Double,
                         viewW: Double, viewH: Double, labelW: Double,
                         aboveOffsetPx: Double, minBaselinePx: Double,
                         marginPx: Double, bottomBaselinePx: Double):
            Pair<PinLabelPlacement, Pair<Double, Double>> {
        val pinOnScreen = pinX in 0.0..viewW && pinY in 0.0..viewH
        return if (pinOnScreen) {
            val lx = (pinX - labelW / 2).coerceIn(
                marginPx, max(marginPx, viewW - labelW - marginPx))
            val ly = (pinY - aboveOffsetPx).coerceAtLeast(minBaselinePx)
            PinLabelPlacement.ABOVE_PIN to (lx to ly)
        } else {
            val lx = max(marginPx, viewW - labelW - marginPx)
            PinLabelPlacement.BOTTOM_RIGHT to (lx to bottomBaselinePx)
        }
    }
}

/** Cycling calorie estimate (MET by avg moving speed). Estimate only. */
fun estimateCalories(distanceMiles: Double, movingMs: Long, elevGainFt: Double, weightLb: Double): Int {
    if (movingMs <= 0 || distanceMiles <= 0) return 0
    val hrs = movingMs / 3600000.0
    val avg = distanceMiles / hrs
    val met = when { avg < 10 -> 6.0; avg < 12 -> 8.0; avg < 14 -> 10.0; avg < 16 -> 12.0; else -> 14.0 }
    val kg = weightLb * 0.453592
    return (met * kg * hrs + elevGainFt * 0.05).toInt()
}

/** Snapshot of a trip replay at one moment, synced to recorded timestamps. */
data class ReplayState(
    val lat: Double, val lon: Double, val mph: Double,
    val distanceMiles: Double, val elapsedMs: Long,
    val elevationFt: Double, val avgMph: Double, val movingAvgMph: Double = 0.0,
    val bearingDeg: Float, val pointIndex: Int
)

/** Replays recorded route points: interpolates position/speed/elevation
 *  between points by their recorded timestamps, so playback shows the
 *  trip as it happened. Pure logic, unit-testable on JVM. */
class TripReplay(rawPoints: List<RoutePoint>) {
    val points: List<RoutePoint> = rawPoints.sortedBy { it.ms }
    val startMs: Long = points.firstOrNull()?.ms ?: 0L
    val durationMs: Long = if (points.size >= 2) max(0L, points.last().ms - startMs) else 0L
    private val cumMeters = DoubleArray(points.size)
    private val cumMovingMs = LongArray(points.size)
    val totalMiles: Double
    init {
        var acc = 0.0
        for (i in points.indices) {
            if (i > 0) {
                acc += DistanceAccumulator.haversineM(
                    points[i - 1].lat, points[i - 1].lon, points[i].lat, points[i].lon)
                // Segment counts as moving if either end was >=1 mph.
                cumMovingMs[i] = cumMovingMs[i - 1] +
                    if (points[i - 1].mph >= 1.0 || points[i].mph >= 1.0)
                        max(0L, points[i].ms - points[i - 1].ms) else 0L
            }
            cumMeters[i] = acc
        }
        totalMiles = acc / 1609.344
    }
    private fun bearing(a: RoutePoint, b: RoutePoint): Float {
        val dLon = Math.toRadians(b.lon - a.lon)
        val lat1 = Math.toRadians(a.lat); val lat2 = Math.toRadians(b.lat)
        val y = sin(dLon) * cos(lat2)
        val x = cos(lat1) * sin(lat2) - sin(lat1) * cos(lat2) * cos(dLon)
        return ((Math.toDegrees(atan2(y, x)) + 360.0) % 360.0).toFloat()
    }
    /** State at [elapsedMs] into the trip (clamped to 0..duration). */
    fun stateAt(elapsedMs: Long): ReplayState {
        if (points.isEmpty()) return ReplayState(Double.NaN, Double.NaN, 0.0, 0.0, 0, Double.NaN, 0.0, 0.0, -1f, -1)
        val t = elapsedMs.coerceIn(0L, durationMs)
        val targetMs = startMs + t
        // Last point at or before target (binary search).
        var lo = 0; var hi = points.size - 1
        while (lo < hi) {
            val mid = (lo + hi + 1) / 2
            if (points[mid].ms <= targetMs) lo = mid else hi = mid - 1
        }
        val i = lo
        val a = points[i]
        if (i >= points.size - 1) {
            return ReplayState(a.lat, a.lon, a.mph, totalMiles, t,
                if (a.altM.isNaN()) Double.NaN else a.altM * 3.28084,
                avgAt(totalMiles, t), avgAt(totalMiles, cumMovingMs.lastOrNull() ?: 0L),
                if (points.size >= 2) bearing(points[points.size - 2], a) else -1f, i)
        }
        val b = points[i + 1]
        val span = max(1L, b.ms - a.ms)
        val f = ((targetMs - a.ms).toDouble() / span).coerceIn(0.0, 1.0)
        val segM = cumMeters[i + 1] - cumMeters[i]
        val distMi = (cumMeters[i] + segM * f) / 1609.344
        val altFt = when {
            a.altM.isNaN() && b.altM.isNaN() -> Double.NaN
            a.altM.isNaN() -> b.altM * 3.28084
            b.altM.isNaN() -> a.altM * 3.28084
            else -> (a.altM + (b.altM - a.altM) * f) * 3.28084
        }
        return ReplayState(
            a.lat + (b.lat - a.lat) * f, a.lon + (b.lon - a.lon) * f,
            a.mph + (b.mph - a.mph) * f, distMi, t, altFt,
            avgAt(distMi, t),
            avgAt(distMi, cumMovingMs[i] + if (a.mph >= 1.0 || b.mph >= 1.0) (span * f).toLong() else 0L),
            bearing(a, b), i)
    }
    private fun avgAt(miles: Double, elapsedMs: Long): Double =
        if (elapsedMs > 0) miles / (elapsedMs / 3600000.0) else 0.0
    /** Route points up to [elapsedMs], plus the interpolated current
     *  position as the last point — the progressive trail. */
    fun trailAt(elapsedMs: Long): List<RoutePoint> {
        if (points.isEmpty()) return emptyList()
        val s = stateAt(elapsedMs)
        val done = points.take(s.pointIndex + 1)
        return if (s.lat.isNaN()) done
            else done + RoutePoint(s.lat, s.lon, startMs + s.elapsedMs, s.mph)
    }
}

/**
 * Auto-center rule (v1.16): center the map once on the first good
 * GPS fix after Start watching, or on open if a recent good fix
 * already exists. "Good" = accuracy <= 50 m. Once centered, normal
 * follow rules apply (drag pauses, ⌖ Me resumes).
 */
object AutoCenter {
    const val GOOD_ACCURACY_M = 50f
    const val RECENT_FIX_MS = 30_000L
    fun shouldCenter(alreadyCentered: Boolean, lat: Double, accuracyM: Float,
                     fixMs: Long, armMs: Long, nowMs: Long): Boolean {
        if (alreadyCentered || lat.isNaN() || fixMs <= 0L) return false
        if (accuracyM < 0f || accuracyM > GOOD_ACCURACY_M) return false
        val afterArm = armMs > 0L && fixMs >= armMs
        val recent = nowMs - fixMs in 0..RECENT_FIX_MS
        return afterArm || recent
    }
}

/**
 * Real-time speed fusion (v1.14): GPS Doppler speed is the anchor,
 * corrected at every fix; linear acceleration along the direction of
 * travel is integrated between fixes so the readout reacts in ~200 ms
 * instead of waiting for the next 1 Hz GPS fix. A Kalman-style gain
 * weights each GPS fix by its reported speed accuracy, so a good fix
 * snaps the estimate true (drift can't accumulate) while a poor fix
 * only nudges it. Derived position speed is a sanity check: if Doppler
 * and derived disagree badly and derived agrees with the prediction,
 * Doppler is distrusted. Single-fix spikes are rejected by an
 * innovation gate; three consistent "outliers" in a row reacquire
 * (real speed really did change that fast / GPS recovered).
 * Stationary detection: quiet accelerometer + near-zero GPS speed
 * snaps to exactly 0 — no jitter creep while parked.
 * Pure logic, unit-testable on JVM with simulated streams.
 */
class SpeedFusion {
    var speedMps = 0.0; private set
    var stationary = true; private set
    /** Estimate variance (m/s)^2 — grows between fixes, shrinks on GPS. */
    private var p = 1.0
    private var lastAccelMs = -1L
    private var lastGpsMs = -1L
    /** EMA of horizontal accel magnitude squared (quiet-phone detector). */
    private var accelMagSqEma = 0.0
    /** Forward-accel bias learned while stationary (sensor offset/tilt). */
    private var accelBias = 0.0
    private var outlierStreak = 0
    private var outlierSign = 0
    /** Display speed is the fused speed itself (no extra tuning). */
    val displayMph: Double get() = mph

    val mph: Double get() = if (speedMps < 0.22) 0.0 else speedMps * 2.236936

    fun reset() {
        speedMps = 0.0; stationary = true; p = 1.0
        lastAccelMs = -1; lastGpsMs = -1; accelMagSqEma = 0.0
        accelBias = 0.0; outlierStreak = 0; outlierSign = 0
    }

    /**
     * Accelerometer sample: [forwardMps2] is linear acceleration
     * projected onto the direction of travel (positive = speeding up),
     * [horizMagMps2] the horizontal magnitude (for stationary/variance).
     * Call at sensor rate (~50 Hz); integration is dt-based.
     */
    fun onAccel(forwardMps2: Double, horizMagMps2: Double, nowMs: Long) {
        accelMagSqEma = accelMagSqEma * 0.95 + horizMagMps2 * horizMagMps2 * 0.05
        if (stationary) {
            // Learn sensor bias while parked; speed stays pinned at 0.
            accelBias = accelBias * 0.98 + forwardMps2 * 0.02
            speedMps = 0.0; lastAccelMs = nowMs
            return
        }
        if (lastAccelMs < 0) { lastAccelMs = nowMs; return }
        val dt = (nowMs - lastAccelMs) / 1000.0
        lastAccelMs = nowMs
        if (dt <= 0.0 || dt > 0.25) return // gap: don't integrate blind
        var a = (forwardMps2 - accelBias).coerceIn(-3.5, 3.5)
        if (abs(a) < 0.08) a = 0.0 // deadband: residual vibration
        speedMps = (speedMps + a * dt).coerceIn(0.0, TripRules.MAX_PLAUSIBLE_MPH / 2.236936)
        p += dt * 0.05 // uncertainty grows until next GPS correction
    }

    /**
     * GPS fix: [dopplerMps] = Location.speed (null if unavailable),
     * [speedAccMps] = Location.speedAccuracy (<=0 if unknown),
     * [derivedMps] = position-difference speed (null if unavailable).
     * Returns fused mph.
     */
    fun onGps(dopplerMps: Double?, speedAccMps: Double, derivedMps: Double?, nowMs: Long): Double {
        lastGpsMs = nowMs
        var z: Double
        var r: Double // measurement variance
        if (dopplerMps != null && dopplerMps.isFinite()) {
            z = dopplerMps
            val acc = if (speedAccMps > 0) speedAccMps.coerceIn(0.1, 3.0) else 0.5
            r = acc * acc
            // Sanity check vs derived: Doppler far from both derived and
            // prediction while derived matches prediction -> distrust it.
            if (derivedMps != null && derivedMps.isFinite() &&
                abs(dopplerMps - derivedMps) > 3.0 &&
                abs(derivedMps - speedMps) < abs(dopplerMps - speedMps)) {
                z = derivedMps; r = max(r, 1.0)
            }
        } else if (derivedMps != null && derivedMps.isFinite()) {
            z = derivedMps; r = 1.0 // derived is noisier than Doppler
        } else return mph
        z = z.coerceIn(0.0, TripRules.MAX_PLAUSIBLE_MPH / 2.236936)

        // Stationary: quiet phone + near-zero GPS speed = parked.
        val quiet = accelMagSqEma < 0.06 // RMS horizontal accel < ~0.25 m/s^2
        if (z < 0.45 && quiet) {
            stationary = true; speedMps = 0.0; p = 0.01
            outlierStreak = 0; return 0.0
        }
        if (z >= 0.8 || !quiet) stationary = false

        val innov = z - speedMps
        // Innovation gate: a jump bigger than physics + accuracy allows
        // in one fix is a spike — unless it persists (reacquire).
        val gate = 3.0 + 2.5 * sqrt(r) + 2.0 * sqrt(p)
        if (abs(innov) > gate && !stationary) {
            val sign = if (innov > 0) 1 else -1
            outlierStreak = if (sign == outlierSign) outlierStreak + 1 else 1
            outlierSign = sign
            if (outlierStreak < 3) { return mph } // spike rejected
            speedMps = z; p = r; outlierStreak = 0 // reacquired
            return mph
        }
        outlierStreak = 0
        // Adaptive: a real, sustained change (hard accel/brake the
        // accelerometer partly missed) inflates uncertainty so the
        // filter follows fast instead of lagging behind averaging.
        if (abs(innov) > 1.0) p += min(innov * innov * 0.25, 2.0)
        val k = p / (p + r)
        speedMps = (speedMps + k * innov).coerceAtLeast(0.0)
        p = (1.0 - k) * p
        if (speedMps < 0.22 && z < 0.45) speedMps = 0.0
        return mph
    }

    /**
     * Periodic tick (UI/trigger rate). GPS dropout: with no fix for a
     * while and a quiet accelerometer, decay toward 0 rather than
     * freezing at the last speed forever.
     */
    fun onTick(nowMs: Long): Double {
        if (!stationary && lastGpsMs > 0 && nowMs - lastGpsMs > 8000 && accelMagSqEma < 0.06) {
            speedMps *= 0.9
            if (speedMps < 0.3) { speedMps = 0.0; stationary = true }
        }
        return mph
    }
}
