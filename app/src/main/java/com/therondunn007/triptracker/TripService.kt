package com.therondunn007.triptracker

import android.app.*
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.location.Location
import android.location.LocationListener
import android.location.LocationManager
import android.os.*
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import kotlin.math.*

/** Shared live state the UI reads. */
object LiveState {
    @Volatile var armed = false
    @Volatile var recording = false
    @Volatile var speedMph = 0.0
    /** Display mph = fused mph. */
    @Volatile var displayMph = 0.0
    @Volatile var tripMiles = 0.0
    @Volatile var tripStartMs = 0L
    @Volatile var maxMph = 0.0
    @Volatile var gpsAccuracyM = -1f
    @Volatile var lastFixMs = 0L
    @Volatile var lat = Double.NaN
    @Volatile var lon = Double.NaN
    @Volatile var bearingDeg = -1f
    @Volatile var elevationFt = Double.NaN
    @Volatile var elevGainFt = 0.0
    @Volatile var routePoints: List<RoutePoint> = emptyList()
    /** Accumulated ms below 5 mph while recording (auto-stop countdown). */
    @Volatile var belowMs = 0L
    /** Moving time this trip (speed >=1 mph) — moving-average denominator. */
    @Volatile var movingMs = 0L
    /** Bumped by TripStore on every saved-trip add/delete (v1.20).
     *  MainActivity's refresh() reloads the trip list + odometer only
     *  when this changes, so a trip that saves while the app is open
     *  (manual stop, auto-stop, Stop watching, swipe-away) appears at
     *  the bottom right away instead of after a close/reopen. */
    @Volatile var savedTripsVersion = 0L
    fun bumpSavedTrips() {
        synchronized(this) { savedTripsVersion++ }
        notifyUi()
    }
    @Volatile var listener: (() -> Unit)? = null
    /** Fast mph-only updates (~5 Hz from sensor fusion) for the big readout. */
    @Volatile var speedListener: (() -> Unit)? = null
    fun notifyUi() { try { listener?.invoke() } catch (e: Throwable) {} }
    fun notifySpeed() { try { speedListener?.invoke() } catch (e: Throwable) {} }
}

class TripService : Service(), LocationListener, SensorEventListener {
    private val machine = TripStateMachine()
    private val dist = DistanceAccumulator()
    /** Recent fixes while watching, for backdating auto-started trips. */
    private val triggerBuffer = TriggerBuffer()
    private var points = mutableListOf<RoutePoint>()
    private var lastPointMs = 0L
    private var tripStartMs = 0L
    private var maxMph = 0.0
    private var lastLoc: Location? = null
    private var smoothMph = 0.0
    /** GPS+accelerometer fused speed (v1.14) — drives readout/trigger. */
    private val fusion = SpeedFusion()
    private var sensorManager: SensorManager? = null
    private var sensorsRegistered = false
    private val rotationMatrix = FloatArray(9)
    private var hasRotation = false
    private val gravity = FloatArray(3)
    private var hasGravity = false
    private var lastAccelDirE = 0.0
    private var lastAccelDirN = 0.0
    private var lastPublishMs = 0L
    private val tickHandler = Handler(Looper.getMainLooper())
    private val fusionTick = object : Runnable {
        override fun run() {
            if (shuttingDown || !LiveState.armed) return
            // try/finally: this tick feeds the auto-stop timer while parked
            // (GPS callbacks stop when stationary) — it must NEVER die.
            try {
                val now = System.currentTimeMillis()
                smoothMph = try { fusion.onTick(now) } catch (e: Throwable) { smoothMph }
                LiveState.speedMph = smoothMph; LiveState.displayMph = fusion.displayMph
                LiveState.notifySpeed()
                // Moving time accumulates on the tick (not GPS fixes, which
                // stop while parked) so moving avg holds still parked.
                if (machine.recording && lastTickMs > 0 && smoothMph >= 1.0)
                    movingMs += minOf(now - lastTickMs, 1000L)
                lastTickMs = now
                feedSpeedToMachine(now)
                // GPS callbacks can stop while stationary (2m minimum
                // distance), leaving no route points during a stop — the
                // red stop dot then had nothing to cluster. Record a
                // stationary point every ~5s from the last fix so stops
                // show live and in the saved trip.
                if (machine.recording && smoothMph < 1.5 && lastLoc != null &&
                    now - lastPointMs >= 5000 && points.size < 4000) {
                    points.add(RoutePoint(lastLoc!!.latitude, lastLoc!!.longitude, now,
                        smoothMph, if (smoothAltM.isNaN()) Double.NaN else smoothAltM))
                    lastPointMs = now
                    LiveState.routePoints = points.toList()
                }
                LiveState.movingMs = movingMs
                LiveState.belowMs = if (machine.recording) machine.belowForMs(now) else 0L
                if (machine.recording && smoothMph > maxMph) maxMph = smoothMph
                try { updateNotification() } catch (e: Throwable) {}
            } catch (e: Throwable) { /* keep ticking */ }
            finally { if (!shuttingDown && LiveState.armed) tickHandler.postDelayed(this, 250) }
        }
    }
    private lateinit var lm: LocationManager
    private var lastNotifMs = 0L
    private var smoothAltM = Double.NaN
    private var gainBaseAltM = Double.NaN
    private var elevGainM = 0.0
    private var movingMs = 0L
    private var lastTickMs = 0L
    @Volatile private var tripWeather = ""
    private var wakeLock: PowerManager.WakeLock? = null
    @Volatile private var shuttingDown = false

    override fun onBind(intent: Intent?) = null

    override fun onCreate() {
        super.onCreate()
        CrashReport.install(this)
        lm = getSystemService(Context.LOCATION_SERVICE) as LocationManager
        val nm = getSystemService(NotificationManager::class.java)
        nm.createNotificationChannel(NotificationChannel(CHANNEL, "Trip Tracker", NotificationManager.IMPORTANCE_LOW).apply {
            description = "Shows speed and trip recording state"
            setShowBadge(false)
        })
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_DISARM -> { shutdown(); return START_NOT_STICKY }
            ACTION_MANUAL_START -> { if (machine.manualStart() == TripEvent.STARTED) beginTrip() }
            ACTION_MANUAL_STOP -> { if (machine.manualStop() == TripEvent.STOPPED) endTrip() }
        }
        LiveState.armed = true
        acquireWakeLock()
        val notif = buildNotification()
        if (Build.VERSION.SDK_INT >= 29) startForeground(NOTIF_ID, notif, ServiceInfo.FOREGROUND_SERVICE_TYPE_LOCATION)
        else startForeground(NOTIF_ID, notif)
        requestUpdates()
        registerSensors()
        tickHandler.removeCallbacks(fusionTick); tickHandler.post(fusionTick)
        updateLive(); updateNotification(force = true)
        return START_STICKY
    }

    /**
     * Motion sensors run ONLY while armed (registered here, unregistered
     * in shutdown/onDestroy — Stop watching / swipe away = fully off).
     * Linear acceleration (gravity already removed) preferred; plain
     * accelerometer + gravity low-pass as fallback. Rotation vector
     * orients acceleration into earth frame for heading projection.
     */
    private fun registerSensors() {
        if (sensorsRegistered) return
        // Fusion is optional: any sensor failure degrades to GPS-only.
        try {
            val sm = getSystemService(Context.SENSOR_SERVICE) as? SensorManager ?: return
            sensorManager = sm
            val accel = try { sm.getDefaultSensor(Sensor.TYPE_LINEAR_ACCELERATION)
                ?: sm.getDefaultSensor(Sensor.TYPE_ACCELEROMETER) } catch (e: Throwable) { null }
            if (accel != null) try {
                sm.registerListener(this, accel, SensorManager.SENSOR_DELAY_GAME)
            } catch (e: Throwable) {}
            try { sm.getDefaultSensor(Sensor.TYPE_ROTATION_VECTOR)?.let {
                try { sm.registerListener(this, it, SensorManager.SENSOR_DELAY_GAME) } catch (e: Throwable) {}
            } } catch (e: Throwable) {}
            sensorsRegistered = true
        } catch (e: Throwable) { sensorsRegistered = false }
    }
    private fun unregisterSensors() {
        try { sensorManager?.unregisterListener(this) } catch (e: Exception) {}
        sensorsRegistered = false
    }
    override fun onAccuracyChanged(sensor: Sensor?, accuracy: Int) {}
    override fun onSensorChanged(event: SensorEvent?) {
        if (shuttingDown || !LiveState.armed || event == null) return
        try { onSensorChangedGuarded(event) } catch (e: Throwable) { /* GPS-only fallback */ }
    }
    private fun onSensorChangedGuarded(event: SensorEvent) {
        if (event.values == null || event.values.size < 3) return
        when (event.sensor.type) {
            Sensor.TYPE_ROTATION_VECTOR -> {
                SensorManager.getRotationMatrixFromVector(rotationMatrix, event.values)
                hasRotation = true
            }
            Sensor.TYPE_LINEAR_ACCELERATION, Sensor.TYPE_ACCELEROMETER -> {
                var x = event.values[0].toDouble()
                var y = event.values[1].toDouble()
                var z = event.values[2].toDouble()
                if (event.sensor.type == Sensor.TYPE_ACCELEROMETER) {
                    if (!hasGravity) { gravity[0]=x.toFloat(); gravity[1]=y.toFloat(); gravity[2]=z.toFloat(); hasGravity=true }
                    for (i in 0..2) gravity[i] = (gravity[i]*0.8 + event.values[i]*0.2).toFloat()
                    x -= gravity[0]; y -= gravity[1]; z -= gravity[2]
                }
                // Earth frame (east, north) via rotation matrix if we have it.
                val east: Double; val north: Double
                if (hasRotation) {
                    east = rotationMatrix[0]*x + rotationMatrix[1]*y + rotationMatrix[2]*z
                    north = rotationMatrix[3]*x + rotationMatrix[4]*y + rotationMatrix[5]*z
                } else { east = x; north = y }
                val horizMag = sqrt(east*east + north*north)
                // Project onto direction of travel when heading is known;
                // otherwise onto the last strong accel axis (accel/brake
                // share an axis, sign flips) — magnitude-based fallback.
                val heading = LiveState.bearingDeg
                val forward = if (heading >= 0f && fusion.speedMps > 0.8) {
                    val rad = Math.toRadians(heading.toDouble())
                    east*sin(rad) + north*cos(rad)
                } else if (horizMag > 0.4) {
                    if (lastAccelDirE == 0.0 && lastAccelDirN == 0.0) {
                        lastAccelDirE = east/horizMag; lastAccelDirN = north/horizMag
                    }
                    val dot = east*lastAccelDirE + north*lastAccelDirN
                    if (abs(dot) > 0.4) { lastAccelDirE = east/horizMag; lastAccelDirN = north/horizMag }
                    dot
                } else horizMag * if (fusion.speedMps > 0.3) 0.0 else 1.0
                val now = System.currentTimeMillis()
                fusion.onAccel(forward, horizMag, now)
                // Publish fused mph at ~5 Hz between GPS fixes.
                if (now - lastPublishMs >= 200) {
                    lastPublishMs = now
                    smoothMph = fusion.mph
                    LiveState.speedMph = smoothMph; LiveState.displayMph = fusion.displayMph
                    LiveState.notifySpeed()
                }
            }
        }
    }
    /** Feed fused speed to auto-start/stop machine; handle transitions. */
    private fun feedSpeedToMachine(now: Long): TripEvent {
        // v1.15 crash fix: v1.14 called feedSpeedToMachine(now) here —
        // infinite recursion -> StackOverflowError on first tick/fix.
        val event = try { machine.onSpeed(smoothMph, now) }
                    catch (e: Throwable) { TripEvent.NONE }
        try {
            when (event) {
                TripEvent.STARTED -> beginTrip(machine.autoStartWindowStartMs)
                TripEvent.STOPPED -> endTrip()
                TripEvent.NONE -> {}
            }
        } catch (e: Throwable) { /* never crash the service on a transition */ }
        if (event != TripEvent.NONE) updateLive()
        return event
    }

    private fun requestUpdates() {
        try {
            if (lm.isProviderEnabled(LocationManager.GPS_PROVIDER))
                lm.requestLocationUpdates(LocationManager.GPS_PROVIDER, 1000L, 2f, this, Looper.getMainLooper())
            if (lm.isProviderEnabled(LocationManager.NETWORK_PROVIDER))
                lm.requestLocationUpdates(LocationManager.NETWORK_PROVIDER, 2000L, 5f, this, Looper.getMainLooper())
        } catch (e: SecurityException) { /* permission revoked; UI will re-ask */ }
    }

    override fun onLocationChanged(loc: Location) {
        if (shuttingDown) return
        val now = System.currentTimeMillis()
        if (loc.hasAccuracy() && loc.accuracy > TripRules.MAX_ACCURACY_M && lastLoc != null) {
            // Poor fix: don't let it move speed/distance, but note accuracy.
            LiveState.gpsAccuracyM = loc.accuracy; return
        }
        // Fused speed: GPS Doppler (weighted by speed accuracy) corrected
        // into the accelerometer-integrated estimate; derived position
        // speed as sanity check. See SpeedFusion.
        val derivedMps = if (lastLoc != null) {
            val dt = (loc.time - lastLoc!!.time) / 1000.0
            if (dt > 0) (lastLoc!!.distanceTo(loc) / dt).toDouble() else null
        } else null
        smoothMph = try { fusion.onGps(
            if (loc.hasSpeed()) loc.speed.toDouble() else null,
            if (Build.VERSION.SDK_INT >= 26 && loc.hasSpeedAccuracy()) loc.speedAccuracyMetersPerSecond.toDouble() else 0.0,
            derivedMps, now) }
            catch (e: Throwable) { // GPS-only fallback, never crash
                ((if (loc.hasSpeed()) loc.speed.toDouble() else derivedMps ?: 0.0) * 2.236936) }
        lastLoc = loc
        if (loc.hasAltitude()) {
            smoothAltM = if (smoothAltM.isNaN()) loc.altitude else smoothAltM * 0.7 + loc.altitude * 0.3
            LiveState.elevationFt = smoothAltM * 3.28084
            if (machine.recording) {
                if (gainBaseAltM.isNaN()) gainBaseAltM = smoothAltM
                val diff = smoothAltM - gainBaseAltM
                if (diff >= 3.0) { elevGainM += diff; gainBaseAltM = smoothAltM }
                else if (diff <= -3.0) gainBaseAltM = smoothAltM
                LiveState.elevGainFt = elevGainM * 3.28084
            }
        }
        LiveState.speedMph = smoothMph; LiveState.displayMph = fusion.displayMph
        LiveState.gpsAccuracyM = if (loc.hasAccuracy()) loc.accuracy else -1f
        LiveState.lastFixMs = now
        LiveState.lat = loc.latitude; LiveState.lon = loc.longitude
        if (loc.hasBearing() && smoothMph >= 2.0) LiveState.bearingDeg = loc.bearing

        // Buffer fixes while watching so an auto-start can backdate the
        // trip to the start of the 10-second trigger window.
        if (!machine.recording) triggerBuffer.add(BufferedFix(
            loc.latitude, loc.longitude, now, smoothMph,
            if (smoothAltM.isNaN()) Double.NaN else smoothAltM,
            if (loc.hasAccuracy()) loc.accuracy else 999f))
        val event = feedSpeedToMachine(now)
        // On the starting fix, beginTrip already replayed the buffered
        // window (including this fix) — don't double-count it.
        if (machine.recording && event != TripEvent.STARTED) {
            dist.add(loc.latitude, loc.longitude, if (loc.hasAccuracy()) loc.accuracy else 999f, now, smoothMph)
            if (smoothMph > maxMph) maxMph = smoothMph
            // Route points: thin to one per ~5s, cap ~4000 points/trip.
            if (now - lastPointMs >= 5000 && points.size < 4000) {
                points.add(RoutePoint(loc.latitude, loc.longitude, now, smoothMph, if (smoothAltM.isNaN()) Double.NaN else smoothAltM)); lastPointMs = now
            }
        }
        LiveState.routePoints = points.toList()
        updateLive(); updateNotification()
    }

    /**
     * Start a trip. For auto-starts, [windowStartMs] is when the sustained
     * >=5 mph window began: the trip start is backdated to then and the
     * buffered fixes from the window are replayed so their distance and
     * route points count. Manual starts pass -1 (start now, no backdate).
     */
    private fun beginTrip(windowStartMs: Long = -1) {
        val now = System.currentTimeMillis()
        dist.reset(); points = mutableListOf(); lastPointMs = 0
        elevGainM = 0.0; gainBaseAltM = smoothAltM; movingMs = 0; tripWeather = ""
        maxMph = smoothMph
        if (windowStartMs > 0) {
            tripStartMs = windowStartMs
            val replay = replayTriggerWindow(triggerBuffer.since(windowStartMs), dist)
            points = replay.points.toMutableList()
            if (replay.maxMph > maxMph) maxMph = replay.maxMph
            elevGainM = replay.elevGainM
            movingMs = now - windowStartMs // whole window was >=5 mph
            lastPointMs = points.lastOrNull()?.ms ?: 0
        } else {
            tripStartMs = now
            lastLoc?.let { points.add(RoutePoint(it.latitude, it.longitude, tripStartMs)) }
        }
        triggerBuffer.clear()
        LiveState.elevGainFt = elevGainM * 3.28084
        fetchWeather()
    }
    private fun endTrip() {
        val end = System.currentTimeMillis()
        val miles = dist.meters / 1609.344
        // Don't save trivial blips (<0.05 mi and <1 min).
        if (miles >= 0.05 || end - tripStartMs >= 60000) {
            TripStore.add(this, Trip(tripStartMs, tripStartMs, end, miles, maxMph, elevGainM * 3.28084, movingMs, tripWeather), points.toList())
            // No destination pin set? Auto-drop the checkered pin at the
            // trip's end (last recorded point). Existing pin untouched.
            // Persisted the same way as a long-press pin, so it shows on
            // the map/replay and long-pressing it removes it.
            val prefs = getSharedPreferences("settings", MODE_PRIVATE)
            val autoPin = autoPinOnTripEnd(prefs.getBoolean("hasDestPin", false), points)
            if (autoPin != null) {
                prefs.edit()
                    .putBoolean("hasDestPin", true)
                    .putFloat("destPinLat", autoPin.lat.toFloat())
                    .putFloat("destPinLon", autoPin.lon.toFloat())
                    .apply()
            }
        }
        points = mutableListOf(); dist.reset(); maxMph = 0.0
    }
    /** Weather snapshot at trip start (Open-Meteo, no key). Fails silently offline. */
    private fun fetchWeather() {
        val lat = LiveState.lat; val lon = LiveState.lon
        if (lat.isNaN()) return
        Thread {
            try {
                val url = java.net.URL("https://api.open-meteo.com/v1/forecast?latitude=$lat&longitude=$lon&current=temperature_2m,wind_speed_10m&temperature_unit=fahrenheit&wind_speed_unit=mph")
                val conn = url.openConnection() as java.net.HttpURLConnection
                conn.connectTimeout = 8000; conn.readTimeout = 8000
                if (conn.responseCode == 200) {
                    val txt = conn.inputStream.bufferedReader().readText()
                    val cur = org.json.JSONObject(txt).getJSONObject("current")
                    tripWeather = "%.0f°F, wind %.0f mph".format(cur.getDouble("temperature_2m"), cur.getDouble("wind_speed_10m"))
                }
                conn.disconnect()
            } catch (e: Exception) { /* offline: no weather, trip still saves */ }
        }.start()
    }
    private fun finishTripIfRecording() { if (machine.manualStop() == TripEvent.STOPPED) endTrip() }

    private fun updateLive() {
        LiveState.recording = machine.recording
        LiveState.tripMiles = dist.meters / 1609.344
        LiveState.movingMs = movingMs
        LiveState.tripStartMs = if (machine.recording) tripStartMs else 0L
        LiveState.maxMph = maxMph
        LiveState.notifyUi()
    }

    private fun buildNotification(): Notification {
        val open = PendingIntent.getActivity(this, 0,
            Intent(this, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
        val stop = PendingIntent.getService(this, 1,
            Intent(this, TripService::class.java).setAction(ACTION_DISARM),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
        val state = if (machine.recording) "● Recording trip — %.2f mi".format(dist.meters / 1609.344)
                    else "Watching — trip starts at 5 mph for 10 seconds"
        return Notification.Builder(this, CHANNEL)
            .setSmallIcon(android.R.drawable.ic_menu_mylocation)
            .setContentTitle("Trip Tracker — %.0f mph".format(smoothMph))
            .setContentText(state)
            .setOngoing(true).setOnlyAlertOnce(true)
            .setContentIntent(open)
            .addAction(Notification.Action.Builder(android.R.drawable.ic_menu_close_clear_cancel, "Stop watching", stop).build())
            .build()
    }
    private fun updateNotification(force: Boolean = false) {
        val now = System.currentTimeMillis()
        if (!force && now - lastNotifMs < 1000) return
        lastNotifMs = now
        getSystemService(NotificationManager::class.java).notify(NOTIF_ID, buildNotification())
    }

    /**
     * Partial wake lock while armed: keeps the CPU awake enough to receive
     * GPS updates with the screen off (auto-start detection + recording).
     * Released in shutdown() — never held when disarmed/closed.
     */
    private fun acquireWakeLock() {
        if (wakeLock?.isHeld == true) return
        val pm = getSystemService(Context.POWER_SERVICE) as PowerManager
        wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "TripTracker:armed").apply {
            setReferenceCounted(false)
            acquire()
        }
    }
    private fun releaseWakeLock() {
        try { if (wakeLock?.isHeld == true) wakeLock?.release() } catch (e: Exception) {}
        wakeLock = null
    }

    /**
     * Full stop: save any recording trip, unregister GPS/network location
     * updates, release the wake lock, remove the persistent notification,
     * and stop the service. Used by Stop watching and by swipe-away.
     * Note a trip auto-stopping (5 min below 5 mph) does NOT call this:
     * while armed the GPS keeps watching so the next trip can auto-start.
     */
    private fun shutdown() {
        if (shuttingDown) return
        shuttingDown = true
        finishTripIfRecording()
        try { lm.removeUpdates(this) } catch (e: Exception) {}
        unregisterSensors()
        tickHandler.removeCallbacks(fusionTick)
        fusion.reset(); smoothMph = 0.0
        releaseWakeLock()
        LiveState.armed = false; LiveState.recording = false; LiveState.speedMph = 0.0; LiveState.displayMph = 0.0
        LiveState.notifyUi()
        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    /** App swiped away from Recents = closed: GPS/sensors fully off. */
    override fun onTaskRemoved(rootIntent: Intent?) {
        shutdown()
        super.onTaskRemoved(rootIntent)
    }

    override fun onDestroy() {
        // Safety net for any other stop path: same full cleanup.
        if (!shuttingDown) {
            shuttingDown = true
            finishTripIfRecording()
            try { lm.removeUpdates(this) } catch (e: Exception) {}
            unregisterSensors()
            tickHandler.removeCallbacks(fusionTick)
            fusion.reset(); smoothMph = 0.0
            releaseWakeLock()
        }
        LiveState.armed = false; LiveState.recording = false; LiveState.speedMph = 0.0; LiveState.displayMph = 0.0
        LiveState.notifyUi()
        super.onDestroy()
    }

    companion object {
        const val CHANNEL = "trip_tracker"
        const val NOTIF_ID = 41
        const val ACTION_DISARM = "disarm"
        const val ACTION_MANUAL_START = "manual_start"
        const val ACTION_MANUAL_STOP = "manual_stop"
    }
}
