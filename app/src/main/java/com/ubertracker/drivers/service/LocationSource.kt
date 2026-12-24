package com.ubertracker.drivers.service

import android.Manifest
import android.annotation.SuppressLint
import android.content.Context
import android.content.pm.PackageManager
import android.location.Location
import android.location.LocationListener
import android.location.LocationManager
import android.location.LocationRequest
import android.os.Build
import android.os.Bundle
import android.os.Looper
import com.ubertracker.drivers.engine.GeoPoint
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.coroutines.resume

/** Device location through the platform API, so Google Play services is not needed. */
class LocationSource(private val context: Context) {
    private val manager = context.getSystemService(LocationManager::class.java)
    private var listener: LocationListener? = null

    @Volatile var last: GeoPoint? = null
        private set

    val permitted: Boolean
        get() = context.checkSelfPermission(Manifest.permission.ACCESS_COARSE_LOCATION) == PackageManager.PERMISSION_GRANTED ||
            context.checkSelfPermission(Manifest.permission.ACCESS_FINE_LOCATION) == PackageManager.PERMISSION_GRANTED

    private fun providers(): List<String> {
        val wanted = if (Build.VERSION.SDK_INT >= 31 && manager.hasProvider(LocationManager.FUSED_PROVIDER)) {
            listOf(LocationManager.FUSED_PROVIDER)
        } else {
            listOf(LocationManager.GPS_PROVIDER, LocationManager.NETWORK_PROVIDER)
        }
        return wanted.filter { it in manager.allProviders }
    }

    @SuppressLint("MissingPermission")
    fun start(onFix: (Location) -> Unit = {}) {
        if (!permitted || listener != null) return
        val l = listenerFor {
            last = GeoPoint(it.latitude, it.longitude)
            onFix(it)
        }
        listener = l
        providers().forEach { p ->
            // With only coarse permission, GPS throws on older versions; the network provider still works.
            runCatching {
                manager.getLastKnownLocation(p)?.takeIf(::isRecent)?.let { last = GeoPoint(it.latitude, it.longitude) }
                if (Build.VERSION.SDK_INT >= 31) {
                    // Without this, the fused provider saves power and the route misses turns.
                    val request = LocationRequest.Builder(UPDATE_MS).setQuality(LocationRequest.QUALITY_HIGH_ACCURACY)
                        .setMinUpdateDistanceMeters(UPDATE_METERS).build()
                    manager.requestLocationUpdates(p, request, context.mainExecutor, l)
                } else manager.requestLocationUpdates(p, UPDATE_MS, UPDATE_METERS, l, Looper.getMainLooper())
            }
        }
    }

    fun stop() {
        listener?.let { manager.removeUpdates(it) }
        listener = null
        last = null
    }

    /** One position for "use my current location" buttons. */
    @SuppressLint("MissingPermission")
    suspend fun current(): GeoPoint? {
        if (!permitted) return null
        providers().firstNotNullOfOrNull { p ->
            runCatching { manager.getLastKnownLocation(p) }.getOrNull()?.takeIf(::isRecent)
        }?.let { return GeoPoint(it.latitude, it.longitude) }
        return withTimeoutOrNull(15_000) {
            suspendCancellableCoroutine { cont ->
                var once: LocationListener? = null
                once = listenerFor { loc ->
                    once?.let { manager.removeUpdates(it) }
                    if (cont.isActive) cont.resume(GeoPoint(loc.latitude, loc.longitude))
                }
                cont.invokeOnCancellation { once.let { manager.removeUpdates(it) } }
                providers().forEach { p ->
                    runCatching { manager.requestLocationUpdates(p, 0L, 0f, once, Looper.getMainLooper()) }
                }
            }
        }
    }

    private fun isRecent(l: Location) = System.currentTimeMillis() - l.time < 2 * 60_000L

    // Every method is overridden because Android 10 and older call them without defaults.
    private fun listenerFor(onLocation: (Location) -> Unit) = object : LocationListener {
        override fun onLocationChanged(location: Location) = onLocation(location)
        override fun onProviderEnabled(provider: String) = Unit
        override fun onProviderDisabled(provider: String) = Unit

        @Deprecated("Deprecated in Java")
        override fun onStatusChanged(provider: String?, status: Int, extras: Bundle?) = Unit
    }

    private companion object {
        const val UPDATE_MS = 8_000L
        const val UPDATE_METERS = 25f
    }
}
