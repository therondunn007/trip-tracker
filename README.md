# Trip Tracker

Bike trip / speed tracker for Theron's Galaxy Z Fold 5. Package
`com.therondunn007.triptracker`, own keystore `trip-tracker.keystore`
(alias `triptracker`) — **never regenerate it, and never upload it to
GitHub** (see `.gitignore`); every update must be signed with the same key
or Android refuses to install over the existing app.

Build: `bash build.sh` (manual aapt2 + kotlinc + d8 + apksigner, no Gradle).
Tests: `jvm-test/TestMain.kt` against `TripLogic.kt` + `UpdateCheck.kt`.

## Features

- Big mph readout, trip distance/time, avg/max speed, GPS accuracy.
- Auto-start after ≥5 mph sustained 10 seconds, auto-stop/save after 5 continuous minutes below
  5 mph (timer resets if moving again); manual Start/Stop too.
- Foreground service (location type) + partial wake lock + persistent
  notification: keeps recording screen-off while armed. Stop watching or
  swipe-away from Recents = GPS fully off, notification gone, trip saved.
- Trip history on-device only; most recent trip visible, older trips behind
  a "Show older trips" toggle. Details: mile splits, speed graph,
  elevation gain/current (estimate), calories (weight setting, default
  180 lb, estimate), moving vs stopped time, weather snapshot at trip
  start (Open-Meteo, no key, silent offline), lifetime odometer.
- Route trail on an offline OpenStreetMap map: "Download map for this
  area" caches ~10 sq mi (z12–17, ~600 tiles); display zoom to z20 by
  upscaling. Upright 🚲 marker (never rotates). Zoom level badge on map.
- "Show on Google Maps" per trip (start/end + ≤9 sampled waypoints),
  Share (summary + Maps link), GPX export via save picker.
- In-app replay player: map as video, 🚲 along route, scrub bar,
  restart/±10s, play/pause, 1×/4×/16×/60×, zoom buttons, live stats.
- Map gestures (v1.10): pinch to zoom (smooth fractional 12–20, focal,
  persisted), one-finger drag to pan (pauses auto-follow; ⌖ Me / ⌖ Bike
  resumes), long-press drops/moves a checkered finish-flag destination
  pin, long-press directly on the pin removes it (only there). Pin
  persists across opens, but Start watching clears any old pin
  (v1.19); a pin dropped after arming stays. Straight-line distance
  shown. Replay map gestures too.
- Folded cover screen (~344dp) stacked/simple; unfolded side-by-side.

## Auto-update (v1.9+)

Android won't silently install a sideloaded update, so this is the closest
thing: on open (throttled to once per 10 minutes, silent when offline) the
app fetches `update.json` from this repo's `main` branch. If `versionCode`
is newer than the installed app, a gold banner appears:
"⬆ Update available vX — tap to install". Tapping downloads the APK to the
app cache (progress on the banner) and opens the system installer — one
more tap on **Install**. First time only, Android asks to allow Trip
Tracker to install apps ("Allow from this source"); the app walks through
that setting. Trips, settings, and the downloaded map survive updates.

`update.json` format:

```json
{"versionCode": 10, "versionName": "1.9",
 "apkUrl": "https://github.com/therondunn007/trip-tracker/releases/latest/download/trip-tracker.apk",
 "notes": "What changed, shown in the update dialog."}
```

## Releasing a new version (order matters)

1. Bump `versionCode`/`versionName` in `app/src/main/AndroidManifest.xml`.
2. `bash build.sh`, run the JVM tests, audit.
3. Upload the changed source files to GitHub `therondunn007/trip-tracker`
   (never the keystore, APK, or `build/`).
4. Create a GitHub Release (tag e.g. `v1.10`) and attach the APK named
   exactly `trip-tracker.apk`.
5. **Last**, update `update.json` on `main` to the new
   versionCode/versionName/notes — this is what makes phones offer the
   update, so the release asset must already exist before this step.

## Version history (recent)

- v1.20 (code 21): saved trip + odometer appear immediately when a trip
  stops while the app is open (version-counter refresh gate).

- v1.10 (code 11): pinch zoom, drag pan, checkered destination pin.
- v1.9 (code 10): in-app auto-update check + one-tap install banner.
- v1.8 (code 9): bicycle marker stays upright, never rotates.
- v1.7 (code 8): zoom numbers off buttons (level on map badge only).
- v1.6 (code 7): version in title, zoom badge, persisted zoom, max z20.
- v1.5 (code 6): deeper map zoom (z17→z20 upscaled).
- v1.4 (code 5): in-app replay player.
- v1.3 (code 4): 🚲 emoji marker.
- v1.2 (code 3): Export GPX button fix, collapsible older trips.
- v1.1 (code 2): GPS lifecycle (armed screen-off on; stop/swipe-away off).
- v1.0 (code 1): first build.
