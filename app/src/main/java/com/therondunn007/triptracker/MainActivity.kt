package com.therondunn007.triptracker

import android.Manifest
import android.app.Activity
import android.app.AlertDialog
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.*
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.view.Gravity
import android.view.View
import android.widget.*
import java.text.SimpleDateFormat
import java.util.*

class MainActivity : Activity() {
    private lateinit var speedTv: TextView
    private lateinit var statusTv: TextView
    private lateinit var statsTv: TextView
    private lateinit var armBtn: Button
    private lateinit var manualBtn: Button
    private lateinit var historyBox: LinearLayout
    private lateinit var olderBox: LinearLayout
    private lateinit var historyToggleBtn: Button
    private lateinit var mapView: OfflineMapView
    private lateinit var mapStatusTv: TextView
    private lateinit var odometerTv: TextView
    private lateinit var pinStatusTv: TextView
    /** Auto-follow the bike while recording; dragging the map pauses it,
     *  ⌖ Me resumes it. */
    private var followMap = true
    /** Auto-center once on first good fix after Start watching / open. */
    private var autoCentered = false
    private var armRequestedMs = 0L
    private var pendingGpx: String? = null
    /** Reloads saved-trip list only when a trip saves/deletes (v1.20). */
    private val historyGate = HistoryRefreshGate()
    private lateinit var updateBtn: Button
    private var pendingUpdate: UpdateInfo? = null
    private var updateDownloading = false
    private val handler = Handler(Looper.getMainLooper())
    private val ticker = object : Runnable {
        override fun run() { refresh(); handler.postDelayed(this, 1000) }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        CrashReport.install(this)
        autoCentered = savedInstanceState?.getBoolean("autoCentered", false) ?: false
        armRequestedMs = savedInstanceState?.getLong("armRequestedMs", 0L) ?: 0L
        followMap = savedInstanceState?.getBoolean("followMap", true) ?: true
        // Fold 5: cover screen ~344dp wide (stacked, narrow-first);
        // unfolded ~690dp+ (map beside stats). Rebuilt on fold/unfold
        // via configChanges handling in onConfigurationChanged.
        val wide = resources.configuration.screenWidthDp >= 600
        val root = ScrollView(this)
        val col = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(dp(16), dp(16), dp(16), dp(16)) }
        val mapCol = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(dp(16), dp(16), dp(16), dp(16)) }
        if (wide) {
            val row = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
            row.addView(col, LinearLayout.LayoutParams(0, -2, 1f))
            row.addView(mapCol, LinearLayout.LayoutParams(0, -2, 1.2f))
            root.addView(row)
        } else {
            // stacked: map section appended after controls via mapCol merge below
            root.addView(col)
        }

        val versionName = try { packageManager.getPackageInfo(packageName, 0).versionName } catch (e: Exception) { "?" }
        col.addView(TextView(this).apply { text = "Trip Tracker  v$versionName"; textSize = 26f; setTextColor(Color.WHITE) })
        // Update banner: hidden unless a newer version is known. Full-width,
        // big tap target, wraps on the folded cover screen.
        updateBtn = Button(this).apply {
            textSize = 17f; minHeight = dp(56); visibility = View.GONE
            setBackgroundColor(Color.rgb(255, 196, 0)); setTextColor(Color.BLACK)
            setPadding(dp(12), dp(8), dp(12), dp(8))
            setOnClickListener { onUpdateTapped() }
        }
        col.addView(updateBtn, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(10) })
        speedTv = TextView(this).apply {
            text = "0"; textSize = 96f; gravity = Gravity.CENTER; setTextColor(Color.rgb(255, 196, 0))
        }
        col.addView(speedTv)
        col.addView(TextView(this).apply { text = "mph"; textSize = 20f; gravity = Gravity.CENTER; setTextColor(Color.LTGRAY) })
        statusTv = TextView(this).apply { gravity = Gravity.CENTER; textSize = 16f; setTextColor(Color.WHITE); setPadding(0, 16, 0, 8) }
        col.addView(statusTv)
        statsTv = TextView(this).apply { gravity = Gravity.CENTER; textSize = 17f; setTextColor(Color.LTGRAY) }
        col.addView(statsTv)

        armBtn = Button(this).apply { textSize = 20f; minHeight = dp(64); setOnClickListener { toggleArm() } }
        col.addView(armBtn, LinearLayout.LayoutParams(-1, -2).apply { topMargin = 24 })
        manualBtn = Button(this).apply { textSize = 17f; minHeight = dp(56); setOnClickListener { toggleManual() } }
        col.addView(manualBtn, LinearLayout.LayoutParams(-1, -2).apply { topMargin = 12 })

        mapView = OfflineMapView(this)
        // Persist fractional zoom so fold/unfold (recreate) never resets it.
        val prefs0 = getSharedPreferences("settings", MODE_PRIVATE)
        mapView.zoom = prefs0.getFloat("mapZoomF", prefs0.getInt("mapZoom", 15).toFloat()).toDouble()
        // Destination pin: persisted across opens; long-press drops/moves,
        // long-press directly on the pin removes it.
        mapView.pinEditable = true
        if (prefs0.getBoolean("hasDestPin", false)) {
            mapView.pinLat = prefs0.getFloat("destPinLat", 0f).toDouble()
            mapView.pinLon = prefs0.getFloat("destPinLon", 0f).toDouble()
        }
        mapView.onUserPan = { followMap = false }
        mapView.onPinChanged = { lat, lon ->
            val e = getSharedPreferences("settings", MODE_PRIVATE).edit()
            if (lat != null && lon != null) {
                e.putBoolean("hasDestPin", true)
                    .putFloat("destPinLat", lat.toFloat())
                    .putFloat("destPinLon", lon.toFloat())
            } else e.putBoolean("hasDestPin", false)
            e.apply(); updatePinStatus()
        }
        mapCol.addView(mapView, LinearLayout.LayoutParams(-1, dp(if (wide) 420 else 320)).apply { topMargin = dp(12) })
        val zoomRow = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        lateinit var zoomInBtn: Button
        zoomInBtn = Button(this).apply {
            // No number on the button (Theron): zoom level lives on
            // the map badge. Tight padding, single line, never truncated.
            text = "＋ Zoom"
            textSize = 17f; maxLines = 1; setPadding(dp(4), 0, dp(4), 0)
            setOnClickListener { mapView.zoomIn() }
        }
        mapView.onZoomChanged = { z ->
            // button label stays "＋ Zoom"; badge shows the level
            getSharedPreferences("settings", MODE_PRIVATE).edit().putFloat("mapZoomF", z.toFloat()).apply()
        }
        zoomRow.addView(zoomInBtn, LinearLayout.LayoutParams(0, dp(56), 1.4f))
        zoomRow.addView(Button(this).apply { text = "－ Zoom"; textSize = 17f; maxLines = 1; setPadding(dp(4), 0, dp(4), 0); setOnClickListener { mapView.zoomOut() } },
            LinearLayout.LayoutParams(0, dp(56), 1f))
        zoomRow.addView(Button(this).apply { text = "⌖ Me"; textSize = 17f; maxLines = 1; setPadding(dp(4), 0, dp(4), 0); setOnClickListener { centerMapOnMe() } },
            LinearLayout.LayoutParams(0, dp(56), 0.8f))
        mapCol.addView(zoomRow)
        pinStatusTv = TextView(this).apply { textSize = 15f; setTextColor(Color.rgb(255,196,0)); setPadding(0, 8, 0, 0) }
        mapCol.addView(pinStatusTv)
        mapCol.addView(Button(this).apply {
            text = "⬇ Download map for this area (~10 sq mi)"; textSize = 17f
            setOnClickListener { downloadMap() }
        }, LinearLayout.LayoutParams(-1, -2).apply { topMargin = 8 })
        mapStatusTv = TextView(this).apply { textSize = 14f; setTextColor(Color.LTGRAY); setPadding(0, 8, 0, 0) }
        mapCol.addView(mapStatusTv)
        mapCol.addView(Button(this).apply {
            text = "Delete downloaded map"; setOnClickListener {
                TileCache.deleteAll(this@MainActivity); mapView.refreshTiles(); updateMapStatus()
            }
        })
        if (!wide) col.addView(mapCol)
        col.addView(TextView(this).apply {
            text = "How it works: tap Start watching and allow location + notifications. " +
                "A trip starts by itself after 10 seconds at 5 mph or more and saves itself after 5 minutes below 5 mph. " +
                "It keeps working with the screen off — the notification shows your speed. " +
                "Trips stay on this phone only. Map: pinch to zoom, drag to look around, " +
                "long-press to drop a 🏁 destination pin, long-press the pin itself to remove it. " +
                "Start watching clears any old 🏁 pin."
            textSize = 14f; setTextColor(Color.GRAY); setPadding(0, 20, 0, 20)
        })
        odometerTv = TextView(this).apply { textSize = 17f; setTextColor(Color.rgb(255,196,0)); setPadding(0, 8, 0, 8) }
        col.addView(odometerTv)
        col.addView(Button(this).apply {
            text = "⚖ My weight (for calorie estimate)"
            setOnClickListener { weightDialog() }
        })
        // Most recent trip stays visible at the bottom; older trips are
        // folded behind the toggle so they don't stack up the main screen.
        // Toggle remembers expanded/collapsed across opens.
        historyBox = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        col.addView(historyBox)
        historyToggleBtn = Button(this).apply {
            text = "Show older trips"; textSize = 17f
            setOnClickListener {
                val now = !historyExpanded()
                getSharedPreferences("settings", MODE_PRIVATE).edit().putBoolean("historyExpanded", now).apply()
                refreshHistory()
            }
        }
        col.addView(historyToggleBtn, LinearLayout.LayoutParams(-1, dp(56)).apply { topMargin = dp(10) })
        olderBox = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; visibility = View.GONE }
        col.addView(olderBox)
        setContentView(root)
        LiveState.listener = { runOnUiThread { refresh() } }
        // Fused speed arrives ~5x/sec between GPS fixes: update just the
        // big mph number (full refresh stays on the 1s ticker/listener).
        LiveState.speedListener = { runOnUiThread {
            if (::speedTv.isInitialized) speedTv.text = "%.0f".format(LiveState.speedMph)
        } }
        refresh()
        checkForUpdate()
    }

    // ---- In-app updates -------------------------------------------------
    // Android won't silently install a sideloaded update. Closest thing:
    // check update.json on open (throttled, silent offline), show a banner,
    // tap -> download -> system installer -> one Install tap.

    private fun currentVersionCode(): Int = try {
        @Suppress("DEPRECATION") packageManager.getPackageInfo(packageName, 0).versionCode
    } catch (e: Exception) { 0 }

    private fun checkForUpdate() {
        val prefs = getSharedPreferences("settings", MODE_PRIVATE)
        // Re-show a previously found update without refetching.
        val cachedCode = prefs.getInt("pendingUpdateCode", 0)
        if (cachedCode > currentVersionCode()) {
            showUpdateBanner(UpdateInfo(cachedCode,
                prefs.getString("pendingUpdateName", "") ?: "",
                prefs.getString("pendingUpdateUrl", "") ?: "",
                prefs.getString("pendingUpdateNotes", "") ?: ""))
        }
        val now = System.currentTimeMillis()
        if (!UpdateLogic.shouldCheck(now, prefs.getLong("lastUpdateCheckMs", 0L))) return
        prefs.edit().putLong("lastUpdateCheckMs", now).apply()
        Thread {
            val info = Updater.fetchUpdateInfo() // null offline / no repo yet: silent
            if (info != null) {
                prefs.edit()
                    .putInt("pendingUpdateCode", info.versionCode)
                    .putString("pendingUpdateName", info.versionName)
                    .putString("pendingUpdateUrl", info.apkUrl)
                    .putString("pendingUpdateNotes", info.notes).apply()
                if (UpdateLogic.isNewer(info, currentVersionCode())) {
                    runOnUiThread { if (!isFinishing && !isDestroyed) showUpdateBanner(info) }
                }
            }
        }.start()
    }

    private fun showUpdateBanner(info: UpdateInfo) {
        if (info.apkUrl.isBlank()) return
        pendingUpdate = info
        if (!updateDownloading) {
            updateBtn.text = "⬆ Update available v${info.versionName} — tap to install"
            updateBtn.isEnabled = true
        }
        updateBtn.visibility = View.VISIBLE
    }

    private fun onUpdateTapped() {
        val info = pendingUpdate ?: return
        if (updateDownloading) return
        // One-time Android gate: Trip Tracker must be allowed to install apps.
        if (Build.VERSION.SDK_INT >= 26 && !packageManager.canRequestPackageInstalls()) {
            AlertDialog.Builder(this)
                .setTitle("One-time setting")
                .setMessage("Android needs your OK for Trip Tracker to install its own updates. " +
                    "Tap Open settings, turn on \"Allow from this source\", then come back and tap the update banner again.")
                .setPositiveButton("Open settings") { _, _ ->
                    try {
                        startActivity(Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
                            Uri.parse("package:$packageName")))
                    } catch (e: Exception) {
                        Toast.makeText(this, "Settings > Apps > Trip Tracker > Install unknown apps",
                            Toast.LENGTH_LONG).show()
                    }
                }
                .setNegativeButton("Not now", null)
                .show()
            return
        }
        // Already downloaded this version (e.g. installer was dismissed)?
        val prefs = getSharedPreferences("settings", MODE_PRIVATE)
        if (prefs.getInt("downloadedUpdateCode", 0) == info.versionCode &&
            Updater.updateFile(cacheDir).exists()) { launchInstaller(); return }
        val notes = if (info.notes.isNotBlank()) "\n\n${info.notes}" else ""
        AlertDialog.Builder(this)
            .setTitle("Update to v${info.versionName}?")
            .setMessage("Downloads the new version, then Android asks you to tap Install. " +
                "Your trips and downloaded map stay put.$notes")
            .setPositiveButton("Download & install") { _, _ -> downloadUpdate(info) }
            .setNegativeButton("Later", null)
            .show()
    }

    private fun downloadUpdate(info: UpdateInfo) {
        updateDownloading = true
        updateBtn.isEnabled = false
        updateBtn.text = "⬇ Downloading update v${info.versionName}…"
        Thread {
            var lastPct = -2
            val file = Updater.downloadApk(cacheDir, info.apkUrl) { pct ->
                if (pct != lastPct) {
                    lastPct = pct
                    runOnUiThread {
                        if (!isFinishing && !isDestroyed) updateBtn.text =
                            if (pct >= 0) "⬇ Downloading update v${info.versionName}… $pct%"
                            else "⬇ Downloading update v${info.versionName}…"
                    }
                }
            }
            runOnUiThread {
                updateDownloading = false
                if (isFinishing || isDestroyed) return@runOnUiThread
                if (file == null) {
                    updateBtn.isEnabled = true
                    updateBtn.text = "⬆ Update available v${info.versionName} — tap to install"
                    Toast.makeText(this, "Update download failed — check connection and tap the banner to retry.",
                        Toast.LENGTH_LONG).show()
                } else {
                    getSharedPreferences("settings", MODE_PRIVATE).edit()
                        .putInt("downloadedUpdateCode", info.versionCode).apply()
                    updateBtn.isEnabled = true
                    updateBtn.text = "⬆ Update downloaded — tap to install"
                    launchInstaller()
                }
            }
        }.start()
    }

    private fun launchInstaller() {
        val uri = Uri.parse("content://com.therondunn007.triptracker.fileprovider/trip-tracker.apk")
        val intent = Intent(Intent.ACTION_VIEW).apply {
            setDataAndType(uri, "application/vnd.android.package-archive")
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        try {
            startActivity(intent)
        } catch (e: Exception) {
            Toast.makeText(this, "Couldn't open the installer — tap the banner to retry.",
                Toast.LENGTH_LONG).show()
        }
    }

    private fun dp(v: Int): Int = (v * resources.displayMetrics.density).toInt()
    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putBoolean("autoCentered", autoCentered)
        outState.putLong("armRequestedMs", armRequestedMs)
        outState.putBoolean("followMap", followMap)
    }
    override fun onConfigurationChanged(newConfig: android.content.res.Configuration) {
        super.onConfigurationChanged(newConfig)
        recreate() // fold/unfold/rotate: rebuild stacked vs side-by-side
    }
    override fun onResume() { super.onResume(); handler.post(ticker); refreshHistory(); updateMapStatus() }
    override fun onPause() { handler.removeCallbacks(ticker); super.onPause() }

    private fun hasLocation() =
        checkSelfPermission(Manifest.permission.ACCESS_FINE_LOCATION) == PackageManager.PERMISSION_GRANTED

    private fun toggleArm() {
        if (LiveState.armed) {
            startService(Intent(this, TripService::class.java).setAction(TripService.ACTION_DISARM))
            return
        }
        val need = mutableListOf<String>()
        if (!hasLocation()) need.add(Manifest.permission.ACCESS_FINE_LOCATION)
        if (Build.VERSION.SDK_INT >= 33 &&
            checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED)
            need.add(Manifest.permission.POST_NOTIFICATIONS)
        if (need.isNotEmpty()) { requestPermissions(need.toTypedArray(), 7); return }
        startWatching()
    }
    override fun onRequestPermissionsResult(code: Int, perms: Array<out String>, results: IntArray) {
        super.onRequestPermissionsResult(code, perms, results)
        if (hasLocation()) startWatching()
        else Toast.makeText(this, "Location permission is needed to measure speed and distance.", Toast.LENGTH_LONG).show()
        refresh()
    }
    /** v1.19: Start watching clears any old destination pin (persisted
     *  prefs + live map + status). A pin dropped after arming stays. */
    private fun clearDestinationPin() {
        val remaining = destinationPinAfterStartWatching(
            if (mapView.hasPin) mapView.pinLat to mapView.pinLon else null)
        if (remaining == null) {
            getSharedPreferences("settings", MODE_PRIVATE).edit()
                .putBoolean("hasDestPin", false)
                .remove("destPinLat").remove("destPinLon").apply()
            mapView.pinLat = Double.NaN; mapView.pinLon = Double.NaN
            mapView.invalidate(); updatePinStatus()
        }
    }
    private fun startWatching() {
        clearDestinationPin() // old 🏁 pin never carries into a new ride
        autoCentered = false // center once on first good fix after arming
        armRequestedMs = System.currentTimeMillis()
        val i = Intent(this, TripService::class.java)
        if (Build.VERSION.SDK_INT >= 26) startForegroundService(i) else startService(i)
    }
    private fun toggleManual() {
        if (!LiveState.armed) { toggleArm(); return }
        val action = if (LiveState.recording) TripService.ACTION_MANUAL_STOP else TripService.ACTION_MANUAL_START
        startService(Intent(this, TripService::class.java).setAction(action))
    }

    private fun refresh() {
        speedTv.text = "%.0f".format(LiveState.speedMph)
        armBtn.text = if (LiveState.armed) "■ Stop watching" else "▶ Start watching"
        manualBtn.text = if (LiveState.recording) "Stop trip now (save)" else "Start trip now"
        manualBtn.isEnabled = LiveState.armed
        statusTv.text = when {
            !LiveState.armed -> "Not watching"
            LiveState.recording && LiveState.belowMs > 10000 -> {
                val remain = (TripRules.STOP_BELOW_MS - LiveState.belowMs).coerceAtLeast(0) / 1000
                "● Recording — auto-stop in %d:%02d if you stay stopped".format(remain / 60, remain % 60)
            }
            LiveState.recording -> "● Recording trip"
            LiveState.lastFixMs == 0L -> "Watching — waiting for GPS…"
            else -> "Watching — trip starts at 5 mph for 10 seconds"
        }
        val gps = if (LiveState.gpsAccuracyM >= 0) "GPS ±%.0f m".format(LiveState.gpsAccuracyM) else "GPS —"
        statsTv.text = if (LiveState.recording) {
            val elapsed = System.currentTimeMillis() - LiveState.tripStartMs
            val overallAvg = if (elapsed > 0) LiveState.tripMiles / (elapsed / 3600000.0) else 0.0
            val movingAvg = if (LiveState.movingMs > 0) LiveState.tripMiles / (LiveState.movingMs / 3600000.0) else overallAvg
            "%.2f mi  ·  %s  ·  max %.0f mph\nMoving avg %.1f mph  ·  Overall avg %.1f mph\nElevation ~%.0f ft  ·  gain ~%.0f ft  ·  %s".format(
                LiveState.tripMiles, fmtDuration(elapsed), LiveState.maxMph, movingAvg, overallAvg,
                if (LiveState.elevationFt.isNaN()) 0.0 else LiveState.elevationFt, LiveState.elevGainFt, gps)
        } else gps + if (!LiveState.elevationFt.isNaN()) "  ·  Elevation ~%.0f ft".format(LiveState.elevationFt) else ""
        if (!LiveState.lat.isNaN()) {
            mapView.posLat = LiveState.lat; mapView.posLon = LiveState.lon
            // Auto-center once on first good fix (even if user dragged
            // before it arrived); then follow rules as before.
            if (AutoCenter.shouldCenter(autoCentered, LiveState.lat, LiveState.gpsAccuracyM,
                    LiveState.lastFixMs, armRequestedMs, System.currentTimeMillis())) {
                autoCentered = true; followMap = true
                mapView.centerLat = LiveState.lat; mapView.centerLon = LiveState.lon
            } else if (LiveState.recording && followMap) { mapView.centerLat = LiveState.lat; mapView.centerLon = LiveState.lon }
        }
        mapView.route = LiveState.routePoints
        // Pick up a pin auto-dropped by the service at trip end while
        // this screen was open (only fills in when no pin is showing).
        if (!mapView.hasPin) {
            val prefs = getSharedPreferences("settings", MODE_PRIVATE)
            if (prefs.getBoolean("hasDestPin", false)) {
                mapView.pinLat = prefs.getFloat("destPinLat", 0f).toDouble()
                mapView.pinLon = prefs.getFloat("destPinLon", 0f).toDouble()
            }
        }
        mapView.invalidate()
        updatePinStatus()
        // A trip that just saved (manual/auto stop, Stop watching)
        // shows at the bottom + odometer updates right away (v1.20).
        if (::historyBox.isInitialized &&
            historyGate.shouldRefresh(LiveState.savedTripsVersion)) refreshHistory()
    }
    private fun updatePinStatus() {
        if (!::pinStatusTv.isInitialized) return
        pinStatusTv.text = when {
            !mapView.hasPin -> "🏁 No destination pin — long-press the map to drop one."
            LiveState.lat.isNaN() -> "🏁 Destination pin set (distance shows with GPS). Long-press the pin to remove it."
            else -> {
                val mi = MapMath.straightLineMiles(LiveState.lat, LiveState.lon, mapView.pinLat, mapView.pinLon)
                val d = if (mi < 0.1) "%.0f ft".format(mi * 5280) else "%.2f mi".format(mi)
                "🏁 Destination: $d away (straight line)" + if (!followMap && LiveState.recording) " · map follow paused — tap ⌖ Me" else ""
            }
        }
    }
    private fun centerMapOnMe() {
        followMap = true // ⌖ Me resumes auto-follow
        if (!LiveState.lat.isNaN()) { mapView.centerLat = LiveState.lat; mapView.centerLon = LiveState.lon; mapView.invalidate(); updatePinStatus() }
        else Toast.makeText(this, "No GPS fix yet — tap Start watching first.", Toast.LENGTH_LONG).show()
    }
    private fun updateMapStatus(extra: String = "") {
        val mb = TileCache.sizeBytes(this) / 1048576.0
        mapStatusTv.text = extra + "Offline map: %d tiles, %.1f MB on this phone.".format(TileCache.tileCount(this), mb)
    }
    private fun downloadMap() {
        if (LiveState.lat.isNaN()) {
            Toast.makeText(this, "No GPS fix yet — tap Start watching, wait for GPS, then download.", Toast.LENGTH_LONG).show(); return
        }
        val lat = LiveState.lat; val lon = LiveState.lon
        mapStatusTv.text = "Downloading map…"
        Thread {
            val fetched = TileCache.downloadArea(this, lat, lon) { done, total ->
                runOnUiThread { mapStatusTv.text = "Downloading map… %d / %d tiles".format(done, total) }
            }
            runOnUiThread {
                mapView.centerLat = lat; mapView.centerLon = lon; mapView.refreshTiles()
                updateMapStatus("Done — $fetched new tiles. ")
                Toast.makeText(this, "Offline map saved for this area.", Toast.LENGTH_LONG).show()
            }
        }.start()
    }

    private fun historyExpanded(): Boolean =
        getSharedPreferences("settings", MODE_PRIVATE).getBoolean("historyExpanded", false)

    private fun refreshHistory() {
        // Capture before loading: if another trip saves mid-load, the
        // version moves past this and the next refresh reloads again.
        historyGate.markSeen(LiveState.savedTripsVersion)
        historyBox.removeAllViews(); olderBox.removeAllViews()
        val trips = TripStore.load(this) // newest first
        odometerTv.text = "Lifetime odometer: %.1f mi  ·  %d trips".format(trips.sumOf { it.first.distanceMiles }, trips.size)
        val expanded = historyExpanded()
        val olderCount = maxOf(0, trips.size - 1)
        historyToggleBtn.text = if (expanded) "Hide older trips" else "Show older trips ($olderCount)"
        historyToggleBtn.visibility = if (olderCount > 0) View.VISIBLE else View.GONE
        olderBox.visibility = if (expanded) View.VISIBLE else View.GONE
        if (trips.isEmpty()) {
            historyBox.addView(TextView(this).apply { text = "No trips yet."; setTextColor(Color.GRAY); setPadding(0, 12, 0, 0) })
            return
        }
        val df = SimpleDateFormat("EEE MMM d, h:mm a", Locale.US)
        for ((index, pair) in trips.withIndex()) {
            val (trip, points) = pair
            val target = if (index == 0) historyBox else olderBox
            val row = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(0, 18, 0, 18) }
            row.addView(TextView(this).apply {
                text = "%s — %.2f mi".format(df.format(Date(trip.startMs)), trip.distanceMiles)
                textSize = 17f; setTextColor(Color.WHITE)
            })
            row.addView(TextView(this).apply {
                text = "%s · max %.0f mph · gain ~%.0f ft · ~%d cal\nMoving avg %.1f mph · Overall avg %.1f mph".format(
                    fmtDuration(trip.durationMs), trip.maxMph, trip.elevGainFt,
                    estimateCalories(trip.distanceMiles, if (trip.movingMs > 0) trip.movingMs else trip.durationMs, trip.elevGainFt, weightLb()),
                    trip.movingAvgMph, trip.avgMph)
                textSize = 14f; setTextColor(Color.LTGRAY)
            })
            val btnRow = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
            btnRow.addView(Button(this).apply {
                text = "▶ Replay trip"
                isEnabled = points.size >= 2
                setOnClickListener { openReplay(trip) }
            })
            btnRow.addView(Button(this).apply {
                text = "Show on Google Maps"
                isEnabled = points.isNotEmpty()
                setOnClickListener { openInMaps(points) }
            })
            btnRow.addView(Button(this).apply {
                text = "Details"; setOnClickListener { showDetails(trip, points) }
            })
            btnRow.addView(Button(this).apply {
                text = "Share"; setOnClickListener { shareTrip(trip, points) }
            })
            row.addView(btnRow)
            target.addView(row)
            target.addView(View(this).apply { setBackgroundColor(Color.DKGRAY) }, LinearLayout.LayoutParams(-1, 1))
        }
    }

    private fun openReplay(trip: Trip) {
        startActivity(Intent(this, ReplayActivity::class.java).putExtra("tripId", trip.id))
    }
    private fun openInMaps(points: List<RoutePoint>) {
        val url = googleMapsRouteUrl(points) ?: return
        try { startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url))) }
        catch (e: Exception) { Toast.makeText(this, "No maps app found.", Toast.LENGTH_LONG).show() }
    }

    private fun weightLb(): Double =
        getSharedPreferences("settings", MODE_PRIVATE).getFloat("weightLb", 180f).toDouble()
    private fun weightDialog() {
        val input = EditText(this).apply {
            inputType = android.text.InputType.TYPE_CLASS_NUMBER
            setText("%.0f".format(weightLb())); hint = "Weight in pounds"
        }
        AlertDialog.Builder(this).setTitle("My weight (lb)")
            .setMessage("Used only for the calorie estimate. Stays on this phone.")
            .setView(input)
            .setPositiveButton("Save") { _, _ ->
                input.text.toString().toFloatOrNull()?.let {
                    getSharedPreferences("settings", MODE_PRIVATE).edit().putFloat("weightLb", it).apply()
                    refreshHistory()
                }
            }.setNegativeButton("Cancel", null).show()
    }
    private fun shareTrip(trip: Trip, points: List<RoutePoint>) {
        val df = SimpleDateFormat("EEE MMM d, h:mm a", Locale.US)
        val text = "🚲 Trip %s — %.2f mi in %s, moving avg %.1f mph, overall avg %.1f mph, max %.0f mph, elevation gain ~%.0f ft.%s".format(
            df.format(Date(trip.startMs)), trip.distanceMiles, fmtDuration(trip.durationMs),
            trip.movingAvgMph, trip.avgMph, trip.maxMph, trip.elevGainFt,
            googleMapsRouteUrl(points)?.let { "\nRoute: $it" } ?: "")
        startActivity(Intent.createChooser(Intent(Intent.ACTION_SEND).apply {
            type = "text/plain"; putExtra(Intent.EXTRA_TEXT, text)
        }, "Share trip"))
    }
    private fun exportGpx(trip: Trip, points: List<RoutePoint>) {
        pendingGpx = tripToGpx(trip, points)
        val df = SimpleDateFormat("yyyyMMdd-HHmm", Locale.US)
        startActivityForResult(Intent(Intent.ACTION_CREATE_DOCUMENT).apply {
            addCategory(Intent.CATEGORY_OPENABLE); type = "application/gpx+xml"
            putExtra(Intent.EXTRA_TITLE, "trip-" + df.format(Date(trip.startMs)) + ".gpx")
        }, 42)
    }
    @Deprecated("activity result")
    override fun onActivityResult(code: Int, result: Int, data: Intent?) {
        super.onActivityResult(code, result, data)
        if (code == 42 && result == RESULT_OK && data?.data != null && pendingGpx != null) {
            try {
                contentResolver.openOutputStream(data.data!!)?.use { it.write(pendingGpx!!.toByteArray()) }
                Toast.makeText(this, "GPX saved.", Toast.LENGTH_LONG).show()
            } catch (e: Exception) { Toast.makeText(this, "Could not save GPX.", Toast.LENGTH_LONG).show() }
            pendingGpx = null
        }
    }
    private fun showDetails(trip: Trip, points: List<RoutePoint>) {
        val df = SimpleDateFormat("EEE MMM d, yyyy h:mm:ss a", Locale.US)
        val stoppedMs = maxOf(0L, trip.durationMs - trip.movingMs)
        val splits = mileSplits(points)
        val splitsTxt = if (splits.isEmpty()) "" else "\nMile splits:\n" + splits.joinToString("\n") {
            "  Mile %d: %s (avg %.1f mph)".format(it.mile, fmtDuration(it.splitMs), it.avgMph) }
        val msg = ("Start: %s\nEnd: %s\nDistance: %.2f mi\nTime: %s (moving %s, stopped %s)\n" +
            "Moving average: %.1f mph\nOverall average: %.1f mph\nMax: %.0f mph\nElevation gain: ~%.0f ft (estimate)\nCalories: ~%d (estimate)%s\nRoute points: %d%s").format(
            df.format(Date(trip.startMs)), df.format(Date(trip.endMs)), trip.distanceMiles,
            fmtDuration(trip.durationMs), fmtDuration(trip.movingMs), fmtDuration(stoppedMs),
            trip.movingAvgMph, trip.avgMph, trip.maxMph, trip.elevGainFt,
            estimateCalories(trip.distanceMiles, if (trip.movingMs > 0) trip.movingMs else trip.durationMs, trip.elevGainFt, weightLb()),
            if (trip.weather.isNotEmpty()) "\nWeather at start: " + trip.weather else "",
            points.size, splitsTxt)
        val preview = OfflineMapView(this).apply {
            route = points; zoom = 14.0; interactive = false
            if (points.isNotEmpty()) { centerLat = points.map { it.lat }.average(); centerLon = points.map { it.lon }.average() }
        }
        val box = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(dp(20), dp(10), dp(20), dp(16)) }
        box.addView(preview, LinearLayout.LayoutParams(-1, dp(220)))
        box.addView(TextView(this).apply { text = "Speed (mph)"; setPadding(0, dp(8), 0, 0) })
        box.addView(SpeedGraphView(this, points), LinearLayout.LayoutParams(-1, dp(130)))
        box.addView(TextView(this).apply { text = msg; setPadding(0, dp(10), 0, dp(12)) })
        // Custom full-width buttons: AlertDialog only has 3 button slots, and
        // calling setNeutralButton twice overwrites the first (that hid
        // Export GPX). Stacked 56dp buttons fit the folded cover screen.
        lateinit var dialog: AlertDialog
        fun actionButton(label: String, action: () -> Unit) {
            box.addView(Button(this).apply {
                text = label; textSize = 17f
                setOnClickListener { dialog.dismiss(); action() }
            }, LinearLayout.LayoutParams(-1, dp(56)).apply { topMargin = dp(8) })
        }
        actionButton("▶ Replay trip") { openReplay(trip) }
        actionButton("Show on Google Maps") { openInMaps(points) }
        actionButton("Export GPX") { exportGpx(trip, points) }
        actionButton("Delete trip") { TripStore.delete(this, trip.id); refreshHistory() }
        actionButton("Close") { }
        dialog = AlertDialog.Builder(this)
            .setTitle("Trip details")
            .setView(ScrollView(this).apply { addView(box) })
            .create()
        dialog.show()
    }
}

/** Simple in-app route preview (no map tiles / API key needed). */
class RoutePreviewView(ctx: android.content.Context, private val points: List<RoutePoint>) : View(ctx) {
    private val line = Paint().apply { color = Color.rgb(255, 196, 0); strokeWidth = 6f; style = Paint.Style.STROKE; isAntiAlias = true }
    private val dot = Paint().apply { isAntiAlias = true }
    private val textPaint = Paint().apply { color = Color.LTGRAY; textSize = 36f; isAntiAlias = true }
    override fun onDraw(canvas: Canvas) {
        canvas.drawColor(Color.rgb(18, 28, 46))
        if (points.size < 2) { canvas.drawText("No route recorded", 30f, height / 2f, textPaint); return }
        var minLat = points.minOf { it.lat }; var maxLat = points.maxOf { it.lat }
        var minLon = points.minOf { it.lon }; var maxLon = points.maxOf { it.lon }
        if (maxLat - minLat < 0.001) { maxLat += 0.0005; minLat -= 0.0005 }
        if (maxLon - minLon < 0.001) { maxLon += 0.0005; minLon -= 0.0005 }
        val pad = 40f
        fun x(lon: Double) = pad + ((lon - minLon) / (maxLon - minLon) * (width - 2 * pad)).toFloat()
        fun y(lat: Double) = height - pad - ((lat - minLat) / (maxLat - minLat) * (height - 2 * pad)).toFloat()
        val path = Path()
        points.forEachIndexed { i, p -> if (i == 0) path.moveTo(x(p.lon), y(p.lat)) else path.lineTo(x(p.lon), y(p.lat)) }
        canvas.drawPath(path, line)
        dot.color = Color.GREEN; canvas.drawCircle(x(points.first().lon), y(points.first().lat), 14f, dot)
        dot.color = Color.RED; canvas.drawCircle(x(points.last().lon), y(points.last().lat), 14f, dot)
    }
}

/** Speed-over-time graph for a trip. */
class SpeedGraphView(ctx: android.content.Context, private val points: List<RoutePoint>) : View(ctx) {
    private val line = Paint().apply { color = Color.rgb(255, 196, 0); strokeWidth = 5f; style = Paint.Style.STROKE; isAntiAlias = true }
    private val axis = Paint().apply { color = Color.GRAY; textSize = 30f; isAntiAlias = true }
    override fun onDraw(canvas: Canvas) {
        canvas.drawColor(Color.rgb(18, 28, 46))
        if (points.size < 2) { canvas.drawText("No speed data", 24f, height / 2f, axis); return }
        val maxMph = maxOf(10.0, points.maxOf { it.mph })
        val t0 = points.first().ms; val t1 = maxOf(t0 + 1, points.last().ms)
        val path = Path()
        points.forEachIndexed { i, p ->
            val x = ((p.ms - t0).toDouble() / (t1 - t0) * (width - 90) + 70).toFloat()
            val y = (height - 30 - p.mph / maxMph * (height - 70)).toFloat()
            if (i == 0) path.moveTo(x, y) else path.lineTo(x, y)
        }
        canvas.drawPath(path, line)
        canvas.drawText("%.0f".format(maxMph), 8f, 36f, axis)
        canvas.drawText("0", 8f, height - 16f, axis)
    }
}
