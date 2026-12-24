package com.example.data.location

import android.Manifest
import android.annotation.SuppressLint
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.location.Location
import android.location.LocationListener
import android.location.LocationManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.CancellationSignal
import android.os.Handler
import android.os.Looper
import androidx.core.content.ContextCompat
import org.json.JSONObject
import java.util.Locale
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference

/**
 * Provides foreground location access and native map directions for extensions
 * holding the `location` permission (see docs/extensions/guide.md).
 *
 * Uses Android's framework [LocationManager] so it works across devices with or
 * without Google Play Services and adds no extra APK dependencies.
 */
class ExtensionLocationService(context: Context) {

    private val app = context.applicationContext
    private val locationManager: LocationManager? =
        app.getSystemService(Context.LOCATION_SERVICE) as? LocationManager

    fun coarseGranted(): Boolean = granted(Manifest.permission.ACCESS_COARSE_LOCATION)

    fun fineGranted(): Boolean = granted(Manifest.permission.ACCESS_FINE_LOCATION)

    fun hasAnyLocationPermission(): Boolean = coarseGranted() || fineGranted()

    /**
     * Reflects whether Android currently allows background location reads.
     * Ortho Tips does not force or auto-prompt `ACCESS_BACKGROUND_LOCATION`, so
     * on Android 10+ this stays `false` unless explicitly granted externally.
     */
    fun backgroundGranted(): Boolean = when {
        !hasAnyLocationPermission() -> false
        Build.VERSION.SDK_INT < Build.VERSION_CODES.Q -> true
        else -> granted(Manifest.permission.ACCESS_BACKGROUND_LOCATION)
    }

    fun providerEnabled(): Boolean {
        val manager = locationManager ?: return false
        return runCatching {
            manager.isProviderEnabled(LocationManager.GPS_PROVIDER) ||
                manager.isProviderEnabled(LocationManager.NETWORK_PROVIDER)
        }.getOrDefault(false)
    }

    fun status(): JSONObject = JSONObject()
        .put("available", locationManager != null)
        .put("granted", hasAnyLocationPermission())
        .put("coarseGranted", coarseGranted())
        .put("fineGranted", fineGranted())
        .put("backgroundGranted", backgroundGranted())
        .put("providerEnabled", providerEnabled())

    @SuppressLint("MissingPermission")
    fun getLastKnown(): JSONObject? {
        if (!hasAnyLocationPermission()) return null
        val manager = locationManager ?: return null
        return bestLastKnownLocation(manager)?.let(::locationToJson)
    }

    /**
     * Requests a fresh location fix up to [timeoutMs], falling back to a cached
     * last-known location if the provider times out (for example indoors or in
     * underground parking). Blocking call: invoke off the main thread.
     */
    @SuppressLint("MissingPermission")
    fun getCurrent(highAccuracy: Boolean = true, timeoutMs: Long = DEFAULT_TIMEOUT_MS): JSONObject? {
        check(hasAnyLocationPermission()) { "Location access not granted" }
        val manager = locationManager ?: return null
        val clampedTimeout = timeoutMs.coerceIn(MIN_TIMEOUT_MS, MAX_TIMEOUT_MS)

        val candidates = buildList {
            if (highAccuracy && fineGranted() && isEnabled(manager, LocationManager.GPS_PROVIDER)) {
                add(LocationManager.GPS_PROVIDER)
            }
            if (isEnabled(manager, LocationManager.NETWORK_PROVIDER)) {
                add(LocationManager.NETWORK_PROVIDER)
            }
            if (fineGranted() && isEnabled(manager, LocationManager.GPS_PROVIDER) && LocationManager.GPS_PROVIDER !in this) {
                add(LocationManager.GPS_PROVIDER)
            }
        }

        if (candidates.isEmpty()) {
            return bestLastKnownLocation(manager)?.let(::locationToJson)
        }

        val fresh = requestFix(manager, candidates.first(), clampedTimeout)
            ?: if (candidates.size > 1) requestFix(manager, candidates[1], minOf(clampedTimeout, 4_000L)) else null

        val chosen = pickBetterLocation(fresh, bestLastKnownLocation(manager))
        return chosen?.let(::locationToJson)
    }

    /**
     * Opens the user's preferred maps app with turn-by-turn directions to the
     * given coordinates. Tries a standard Google Maps HTTPS directions URL
     * first and falls back to a `geo:` URI if no handler is available.
     */
    fun openDirections(args: JSONObject): Boolean {
        val lat = args.optDouble("latitude", Double.NaN)
        val lon = args.optDouble("longitude", Double.NaN)
        require(isValidCoordinate(lat, lon)) { "Invalid coordinates" }
        val label = args.optString("label").take(120)
        val mode = args.optString("mode", "w")

        val directionsUri = buildDirectionsUri(lat, lon, mode)
        val fallbackUri = buildGeoUri(lat, lon, label)

        val primaryIntent = Intent(Intent.ACTION_VIEW, directionsUri)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        if (runCatching { app.startActivity(primaryIntent) }.isSuccess) return true

        val fallbackIntent = Intent(Intent.ACTION_VIEW, fallbackUri)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        return runCatching { app.startActivity(fallbackIntent) }.isSuccess
    }

    @SuppressLint("MissingPermission")
    private fun requestFix(manager: LocationManager, provider: String, timeoutMs: Long): Location? {
        val result = AtomicReference<Location?>(null)
        val latch = CountDownLatch(1)
        val mainHandler = Handler(Looper.getMainLooper())

        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            val signal = CancellationSignal()
            val started = runCatching {
                manager.getCurrentLocation(provider, signal, ContextCompat.getMainExecutor(app)) { loc ->
                    result.set(loc)
                    latch.countDown()
                }
            }.isSuccess
            if (!started) return null
            val finished = runCatching { latch.await(timeoutMs, TimeUnit.MILLISECONDS) }.getOrDefault(false)
            if (!finished) signal.cancel()
            result.get()
        } else {
            val listener = object : LocationListener {
                override fun onLocationChanged(location: Location) {
                    result.set(location)
                    latch.countDown()
                }

                @Deprecated("Deprecated in Java")
                override fun onStatusChanged(provider: String?, status: Int, extras: Bundle?) = Unit
                override fun onProviderEnabled(provider: String) = Unit
                override fun onProviderDisabled(provider: String) {
                    latch.countDown()
                }
            }
            val started = runCatching {
                mainHandler.post {
                    runCatching {
                        @Suppress("DEPRECATION")
                        manager.requestSingleUpdate(provider, listener, Looper.getMainLooper())
                    }.onFailure { latch.countDown() }
                }
            }.isSuccess
            if (!started) return null
            runCatching { latch.await(timeoutMs, TimeUnit.MILLISECONDS) }
            mainHandler.post { runCatching { manager.removeUpdates(listener) } }
            result.get()
        }
    }

    @SuppressLint("MissingPermission")
    private fun bestLastKnownLocation(manager: LocationManager): Location? {
        val providers = buildList {
            if (fineGranted()) add(LocationManager.GPS_PROVIDER)
            add(LocationManager.NETWORK_PROVIDER)
            add(LocationManager.PASSIVE_PROVIDER)
        }
        var best: Location? = null
        for (provider in providers) {
            val loc = runCatching { manager.getLastKnownLocation(provider) }.getOrNull() ?: continue
            best = pickBetterLocation(loc, best)
        }
        return best
    }

    private fun isEnabled(manager: LocationManager, provider: String): Boolean =
        runCatching { manager.isProviderEnabled(provider) }.getOrDefault(false)

    private fun granted(permission: String): Boolean =
        ContextCompat.checkSelfPermission(app, permission) == PackageManager.PERMISSION_GRANTED

    companion object {
        const val DEFAULT_TIMEOUT_MS = 10_000L
        private const val MIN_TIMEOUT_MS = 1_500L
        private const val MAX_TIMEOUT_MS = 25_000L
        private const val TWO_MINUTES_MS = 120_000L

        fun isValidCoordinate(latitude: Double, longitude: Double): Boolean =
            latitude.isFinite() && longitude.isFinite() &&
                latitude in -90.0..90.0 && longitude in -180.0..180.0

        fun normalizeTravelMode(mode: String?): String = when (mode?.trim()?.lowercase(Locale.ROOT)) {
            "d", "drive", "driving", "car" -> "driving"
            "b", "bike", "bicycle", "bicycling", "cycling" -> "bicycling"
            "t", "transit", "bus" -> "transit"
            else -> "walking"
        }

        fun buildDirectionsUrl(latitude: Double, longitude: Double, mode: String? = "w"): String {
            val travelMode = normalizeTravelMode(mode)
            val lat = String.format(Locale.US, "%.6f", latitude)
            val lon = String.format(Locale.US, "%.6f", longitude)
            return "https://www.google.com/maps/dir/?api=1&destination=$lat,$lon&travelmode=$travelMode"
        }

        fun buildDirectionsUri(latitude: Double, longitude: Double, mode: String? = "w"): Uri =
            Uri.parse(buildDirectionsUrl(latitude, longitude, mode))

        fun buildGeoUri(latitude: Double, longitude: Double, label: String = ""): Uri {
            val lat = String.format(Locale.US, "%.6f", latitude)
            val lon = String.format(Locale.US, "%.6f", longitude)
            val query = if (label.isNotBlank()) "$lat,$lon(${Uri.encode(label)})" else "$lat,$lon"
            return Uri.parse("geo:$lat,$lon?q=$query")
        }

        fun locationToJson(location: Location): JSONObject = JSONObject()
            .put("latitude", location.latitude)
            .put("longitude", location.longitude)
            .put("accuracy", if (location.hasAccuracy()) location.accuracy.toDouble() else JSONObject.NULL)
            .put("altitude", if (location.hasAltitude()) location.altitude else JSONObject.NULL)
            .put("speed", if (location.hasSpeed()) location.speed.toDouble() else JSONObject.NULL)
            .put("bearing", if (location.hasBearing()) location.bearing.toDouble() else JSONObject.NULL)
            .put("provider", location.provider ?: "unknown")
            .put("timestamp", location.time)

        internal fun pickBetterLocation(candidate: Location?, currentBest: Location?): Location? {
            if (candidate == null) return currentBest
            if (currentBest == null) return candidate
            val timeDelta = candidate.time - currentBest.time
            val isSignificantlyNewer = timeDelta > TWO_MINUTES_MS
            val isSignificantlyOlder = timeDelta < -TWO_MINUTES_MS
            val isNewer = timeDelta > 0

            if (isSignificantlyNewer) return candidate
            if (isSignificantlyOlder) return currentBest

            val accuracyDelta = candidate.accuracy - currentBest.accuracy
            val isMoreAccurate = accuracyDelta < 0
            val isSignificantlyLessAccurate = accuracyDelta > 200f
            return when {
                isMoreAccurate -> candidate
                isNewer && !isSignificantlyLessAccurate -> candidate
                else -> currentBest
            }
        }
    }
}
