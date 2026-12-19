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

/**
 * Official Android mock-location path (no root): this app must be picked
 * by the user as the "Mock location app" in Developer Options. Only then
 * does LocationManager accept test providers from us; otherwise every
 * call throws SecurityException and we report that honestly instead of
 * pretending the system GPS moved.
 */
internal object MockLocationManager {
    data class Status(
        val developerOptionsEnabled: Boolean,
        val mockActive: Boolean,
        val providers: List<String>,
        val error: String?,
    )

    private val handler = Handler(Looper.getMainLooper())
    private var pushing = false
    private var latitude = 0.0
    private var longitude = 0.0
    private var accuracyM = 25f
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
        error = null,
    )

    /**
     * Start (or update) pushing the chosen coordinates to the GPS,
     * network and fused test providers once per second. Returns an
     * error string when Android refuses, which almost always means
     * this app is not selected as the mock location app yet.
     */
    @Synchronized
    fun start(context: Context, lat: Double, lng: Double, accuracy: Float): String? {
        latitude = lat
        longitude = lng
        accuracyM = accuracy.coerceIn(1f, 100_000f)
        val lm = context.getSystemService(Context.LOCATION_SERVICE) as? LocationManager
            ?: return "LocationManager tidak tersedia"
        var lastError: String? = null
        for (provider in providerNames()) {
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
                lastError = t.message ?: t.javaClass.simpleName
            }
        }
        if (activeProviders.isEmpty()) {
            pushing = false
            return lastError ?: "Mock location ditolak Android"
        }
        if (!pushing) {
            pushing = true
            handler.post(pushRunnable(context.applicationContext))
        } else {
            pushOnce(context)
        }
        return null
    }

    @Synchronized
    fun stop(context: Context) {
        pushing = false
        handler.removeCallbacksAndMessages(null)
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

    private fun pushRunnable(appContext: Context): Runnable = object : Runnable {
        override fun run() {
            synchronized(this@MockLocationManager) {
                if (!pushing) return
                pushOnce(appContext)
                handler.postDelayed(this, 1000L)
            }
        }
    }

    private fun pushOnce(context: Context) {
        val lm = context.getSystemService(Context.LOCATION_SERVICE) as? LocationManager ?: return
        for (provider in activeProviders.toList()) {
            val location = Location(provider).apply {
                latitude = this@MockLocationManager.latitude
                longitude = this@MockLocationManager.longitude
                accuracy = accuracyM
                altitude = 0.0
                bearing = 0f
                speed = 0f
                time = System.currentTimeMillis()
                elapsedRealtimeNanos = SystemClock.elapsedRealtimeNanos()
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                    bearingAccuracyDegrees = 0.1f
                    speedAccuracyMetersPerSecond = 0.1f
                    verticalAccuracyMeters = accuracyM
                }
                extras = Bundle().apply { putInt("satellites", 12) }
            }
            try {
                lm.setTestProviderLocation(provider, location)
            } catch (_: Throwable) {
                // Provider was removed (mock app deselected); the next
                // status check / save will surface the refusal again.
            }
        }
    }
}
