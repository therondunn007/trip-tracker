package com.therondunn007.triptracker
fun check(name: String, cond: Boolean) { println((if (cond) "PASS " else "FAIL ") + name); if (!cond) kotlin.system.exitProcess(1) }
fun main() {
    val m = TripStateMachine()
    check("no start at 4.9", m.onSpeed(4.9, 0) == TripEvent.NONE && !m.recording)
    // sustained trigger: >=5 mph must hold 10 continuous seconds
    check("spike at 5.0 no instant start", m.onSpeed(5.0, 1000) == TripEvent.NONE && !m.recording)
    check("9.9s sustained no start", m.onSpeed(8.0, 1000 + 9900) == TripEvent.NONE && !m.recording)
    check("dip below 5 resets sustain timer", m.onSpeed(4.9, 1000 + 9950) == TripEvent.NONE && !m.recording)
    check("back above 5 restarts timer", m.onSpeed(6.0, 12000) == TripEvent.NONE && !m.recording)
    check("9.9s after dip still no start", m.onSpeed(6.0, 12000 + 9900) == TripEvent.NONE && !m.recording)
    check("auto-start at 10s sustained", m.onSpeed(5.0, 12000 + 10000) == TripEvent.STARTED && m.recording)
    check("trip start backdated to window start", m.autoStartWindowStartMs == 12000L)
    // trigger-window buffer: distance/points during the 10s count
    val buf = TriggerBuffer()
    for (i in 0..10) buf.add(BufferedFix(30.0 + i * 0.0001, -85.0, 12000L + i * 1000, 8.0, 10.0, 5f))
    val distW = DistanceAccumulator()
    val replayW = replayTriggerWindow(buf.since(m.autoStartWindowStartMs), distW)
    check("trigger window distance counts", distW.meters > 100 && distW.meters < 125)
    check("trigger window points kept thinned", replayW.points.size == 3 &&
        replayW.points.first().ms == 12000L && replayW.points.last().ms == 22000L)
    check("trigger window max mph", replayW.maxMph == 8.0)
    check("buffer prunes old fixes", buf.since(0).size == 11 && run {
        buf.add(BufferedFix(30.01, -85.0, 12000L + 60000, 0.0)); buf.since(0).size == 1 })
    // auto-pin at trip end only when no pin set
    val endPts = listOf(RoutePoint(30.0, -85.0, 0), RoutePoint(30.01, -85.01, 60000))
    check("auto-pin drops at trip end when no pin", autoPinOnTripEnd(false, endPts) == endPts.last())
    check("auto-pin leaves existing pin untouched", autoPinOnTripEnd(true, endPts) == null)
    check("auto-pin no points no pin", autoPinOnTripEnd(false, emptyList()) == null)
    // v1.19: Start watching clears any existing destination pin;
    // trip-end auto-drop still fills in when no pin exists (above),
    // and a pin dropped after arming is untouched by arming logic.
    check("start watching clears existing pin",
        destinationPinAfterStartWatching(30.2139 to -85.6721) == null)
    check("start watching with no pin stays no pin",
        destinationPinAfterStartWatching(null) == null)
    // Full lifecycle: old pin -> Start watching clears it -> new pin
    // dropped after arming stays -> trip end leaves that pin alone.
    var pinState: Pair<Double, Double>? = 30.0 to -85.0
    pinState = destinationPinAfterStartWatching(pinState)
    check("lifecycle pin cleared on arm", pinState == null)
    pinState = 30.01 to -85.01 // dropped after arming
    check("lifecycle pin dropped after arming stays at trip end",
        pinState == (30.01 to -85.01) && autoPinOnTripEnd(pinState != null, endPts) == null)
    // And with the pin cleared and none dropped, trip end auto-drops.
    check("lifecycle cleared pin auto-drops at trip end",
        autoPinOnTripEnd(destinationPinAfterStartWatching(pinState) != null, endPts) == endPts.last())
    // speed-gradient trail colors: red stopped, yellow average, green max
    fun rgb(c: Int) = Triple((c shr 16) and 0xFF, (c shr 8) and 0xFF, c and 0xFF)
    check("color stopped is red", rgb(speedColorArgb(0.0, 10.0, 20.0)) == Triple(230, 40, 30))
    check("color average is yellow", rgb(speedColorArgb(10.0, 10.0, 20.0)) == Triple(245, 200, 30))
    check("color max is green", rgb(speedColorArgb(20.0, 10.0, 20.0)) == Triple(35, 190, 70))
    check("color above max stays green", rgb(speedColorArgb(30.0, 10.0, 20.0)) == Triple(35, 190, 70))
    val midLow = rgb(speedColorArgb(5.0, 10.0, 20.0)) // halfway red->yellow
    check("color midpoint red-yellow gradient", midLow.first in 235..240 && midLow.second in 115..125)
    val midHigh = rgb(speedColorArgb(15.0, 10.0, 20.0)) // halfway yellow->green
    check("color midpoint yellow-green gradient", midHigh.first in 135..145 && midHigh.second in 190..200)
    val scalePts = listOf(RoutePoint(30.0, -85.0, 0, 5.0), RoutePoint(30.01, -85.0, 360000, 15.0))
    val (scAvg, scMax) = routeSpeedScale(scalePts)
    check("route speed scale avg/max", scAvg in 6.5..7.5 && scMax == 15.0)
    // stop markers: clustered, one dot per obvious stop
    val stopPts = mutableListOf<RoutePoint>()
    stopPts.add(RoutePoint(30.0, -85.0, 0, 10.0))
    for (i in 1..6) stopPts.add(RoutePoint(30.001, -85.0, i * 5000L, 0.0)) // 25s stopped
    stopPts.add(RoutePoint(30.002, -85.0, 35000, 12.0))
    stopPts.add(RoutePoint(30.003, -85.0, 40000, 0.5)) // brief slow, not a stop
    stopPts.add(RoutePoint(30.004, -85.0, 45000, 12.0))
    for (i in 0..4) stopPts.add(RoutePoint(30.005, -85.0, 50000L + i * 5000, 0.2)) // 20s stop
    val stops = stopMarkers(stopPts)
    check("stop clustering one dot per stop", stops.size == 2)
    check("stop dot at stop location", kotlin.math.abs(stops[0].lat - 30.001) < 0.0001 &&
        kotlin.math.abs(stops[1].lat - 30.005) < 0.0001)
    check("no stops when always moving", stopMarkers(listOf(
        RoutePoint(30.0, -85.0, 0, 10.0), RoutePoint(30.01, -85.0, 60000, 10.0))).isEmpty())
    check("brief slowdown is not a stop", stopMarkers(listOf(
        RoutePoint(30.0, -85.0, 0, 12.0), RoutePoint(30.001, -85.0, 5000, 0.0),
        RoutePoint(30.002, -85.0, 10000, 12.0))).isEmpty())
    // v1.18: ~7s traffic-light stop. Points thinned to 5s: one stopped
    // point, slow braking/pull-away segments either side.
    check("7s traffic-light stop gets a dot", stopMarkers(listOf(
        RoutePoint(30.00000, -85.0, 0, 10.0),
        RoutePoint(30.00005, -85.0, 5000, 0.0),
        RoutePoint(30.00010, -85.0, 10000, 6.0),
        RoutePoint(30.00100, -85.0, 15000, 12.0))).size == 1)
    // GPS went quiet at the light: no slow point at all, just a 20s
    // gap between two nearby points.
    check("GPS-quiet light stop gets a dot", stopMarkers(listOf(
        RoutePoint(30.00000, -85.0, 0, 10.0),
        RoutePoint(30.00005, -85.0, 5000, 4.0),
        RoutePoint(30.00008, -85.0, 25000, 5.0),
        RoutePoint(30.00100, -85.0, 30000, 12.0))).size == 1)
    // Slow roll at ~2.5 mph through a turn: no dot.
    val rollPts = (0..6).map { RoutePoint(30.0 + it * 0.00005, -85.0, it * 5000L, 2.5) }
    check("slow roll is not a stop", stopMarkers(rollPts).isEmpty())
    // Creeping below threshold but drifting away: no dot.
    val creepPts = (0..8).map { RoutePoint(30.0 + it * 0.0001, -85.0, it * 5000L, 1.0) }
    check("creeping queue is not a stop", stopMarkers(creepPts).isEmpty())
    // Long stop = exactly one dot even with a GPS-quiet gap inside it.
    val longPts = mutableListOf(RoutePoint(30.0, -85.0, 0, 10.0))
    for (i in 1..4) longPts.add(RoutePoint(30.0001, -85.0, i * 5000L, 0.0))
    longPts.add(RoutePoint(30.00012, -85.0, 60000, 0.0))
    longPts.add(RoutePoint(30.001, -85.0, 65000, 12.0))
    check("long stop is one dot", stopMarkers(longPts).size == 1)
    check("still recording at speed", m.onSpeed(40.0, 60000) == TripEvent.NONE)
    // below 5 accumulating; brief spike pauses, sustained riding resets
    check("below starts timer", m.onSpeed(0.0, 120000) == TripEvent.NONE)
    check("below 4:00 no stop", m.onSpeed(2.0, 120000 + 240000) == TripEvent.NONE && m.recording)
    check("brief spike does not reset", m.onSpeed(30.0, 120000 + 241000) == TripEvent.NONE && m.belowForMs(120000 + 241000) >= 240000)
    check("back below resumes accumulation", m.onSpeed(0.0, 120000 + 242000) == TripEvent.NONE && m.recording)
    check("sustained riding resets timer", run {
        var t = 120000L + 243000
        while (t <= 120000L + 254000) { m.onSpeed(12.0, t); t += 1000 }
        m.recording && m.belowForMs(t) == 0L })
    check("below again", m.onSpeed(0.0, 500000) == TripEvent.NONE)
    check("below 4:59 still recording", m.onSpeed(0.0, 500000 + 299999) == TripEvent.NONE && m.recording)
    check("auto-stop at 5:00 below", m.onSpeed(0.0, 500000 + 300000) == TripEvent.STOPPED && !m.recording)
    // v1.17 regression: ride, park 6 min at 0 mph with a phantom >=5 mph
    // spike every minute (Theron: mph 0, stopped ~10 min, no auto-stop)
    val m2 = TripStateMachine(); m2.manualStart()
    var ev = TripEvent.NONE; var t2 = 0L
    while (t2 <= 360000 && ev == TripEvent.NONE) {
        val mph = if (t2 % 60000L == 30000L) 8.0 else 0.0 // 1s spike each minute
        ev = m2.onSpeed(mph, t2); t2 += 1000
    }
    check("parked with spikes auto-stops ~5min", ev == TripEvent.STOPPED && t2 in 300000..312000)
    // slow traffic: repeated 9s bursts above 5 never reset, but pause —
    // 5 min accumulated below still stops (not riding sustained)
    val m3 = TripStateMachine(); m3.manualStart()
    var ev3 = TripEvent.NONE; var t3 = 0L
    while (t3 <= 900000 && ev3 == TripEvent.NONE) {
        ev3 = m3.onSpeed(if (t3 % 20000L < 9000) 7.0 else 2.0, t3); t3 += 1000
    }
    check("bursts pause not reset, eventually stops", ev3 == TripEvent.STOPPED)
    // real resumption mid-countdown keeps trip alive indefinitely
    val m4 = TripStateMachine(); m4.manualStart()
    var t4 = 0L; var ev4 = TripEvent.NONE
    while (t4 <= 720000 && ev4 == TripEvent.NONE) {
        val mph = if ((t4 / 240000) % 2L == 0L) 0.0 else 12.0 // 4min stop / 4min ride
        ev4 = m4.onSpeed(mph, t4); t4 += 1000
    }
    check("stop-ride cycles never auto-stop", ev4 == TripEvent.NONE && m4.recording)
    // moving vs overall average: 10 mi, 1h moving, 2h total
    val tAvg = Trip(1, 0, 7200000, 10.0, 20.0, 0.0, 3600000)
    check("overall avg drops with parked time", tAvg.avgMph == 5.0)
    check("moving avg holds parked", tAvg.movingAvgMph == 10.0)
    check("moving avg fallback no movingMs", Trip(2, 0, 3600000, 10.0, 20.0).movingAvgMph == 10.0)
    // replay: ride 60s, park 60s — moving avg at end >> overall avg
    val rpAvg = TripReplay(listOf(
        RoutePoint(30.0, -85.0, 0, 12.0), RoutePoint(30.005, -85.0, 60000, 0.0),
        RoutePoint(30.005, -85.0, 120000, 0.0)))
    val endState = rpAvg.stateAt(120000)
    check("replay moving avg > overall after park", endState.movingAvgMph > endState.avgMph * 1.5)
    check("manual start", m.manualStart() == TripEvent.STARTED)
    check("manual stop", m.manualStop() == TripEvent.STOPPED)
    check("manual stop when idle", m.manualStop() == TripEvent.NONE)
    // distance jitter
    val d = DistanceAccumulator()
    d.add(30.2139, -85.6721, 5f, 0, 0.0)
    d.add(30.21395, -85.67215, 5f, 5000, 0.0) // ~7m jitter parked
    check("parked jitter ignored", d.meters == 0.0)
    d.add(30.2239, -85.6721, 5f, 60000, 40.0) // ~1112m north
    check("real segment counted", d.meters > 1000 && d.meters < 1200)
    val before = d.meters
    d.add(31.0, -86.0, 5f, 61000, 40.0) // teleport
    check("teleport rejected", d.meters == before)
    d.add(30.2240, -85.6721, 200f, 62000, 40.0) // poor accuracy
    check("poor accuracy rejected", d.meters == before)
    // tiles ~10 sq mi at Panama City
    val tiles = TileMath.tilesForArea(30.2139, -85.6721)
    println("tiles for 10 sq mi z12-17: " + tiles.size)
    check("tile count sane 400-900", tiles.size in 400..900)
    check("tile roundtrip", kotlin.math.abs(TileMath.tileYToLat(TileMath.latToTileY(30.2139, 15), 15) - 30.2139) < 0.02)
    // deeper zoom: display to z20, tiles capped at z17 and upscaled
    check("max display zoom 20", TileMath.MAX_ZOOM == 20)
    check("download tiles capped z17", tiles.maxOf { it.first } == 17 && TileMath.TILE_MAX_ZOOM == 17)
    check("tile zoom cap", TileMath.tileZoomFor(15) == 15 && TileMath.tileZoomFor(17) == 17 &&
        TileMath.tileZoomFor(18) == 17 && TileMath.tileZoomFor(20) == 17)
    check("clamp zoom range", TileMath.clampZoom(15) == 15 && TileMath.clampZoom(20) == 20 &&
        TileMath.clampZoom(21) == 20 && TileMath.clampZoom(99) == 20 && TileMath.clampZoom(0) == 12)
    check("upscale factors", TileMath.upscaleFor(17) == 1 && TileMath.upscaleFor(18) == 2 &&
        TileMath.upscaleFor(19) == 4 && TileMath.upscaleFor(20) == 8)
    // maps URL sampling
    // googleMapsRouteUrl is in TripStore.kt (Android deps) — replicate check via count logic here
    check("duration fmt", fmtDuration(3661000) == "1:01:01" && fmtDuration(61000) == "1:01")
    // replay interpolation: 3 points, 0s/60s/120s, heading north then east
    val pts = listOf(
        RoutePoint(30.0000, -85.0000, 1000000, 0.0, 10.0),
        RoutePoint(30.0100, -85.0000, 1060000, 20.0, 20.0),
        RoutePoint(30.0100, -84.9900, 1120000, 10.0, Double.NaN))
    val rp = TripReplay(pts)
    check("replay duration", rp.durationMs == 120000L)
    val s0 = rp.stateAt(0)
    check("replay t=0 at start", s0.lat == 30.0 && s0.lon == -85.0 && s0.mph == 0.0 && s0.distanceMiles == 0.0 && s0.elapsedMs == 0L)
    val sMid = rp.stateAt(30000) // halfway to point 2
    check("replay mid lat interp", kotlin.math.abs(sMid.lat - 30.005) < 0.0001)
    check("replay mid mph interp", kotlin.math.abs(sMid.mph - 10.0) < 0.01)
    check("replay mid elev interp ft", kotlin.math.abs(sMid.elevationFt - 15.0 * 3.28084) < 0.1)
    check("replay mid bearing north", kotlin.math.abs(sMid.bearingDeg - 0f) < 1f)
    val seg1Mi = DistanceAccumulator.haversineM(30.0, -85.0, 30.01, -85.0) / 1609.344
    check("replay mid distance half seg1", kotlin.math.abs(sMid.distanceMiles - seg1Mi / 2) < 0.001)
    check("replay mid avg", kotlin.math.abs(sMid.avgMph - sMid.distanceMiles / (30000 / 3600000.0)) < 0.01)
    val sEast = rp.stateAt(90000)
    check("replay bearing east", kotlin.math.abs(sEast.bearingDeg - 90f) < 1f)
    check("replay elev falls back when NaN end", kotlin.math.abs(sEast.elevationFt - 20.0 * 3.28084) < 0.1)
    val sEnd = rp.stateAt(120000)
    check("replay end at last point", sEnd.lat == 30.01 && sEnd.lon == -84.99 && sEnd.mph == 10.0)
    check("replay end distance = total", kotlin.math.abs(sEnd.distanceMiles - rp.totalMiles) < 0.0001 && rp.totalMiles > 1.2)
    check("replay clamps past end", rp.stateAt(999999).elapsedMs == 120000L)
    check("replay clamps before start", rp.stateAt(-5000).elapsedMs == 0L)
    check("replay trail grows", rp.trailAt(0).size == 2 && rp.trailAt(90000).size == 3 && rp.trailAt(120000).size == 4)
    check("replay trail ends at bike", kotlin.math.abs(rp.trailAt(30000).last().lat - 30.005) < 0.0001)
    // few-points trips handled gracefully
    check("replay empty", TripReplay(emptyList()).stateAt(0).lat.isNaN() && TripReplay(emptyList()).durationMs == 0L)
    val one = TripReplay(listOf(RoutePoint(30.0, -85.0, 5000, 3.0)))
    check("replay single point", one.durationMs == 0L && one.stateAt(0).lat == 30.0 && one.trailAt(0).size == 2)
    // in-app update check logic
    val upd = UpdateLogic.parse(
        """{"versionCode": 11, "versionName": "1.10", """ +
        """"apkUrl": "https://github.com/therondunn007/trip-tracker/releases/latest/download/trip-tracker.apk", """ +
        """"notes": "Faster \"zoom\"\nand more"}""")
    check("update parse ok", upd != null && upd.versionCode == 11 && upd.versionName == "1.10" &&
        upd.apkUrl.startsWith("https://github.com/") && upd.notes.contains("Faster \"zoom\""))
    check("update newer", upd != null && UpdateLogic.isNewer(upd, 10))
    check("update equal not newer", upd != null && !UpdateLogic.isNewer(upd, 11))
    check("update older not newer", upd != null && !UpdateLogic.isNewer(upd, 12))
    check("update malformed null", UpdateLogic.parse("not json") == null &&
        UpdateLogic.parse("{}") == null &&
        UpdateLogic.parse("""{"versionCode": "11", "versionName": "1.10", "apkUrl": "https://x/y.apk"}""") == null &&
        UpdateLogic.parse("""{"versionCode": 11, "versionName": "1.10", "apkUrl": "http://x/y.apk"}""") == null &&
        UpdateLogic.parse("""{"versionCode": 0, "versionName": "1.10", "apkUrl": "https://x/y.apk"}""") == null &&
        UpdateLogic.parse("""{"versionCode": 11, "apkUrl": "https://x/y.apk"}""") == null)
    check("update notes optional", UpdateLogic.parse(
        """{"versionCode": 11, "versionName": "1.10", "apkUrl": "https://x/y.apk"}""")?.notes == "")
    check("update throttle", UpdateLogic.shouldCheck(1000000, 0) &&
        !UpdateLogic.shouldCheck(1000000, 999000) &&
        UpdateLogic.shouldCheck(1000000 + UpdateLogic.CHECK_INTERVAL_MS, 1000000))

    // v1.10 pinch zoom / pan / destination pin logic
    check("pinch spread zooms in 1 level at 2x span",
        kotlin.math.abs(MapMath.pinchZoom(15.0, 200.0, 400.0) - 16.0) < 0.001)
    check("pinch together zooms out 1 level at 0.5x span",
        kotlin.math.abs(MapMath.pinchZoom(15.0, 400.0, 200.0) - 14.0) < 0.001)
    check("pinch fractional zoom", MapMath.pinchZoom(15.0, 200.0, 300.0) in 15.5..15.65)
    check("pinch clamps at max 20", MapMath.pinchZoom(19.5, 100.0, 10000.0) == 20.0)
    check("pinch clamps at min 12", MapMath.pinchZoom(12.5, 10000.0, 100.0) == 12.0)
    check("pinch zero span safe", MapMath.pinchZoom(15.0, 0.0, 100.0) == 15.0)
    check("fractional clamp/tile/upscale",
        TileMath.clampZoom(99.0) == 20.0 && TileMath.clampZoom(0.0) == 12.0 &&
        TileMath.tileZoomFor(17.9) == 17 && TileMath.tileZoomFor(15.2) == 15 &&
        TileMath.tileZoomFor(20.0) == 17 &&
        kotlin.math.abs(TileMath.upscaleFor(17.5) - 1.4142) < 0.001 &&
        kotlin.math.abs(TileMath.upscaleFor(20.0) - 8.0) < 0.001 &&
        kotlin.math.abs(TileMath.upscaleFor(15.0) - 1.0) < 0.001)
    // pan: drag finger right/down -> map follows finger -> center moves west/north
    val pan = MapMath.pannedCenter(30.2139, -85.6721, 100.0, 100.0, 15.0)
    check("pan right/down moves center west/north", pan.second < -85.6721 && pan.first > 30.2139)
    val panBack = MapMath.pannedCenter(pan.first, pan.second, -100.0, -100.0, 15.0)
    check("pan roundtrip", kotlin.math.abs(panBack.first - 30.2139) < 1e-9 &&
        kotlin.math.abs(panBack.second + 85.6721) < 1e-9)
    // screen <-> latlon roundtrip at fractional zoom
    val ll = MapMath.screenToLatLon(500.0, 300.0, 800.0, 600.0, 30.2139, -85.6721, 17.5)
    val xy = MapMath.latLonToScreen(ll.first, ll.second, 800.0, 600.0, 30.2139, -85.6721, 17.5)
    check("screen/latlon roundtrip", kotlin.math.abs(xy.first - 500.0) < 0.01 &&
        kotlin.math.abs(xy.second - 300.0) < 0.01)
    check("screen center = map center",
        MapMath.screenToLatLon(400.0, 300.0, 800.0, 600.0, 30.2139, -85.6721, 15.0).let {
            kotlin.math.abs(it.first - 30.2139) < 1e-9 && kotlin.math.abs(it.second + 85.6721) < 1e-9 })
    // focal pinch: focus latlon stays under focus point after zoom
    val foc = MapMath.screenToLatLon(600.0, 200.0, 800.0, 600.0, 30.2139, -85.6721, 15.0)
    val newC = MapMath.centerForFocus(foc.first, foc.second, 600.0, 200.0, 800.0, 600.0, 17.0)
    val focAfter = MapMath.latLonToScreen(foc.first, foc.second, 800.0, 600.0, newC.first, newC.second, 17.0)
    check("focal zoom keeps focus stationary", kotlin.math.abs(focAfter.first - 600.0) < 0.01 &&
        kotlin.math.abs(focAfter.second - 200.0) < 0.01)
    // pin hit test: generous radius around pin center, strict outside it
    check("pin hit center", MapMath.isOnPin(400.0, 300.0, 400.0, 300.0, 150.0))
    check("pin hit near edge inside", MapMath.isOnPin(400.0 + 149.0, 300.0, 400.0, 300.0, 150.0))
    check("pin miss just outside", !MapMath.isOnPin(400.0 + 151.0, 300.0, 400.0, 300.0, 150.0))
    check("pin miss far away", !MapMath.isOnPin(0.0, 0.0, 400.0, 300.0, 150.0))
    // long-press rules: remove ONLY on the pin itself
    check("long-press on pin removes",
        MapMath.longPressAction(true, true) == MapMath.LongPressAction.REMOVE)
    check("long-press elsewhere moves, never removes",
        MapMath.longPressAction(true, false) == MapMath.LongPressAction.DROP_OR_MOVE)
    check("long-press no pin drops",
        MapMath.longPressAction(false, false) == MapMath.LongPressAction.DROP_OR_MOVE &&
        MapMath.longPressAction(false, true) == MapMath.LongPressAction.DROP_OR_MOVE)
    check("straight-line miles", kotlin.math.abs(
        MapMath.straightLineMiles(30.0, -85.0, 30.01, -85.0) - seg1Mi) < 0.001 &&
        MapMath.straightLineMiles(30.0, -85.0, 30.0, -85.0) == 0.0)
    // v1.11 tile fallback: layered ancestor rendering, no blank void.
    // Download now includes wide z8-11 context + detailed z12-17.
    check("context tiles z8-11 in download",
        tiles.minOf { it.first } == 8 && tiles.any { it.first == 11 } &&
        tiles.count { it.first < 12 } in 10..80)
    check("fallback layers z12", TileMath.fallbackLayers(12.0) == listOf(8, 9, 10, 11, 12))
    check("fallback layers z20 capped detail",
        TileMath.fallbackLayers(20.0) == listOf(12, 13, 14, 15, 16, 17))
    check("fallback layers fractional 17.5",
        TileMath.fallbackLayers(17.5) == listOf(12, 13, 14, 15, 16, 17))
    check("ancestor math", TileMath.ancestorOf(15, 8765, 13579, 12) ==
        Triple(12, 8765 shr 3, 13579 shr 3) &&
        TileMath.ancestorOf(12, 100, 200, 12) == Triple(12, 100, 200))
    check("layer tile px", TileMath.layerTilePx(12.0, 12) == 256.0 &&
        TileMath.layerTilePx(12.0, 11) == 512.0 &&
        kotlin.math.abs(TileMath.layerTilePx(17.5, 17) - 362.04) < 0.1 &&
        TileMath.layerTilePx(20.0, 17) == 2048.0)
    // Viewport coverage: for every display zoom (incl. fractional) and
    // every fallback layer, the tile range's drawn rects fully cover a
    // tall folded-screen viewport — no uncovered strip at any edge.
    for (dz in listOf(12.0, 12.5, 15.0, 15.1, 17.0, 17.5, 20.0)) {
        // 15.1 = Theron's screenshot case (800x900-ish viewport, strip of
        // tiles at left edge, rest blank before the fallback fix).
        val w = if (dz == 15.1) 800.0 else 900.0
        val h = if (dz == 15.1) 900.0 else 1600.0
        for (bz in TileMath.fallbackLayers(dz)) {
            val r = TileMath.tilesCoveringViewport(30.2139, -85.6721, dz, w, h, bz)
            val px = TileMath.layerTilePx(dz, bz)
            val cxW = MapMath.worldX(-85.6721, dz); val cyW = MapMath.worldY(30.2139, dz)
            val left = r[0] * px - cxW + w / 2; val right = (r[1] + 1) * px - cxW + w / 2
            val top = r[2] * px - cyW + h / 2; val bottom = (r[3] + 1) * px - cyW + h / 2
            check("viewport covered dz=$dz layer=$bz",
                left <= 0.0 && right >= w && top <= 0.0 && bottom >= h &&
                r[1] >= r[0] && r[3] >= r[2])
            // Sane tile counts per layer (no runaway span).
            check("tile span sane dz=$dz layer=$bz",
                (r[1] - r[0] + 1) * (r[3] - r[2] + 1) in 1..64)
        }
    }
    // Ancestor rect exactly contains descendant rect at fractional zoom
    // (layers align with each other and with route/pin/bike).
    run {
        val dz = 12.5; val w = 900.0; val h = 1600.0
        val cxW = MapMath.worldX(-85.6721, dz)
        val tx = TileMath.lonToTileX(-85.6721, 12)
        val anc = TileMath.ancestorOf(12, tx, 0, 10)
        val dLeft = tx * TileMath.layerTilePx(dz, 12) - cxW + w / 2
        val aLeft = anc.second * TileMath.layerTilePx(dz, 10) - cxW + w / 2
        val aRight = aLeft + TileMath.layerTilePx(dz, 10)
        check("ancestor contains descendant", aLeft <= dLeft &&
            dLeft + TileMath.layerTilePx(dz, 12) <= aRight + 0.001)
    }
    // v1.13 destination distance label: above pin on screen, bottom-right
    // corner when pin scrolled/panned/zoomed off-screen, back above pin
    // when it returns. View 800x900, label 140 wide, margin 18.
    run {
        fun lbl(px: Double, py: Double) = MapMath.pinDistanceLabel(
            px, py, 800.0, 900.0, 140.0,
            aboveOffsetPx = 130.0, minBaselinePx = 150.0,
            marginPx = 18.0, bottomBaselinePx = 884.0)
        val inView = lbl(400.0, 450.0)
        check("label above pin when pin in view",
            inView.first == MapMath.PinLabelPlacement.ABOVE_PIN &&
            inView.second.first == 330.0 && inView.second.second == 320.0)
        val edge = lbl(0.0, 900.0)
        check("label above pin at viewport edge (inclusive)",
            edge.first == MapMath.PinLabelPlacement.ABOVE_PIN &&
            edge.second.first == 18.0) // clamped inside left edge
        val topPin = lbl(400.0, 60.0)
        check("label above pin clamped below top edge",
            topPin.first == MapMath.PinLabelPlacement.ABOVE_PIN &&
            topPin.second.second == 150.0)
        for ((px, py) in listOf(-1.0 to 450.0, 801.0 to 450.0,
                400.0 to -1.0, 400.0 to 901.0, -500.0 to -500.0, 2000.0 to 3000.0)) {
            val out = lbl(px, py)
            check("label bottom-right when pin off-screen ($px,$py)",
                out.first == MapMath.PinLabelPlacement.BOTTOM_RIGHT &&
                out.second.first == 800.0 - 140.0 - 18.0 &&
                out.second.second == 884.0)
        }
        // Scroll away and back: placement follows pin visibility exactly.
        check("label returns above pin when scrolled back",
            lbl(-200.0, 450.0).first == MapMath.PinLabelPlacement.BOTTOM_RIGHT &&
            lbl(400.0, 450.0).first == MapMath.PinLabelPlacement.ABOVE_PIN)
        // Bottom-right label overlaps neither legend (top-right) nor
        // attribution (bottom-left): its box sits in the lower right.
        val br = lbl(2000.0, 450.0).second
        check("bottom-right label clear of legend/attribution",
            br.first > 400.0 && br.second > 450.0 &&
            br.first + 140.0 <= 800.0 - 18.0)
    }
    // ---- v1.14 speed fusion: simulated accel + GPS streams ----
    // Helper: run accel at 50Hz, GPS at 1Hz, true speed profile fn(tSec).
    fun simFusion(seconds: Int, trueMps: (Double) -> Double,
                  gpsMps: (Double) -> Double?, accelMps2: (Double) -> Double,
                  horizMag: (Double) -> Double = { t -> kotlin.math.abs(accelMps2(t)) + 0.3 },
                  sampleAtSec: Double): Pair<Double, Double> {
        val f = SpeedFusion()
        var fusedAtSample = 0.0; var rawAtSample = 0.0
        val steps = seconds * 50
        for (i in 0..steps) {
            val t = i / 50.0; val ms = (t * 1000).toLong()
            f.onAccel(accelMps2(t), horizMag(t), ms)
            if (i % 50 == 0) {
                val g = gpsMps(t)
                if (g != null) { f.onGps(g, 0.3, g, ms); rawAtSample = g * 2.236936 }
            }
            if (kotlin.math.abs(t - sampleAtSec) < 0.011) fusedAtSample = f.mph
        }
        return fusedAtSample to rawAtSample
    }
    // Steady 10 mph (4.47 m/s): fused settles on truth, no drift.
    run {
        val (fused, _) = simFusion(10, { 4.47 }, { 4.47 }, { 0.0 }, sampleAtSec = 9.5)
        check("fusion steady speed accurate", kotlin.math.abs(fused - 10.0) < 0.5)
    }
    // Accel ramp 0->15 mph over 5s starting t=2 (a=1.34 m/s^2): at t=4.5
    // (half second after a GPS fix) fused tracks truth, raw GPS lags.
    run {
        val truth = { t: Double -> when { t < 2 -> 0.0; t < 7 -> (t - 2) * 1.34; else -> 6.7 } }
        val accel = { t: Double -> if (t in 2.0..7.0) 1.34 else 0.0 }
        val (fused, raw) = simFusion(10, truth, { t -> truth(kotlin.math.floor(t)) }, accel,
            horizMag = { t -> if (t in 2.0..7.0) 1.5 else 0.05 }, sampleAtSec = 4.5)
        val trueMph = truth(4.5) * 2.236936
        check("fusion ramp tracks between GPS fixes", kotlin.math.abs(fused - trueMph) < 1.0)
        check("fusion ramp beats raw GPS lag", kotlin.math.abs(fused - trueMph) < kotlin.math.abs(raw - trueMph))
    }
    // Braking 15->0 mph over 4s from t=6: fused near 0 shortly after stop.
    run {
        val truth = { t: Double -> when { t < 6 -> 6.7; t < 10 -> 6.7 - (t - 6) * 1.675; else -> 0.0 } }
        val accel = { t: Double -> if (t in 6.0..10.0) -1.675 else 0.0 }
        val (fused, _) = simFusion(13, truth, { t -> truth(t) }, accel,
            horizMag = { t -> if (t in 6.0..10.0) 1.8 else 0.05 }, sampleAtSec = 10.5)
        check("fusion braking reaches ~0 promptly", fused < 1.5)
    }
    // GPS spike: steady 10 mph, one fix jumps to 35 mph -> rejected.
    run {
        val f = SpeedFusion()
        for (sec in 0..5) { f.onAccel(0.0, 0.3, sec * 1000L); f.onGps(4.47, 0.3, 4.47, sec * 1000L) }
        val spiked = f.onGps(15.6, 0.3, 4.47, 6000) // Doppler spike, derived sane
        check("fusion rejects Doppler spike via derived check", kotlin.math.abs(spiked - 10.0) < 1.5)
        val spiked2 = f.onGps(15.6, 0.3, 15.6, 7000) // both spike: gate rejects
        check("fusion rejects single-fix spike via gate", kotlin.math.abs(spiked2 - 10.0) < 2.0)
        f.onGps(15.6, 0.3, 15.6, 8000)
        val reacq = f.onGps(15.6, 0.3, 15.6, 9000) // persists -> reacquire
        check("fusion reacquires on persistent change", reacq > 25.0)
    }
    // Stationary jitter: quiet accel, GPS speed noise 0-0.8 mph -> stays 0.
    run {
        val f = SpeedFusion(); var maxSeen = 0.0
        for (i in 0..500) {
            val t = i / 50.0
            f.onAccel(0.03 * kotlin.math.sin(t * 7), 0.05, (t * 1000).toLong())
            if (i % 50 == 0) maxSeen = maxOf(maxSeen, f.onGps(0.2 + 0.15 * kotlin.math.sin(t), 0.4, 0.3, (t * 1000).toLong()))
        }
        check("fusion stationary jitter snaps to 0", maxSeen == 0.0 && f.stationary)
    }
    // GPS dropout 5s during accel: fused keeps tracking via accelerometer.
    run {
        val truth = { t: Double -> when { t < 2 -> 2.2; t < 9 -> 2.2 + (t - 2) * 0.9; else -> 8.5 } }
        val accel = { t: Double -> if (t in 2.0..9.0) 0.9 else 0.0 }
        val (fused, _) = simFusion(12, truth,
            { t -> if (t < 3.0 || t >= 8.0) truth(t) else null }, accel, sampleAtSec = 7.5)
        val trueMph = truth(7.5) * 2.236936
        check("fusion tracks through 5s GPS dropout", kotlin.math.abs(fused - trueMph) < 2.5)
    }
    // ---- v1.16 auto-center on first good fix ----
    run {
        val now = 100_000L
        check("autocenter after arm good fix", AutoCenter.shouldCenter(false, 30.2, 12f, now, now - 5000, now))
        check("autocenter recent fix on open", AutoCenter.shouldCenter(false, 30.2, 12f, now - 5000, 0L, now))
        check("autocenter poor accuracy waits", !AutoCenter.shouldCenter(false, 30.2, 800f, now, now - 5000, now))
        check("autocenter only once", !AutoCenter.shouldCenter(true, 30.2, 12f, now, now - 5000, now))
        check("autocenter stale fix no", !AutoCenter.shouldCenter(false, 30.2, 12f, now - 60_000, 0L, now))
        check("autocenter pre-arm stale no", !AutoCenter.shouldCenter(false, 30.2, 12f, now - 60_000, now - 5000, now))
        check("autocenter no fix no", !AutoCenter.shouldCenter(false, Double.NaN, 12f, now, now - 5000, now))
    }
    // ---- v1.20 saved-trip list refresh gate ----
    run {
        val gate = HistoryRefreshGate()
        check("history first refresh loads", gate.shouldRefresh(0L))
        check("history no reload when version unchanged (ticker)",
            !gate.shouldRefresh(0L) && !gate.shouldRefresh(0L))
        check("history reloads after a save bumps version", gate.shouldRefresh(1L))
        check("history no second reload for same save", !gate.shouldRefresh(1L))
        check("history reloads after next save", gate.shouldRefresh(2L))
        // Explicit reload (onResume/toggle/delete/weight) syncs the gate
        // so the ticker does not reload the same state again.
        gate.markSeen(5L)
        check("history explicit reload syncs gate", !gate.shouldRefresh(5L))
        check("history save after explicit reload still refreshes", gate.shouldRefresh(6L))
        // Fold/unfold recreates the activity with a fresh gate: reloads.
        check("history fresh screen reloads", HistoryRefreshGate().shouldRefresh(6L))
    }
    println("ALL TESTS PASSED")
}
