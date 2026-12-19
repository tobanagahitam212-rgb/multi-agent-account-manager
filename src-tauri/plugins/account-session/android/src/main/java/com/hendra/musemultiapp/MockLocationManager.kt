package com.hendra.musemultiapp

import android.content.Context
import android.content.Intent
import android.location.Criteria
import android.location.Location
import android.location.LocationManager
import android.location.provider.ProviderProperties
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.provider.Settings
import kotlin.math.asin
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.sin

/**
 * Official Android mock-location path (no root): this app must be picked
 * by the user as the "Mock location app" in Developer Options. Only then
 * does LocationManager accept test providers from us; otherwise every
 * call throws SecurityException and we report that honestly instead of
 * pretending the system GPS moved.
 *
 * Movement model (the approach used by joystick fake-GPS apps in
 * general; implemented here from scratch, see docs/fake-gps-research.md
 * for the license research): a current position plus a speed (m/s) and
 * bearing (degrees clockwise from north). Once per second the position
 * advances along a great circle by speed * elapsed time and is pushed
 * to the gps/network/fused test providers with the real speed/bearing
 * filled into the Location, so receiving apps see a walking/driving
 * device instead of a teleporting statue.
 *
 * Deliberately no random jitter: jitter would fight the accuracy the
 * user picked and make joystick movement non-deterministic. The
 * accuracy field already tells receiving apps how uncertain the fix is.
 */
internal object MockLocationManager {
    data class Status(
        val developerOptionsEnabled: Boolean,
        val mockActive: Boolean,
        val providers: List<String>,
        val error: String?,
        // Current (possibly moving) position and movement. Added for the
        // joystick UI; existing fields above keep their meaning.
        val latitude: Double = 0.0,
        val longitude: Double = 0.0,
        val speedMps: Double = 0.0,
        val bearingDeg: Double = 0.0,
        val moving: Boolean = false,
    )

    /** Mean Earth radius, metres. */
    private const val EARTH_RADIUS_M = 6_371_008.8

    /** 100 m/s = 360 km/h: above any joystick preset, below absurd. */
    private const val MAX_SPEED_MPS = 100.0

    /** One arrow-key/joystick tap never jumps further than this. */
    private const val MAX_STEP_M = 10_000.0

    private const val TICK_MS = 1_000L

    /** Joystick drags fire many updates; don't flood the providers. */
    private const val MIN_PUSH_INTERVAL_MS = 200L

    /**
     * If the device dozed, the handler pauses with it. Cap the elapsed
     * time one tick may apply so waking up is not a teleport.
     */
    private const val MAX_DT_SECONDS = 5.0

    private val handler = Handler(Looper.getMainLooper())
    private var tickRunnable: Runnable? = null
    private var pushing = false
    private var latitude = 0.0
    private var longitude = 0.0
    private var accuracyM = 25f
    private var speedMps = 0.0
    private var bearingDeg = 0.0
    private var lastError: String? = null
    private var lastAdvanceElapsedMs = 0L
    private var lastPushElapsedMs = 0L

    // One-shot speed/bearing reported for a single moveStep push, so a
    // step does not look like a position jump at speed 0.
    private var transientSpeedMps: Double? = null
    private var transientBearingDeg: Double? = null

    private val activeProviders = linkedSetOf<String>()

    private fun providerNames(): List<String> {
        val names = mutableListOf(
            LocationManager.GPS_PROVIDER,
            LocationManager.NETWORK_PROVIDER,
        )
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            names.add(LocationManager.FUSED_PROVIDER)
        }
        return names
    }

    fun developerOptionsEnabled(context: Context): Boolean =
        Settings.Global.getInt(
            context.contentResolver,
            Settings.Global.DEVELOPMENT_SETTINGS_ENABLED,
            0,
        ) == 1

    fun openDeveloperSettings(context: Context): Boolean {
        val intents = listOf(
            Intent(Settings.ACTION_APPLICATION_DEVELOPMENT_SETTINGS),
            Intent(Settings.ACTION_SETTINGS),
        )
        for (intent in intents) {
            try {
                intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                context.startActivity(intent)
                return true
            } catch (_: Throwable) {
                // try the next, more generic settings screen
            }
        }
        return false
    }

    @Synchronized
    fun status(context: Context): Status = Status(
        developerOptionsEnabled = developerOptionsEnabled(context),
        mockActive = pushing,
        providers = activeProviders.toList(),
        error = lastError,
        latitude = latitude,
        longitude = longitude,
        speedMps = if (pushing) speedMps else 0.0,
        bearingDeg = bearingDeg,
        moving = pushing && speedMps > 0.0,
    )

    /**
     * Start (or update) pushing the chosen coordinates to the GPS,
     * network and fused test providers once per second. Idempotent:
     * calling it again while already pushing just moves the anchor
     * point (movement speed/bearing are kept, so re-applying the saved
     * city does not kill an active joystick; [stop] resets movement).
     * Returns an error string when Android refuses, which almost always
     * means this app is not selected as the mock location app yet.
     */
    @Synchronized
    fun start(context: Context, lat: Double, lng: Double, accuracy: Float): String? {
        if (!lat.isFinite() || !lng.isFinite()) {
            lastError = "Koordinat tidak valid"
            return lastError
        }
        latitude = lat.coerceIn(-90.0, 90.0)
        longitude = normalizeLongitude(lng)
        accuracyM = accuracy.coerceIn(1f, 100_000f)
        val lm = context.getSystemService(Context.LOCATION_SERVICE) as? LocationManager
        if (lm == null) {
            lastError = "LocationManager tidak tersedia"
            return lastError
        }

        var addError = ensureProviders(lm, forceRecreate = false)
        if (activeProviders.isEmpty()) {
            pushing = false
            cancelTick()
            lastError = addError ?: "Mock location ditolak Android"
            return lastError
        }

        val wasPushing = pushing
        pushing = true
        // The anchor was just set explicitly; never apply elapsed time
        // from before this call to the new position.
        lastAdvanceElapsedMs = SystemClock.elapsedRealtime()

        var delivered = pushOnce(context, stopOnTotalFailure = false)
        if (delivered == 0) {
            // Providers we thought were alive are gone (mock app was
            // deselected/re-selected mid-session). Recreate them once
            // before giving up, so a plain re-start self-heals.
            addError = ensureProviders(lm, forceRecreate = true)
            if (activeProviders.isNotEmpty()) {
                delivered = pushOnce(context, stopOnTotalFailure = false)
            }
        }
        if (delivered == 0) {
            pushing = false
            speedMps = 0.0
            activeProviders.clear()
            cancelTick()
            if (lastError == null) {
                lastError = addError ?: "Mock location ditolak Android"
            }
            return lastError
        }

        if (!wasPushing || tickRunnable == null) {
            scheduleTick(context.applicationContext)
        }
        return null
    }

    /** Clean stop: no more pushes, providers removed, movement reset. */
    @Synchronized
    fun stop(context: Context) {
        pushing = false
        speedMps = 0.0
        transientSpeedMps = null
        transientBearingDeg = null
        lastError = null
        lastAdvanceElapsedMs = 0L
        cancelTick()
        val lm = context.getSystemService(Context.LOCATION_SERVICE) as? LocationManager
        for (provider in activeProviders.toList()) {
            try {
                lm?.setTestProviderEnabled(provider, false)
            } catch (_: Throwable) {
            }
            try {
                lm?.removeTestProvider(provider)
            } catch (_: Throwable) {
            }
        }
        activeProviders.clear()
    }

    /**
     * Joystick control: move continuously at [speedMps] metres/second
     * toward [bearingDeg] (degrees clockwise from north; any finite
     * value, normalized to [0, 360)). Speed is clamped to
     * [0, MAX_SPEED_MPS]; speed 0 stops movement but keeps the bearing
     * as the last heading. Requires an active mock ([start] first).
     * Returns an error string, or null on success. Safe to call at
     * joystick-drag frequency: pushes are throttled, state is not.
     */
    @Synchronized
    fun setMovement(context: Context, speedMps: Double, bearingDeg: Double): String? {
        if (!speedMps.isFinite() || !bearingDeg.isFinite()) {
            return "Kecepatan/arah tidak valid"
        }
        if (!pushing) {
            return "Mock location belum aktif"
        }
        // Settle the position under the OLD movement first, so a
        // direction change never applies retroactively.
        advanceTo(SystemClock.elapsedRealtime())
        this.speedMps = speedMps.coerceIn(0.0, MAX_SPEED_MPS)
        this.bearingDeg = normalizeBearing(bearingDeg)
        if (SystemClock.elapsedRealtime() - lastPushElapsedMs >= MIN_PUSH_INTERVAL_MS) {
            pushOnce(context, stopOnTotalFailure = true)
        }
        return if (pushing) null else lastError
    }

    /** Stop moving, keep mocking the current position. Idempotent. */
    @Synchronized
    fun stopMovement(context: Context): String? {
        if (!pushing) {
            speedMps = 0.0
            return null
        }
        return setMovement(context, 0.0, bearingDeg)
    }

    /**
     * One discrete step of [meters] toward [bearingDeg] (negative
     * meters step backwards), clamped to ±[MAX_STEP_M]. The step is
     * pushed immediately with a transient speed/bearing; continuous
     * movement settings are unchanged. Requires an active mock.
     * Returns an error string, or null on success.
     */
    @Synchronized
    fun moveStep(context: Context, bearingDeg: Double, meters: Double): String? {
        if (!bearingDeg.isFinite() || !meters.isFinite()) {
            return "Arah/jarak tidak valid"
        }
        if (!pushing) {
            return "Mock location belum aktif"
        }
        val step = meters.coerceIn(-MAX_STEP_M, MAX_STEP_M)
        if (step == 0.0) return null
        advanceTo(SystemClock.elapsedRealtime())
        val heading = normalizeBearing(bearingDeg)
        val (nextLat, nextLng) = destinationPoint(latitude, longitude, step, heading)
        latitude = nextLat
        longitude = nextLng
        transientSpeedMps = kotlin.math.abs(step).coerceAtMost(MAX_SPEED_MPS)
        transientBearingDeg = if (step >= 0) heading else normalizeBearing(heading + 180.0)
        try {
            pushOnce(context, stopOnTotalFailure = true)
        } finally {
            transientSpeedMps = null
            transientBearingDeg = null
        }
        return if (pushing) null else lastError
    }

    /**
     * Great-circle destination from ([lat], [lng]) travelling
     * [distanceM] metres (may be negative) along [bearingDeg].
     * Spherical Earth; error vs WGS84 geodesic is < 0.5% of distance,
     * far below GPS accuracy at joystick speeds. Handles the
     * antimeridian (longitude normalized to [-180, 180)) and the poles
     * (crossing a pole flips longitude by ~180°, as it should).
     */
    internal fun destinationPoint(
        lat: Double,
        lng: Double,
        distanceM: Double,
        bearingDeg: Double,
    ): Pair<Double, Double> {
        val angular = distanceM / EARTH_RADIUS_M
        val bearing = Math.toRadians(normalizeBearing(bearingDeg))
        val phi1 = Math.toRadians(lat.coerceIn(-90.0, 90.0))
        val lambda1 = Math.toRadians(normalizeLongitude(lng))
        val sinPhi2 = sin(phi1) * cos(angular) +
            cos(phi1) * sin(angular) * cos(bearing)
        val phi2 = asin(sinPhi2.coerceIn(-1.0, 1.0))
        val lambda2 = lambda1 + atan2(
            sin(bearing) * sin(angular) * cos(phi1),
            cos(angular) - sin(phi1) * sin(phi2),
        )
        return Pair(
            Math.toDegrees(phi2).coerceIn(-90.0, 90.0),
            normalizeLongitude(Math.toDegrees(lambda2)),
        )
    }

    internal fun normalizeBearing(bearingDeg: Double): Double =
        ((bearingDeg % 360.0) + 360.0) % 360.0

    internal fun normalizeLongitude(lng: Double): Double =
        ((lng + 540.0) % 360.0) - 180.0

    /**
     * Add any missing test providers (or all of them again when
     * [forceRecreate]). Returns the last refusal message, if any.
     * Caller must hold the lock.
     */
    private fun ensureProviders(lm: LocationManager, forceRecreate: Boolean): String? {
        var lastAddError: String? = null
        for (provider in providerNames()) {
            if (!forceRecreate && provider in activeProviders) continue
            try {
                try {
                    lm.removeTestProvider(provider)
                } catch (_: Throwable) {
                }
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                    lm.addTestProvider(
                        provider,
                        false, false, false, false, true, true, true,
                        ProviderProperties.POWER_USAGE_LOW,
                        ProviderProperties.ACCURACY_FINE,
                    )
                } else {
                    @Suppress("DEPRECATION")
                    lm.addTestProvider(
                        provider,
                        false, false, false, false, true, true, true,
                        Criteria.POWER_LOW,
                        Criteria.ACCURACY_FINE,
                    )
                }
                lm.setTestProviderEnabled(provider, true)
                activeProviders.add(provider)
            } catch (t: Throwable) {
                activeProviders.remove(provider)
                lastAddError = t.message ?: t.javaClass.simpleName
            }
        }
        return lastAddError
    }

    private fun scheduleTick(appContext: Context) {
        cancelTick()
        val runnable = object : Runnable {
            override fun run() {
                synchronized(this@MockLocationManager) {
                    if (!pushing) {
                        tickRunnable = null
                        return
                    }
                    advanceTo(SystemClock.elapsedRealtime())
                    pushOnce(appContext, stopOnTotalFailure = true)
                    if (pushing) {
                        handler.postDelayed(this, TICK_MS)
                    } else {
                        // Total provider failure already recorded in
                        // lastError by pushOnce; status() reports it.
                        tickRunnable = null
                    }
                }
            }
        }
        tickRunnable = runnable
        handler.postDelayed(runnable, TICK_MS)
    }

    private fun cancelTick() {
        tickRunnable?.let { handler.removeCallbacks(it) }
        tickRunnable = null
    }

    /** Advance the position by speed * elapsed time. Caller holds lock. */
    private fun advanceTo(nowElapsedMs: Long) {
        val last = lastAdvanceElapsedMs
        lastAdvanceElapsedMs = nowElapsedMs
        if (!pushing || speedMps <= 0.0 || last <= 0L) return
        val dtSeconds = ((nowElapsedMs - last) / 1000.0)
            .coerceIn(0.0, MAX_DT_SECONDS)
        if (dtSeconds <= 0.0) return
        val (nextLat, nextLng) =
            destinationPoint(latitude, longitude, speedMps * dtSeconds, bearingDeg)
        latitude = nextLat
        longitude = nextLng
    }

    /**
     * Push the current position to every active provider. Returns how
     * many providers accepted it. Providers that refuse are dropped;
     * if all refuse and [stopOnTotalFailure], pushing stops and
     * [lastError] says why, so status() never claims a live mock that
     * Android has revoked. Caller must hold the lock.
     */
    private fun pushOnce(context: Context, stopOnTotalFailure: Boolean): Int {
        val lm = context.getSystemService(Context.LOCATION_SERVICE) as? LocationManager
        if (lm == null) {
            lastError = "LocationManager tidak tersedia"
            if (stopOnTotalFailure) {
                pushing = false
                speedMps = 0.0
            }
            return 0
        }
        val effectiveSpeed = transientSpeedMps ?: speedMps
        val effectiveBearing = transientBearingDeg ?: bearingDeg
        var delivered = 0
        var firstFailure: String? = null
        for (provider in activeProviders.toList()) {
            val location = Location(provider).apply {
                latitude = this@MockLocationManager.latitude
                longitude = this@MockLocationManager.longitude
                accuracy = accuracyM
                altitude = 0.0
                bearing = effectiveBearing.toFloat()
                speed = effectiveSpeed.toFloat()
                time = System.currentTimeMillis()
                elapsedRealtimeNanos = SystemClock.elapsedRealtimeNanos()
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                    bearingAccuracyDegrees = 1.0f
                    speedAccuracyMetersPerSecond = 0.1f
                    verticalAccuracyMeters = accuracyM
                }
                extras = Bundle().apply { putInt("satellites", 12) }
            }
            try {
                lm.setTestProviderLocation(provider, location)
                delivered++
            } catch (t: Throwable) {
                activeProviders.remove(provider)
                if (firstFailure == null) {
                    firstFailure = "$provider: ${t.message ?: t.javaClass.simpleName}"
                }
            }
        }
        lastPushElapsedMs = SystemClock.elapsedRealtime()
        when {
            delivered == 0 -> {
                lastError = "Mock location ditolak Android" +
                    (firstFailure?.let { " ($it)" } ?: "") +
                    ". Periksa pilihan aplikasi mock location di Opsi Developer."
                if (stopOnTotalFailure) {
                    pushing = false
                    speedMps = 0.0
                    activeProviders.clear()
                }
            }
            firstFailure != null -> {
                lastError = "Sebagian provider mock ditolak ($firstFailure)"
            }
            else -> lastError = null
        }
        return delivered
    }
}
