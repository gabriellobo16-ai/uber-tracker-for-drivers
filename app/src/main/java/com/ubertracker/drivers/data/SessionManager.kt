@file:Suppress("DEPRECATION") // security-crypto is deprecated but was requested; it is only used in this file.

package com.ubertracker.drivers.data

import android.content.Context
import android.content.SharedPreferences
import androidx.security.crypto.EncryptedSharedPreferences
import androidx.security.crypto.MasterKey
import com.ubertracker.drivers.engine.DestinationAnchor
import com.ubertracker.drivers.engine.DriverConfig
import com.ubertracker.drivers.engine.GeoPoint

/** Offer area as fractions of the screen, so it survives any resolution. */
data class CropFractions(val left: Float, val top: Float, val right: Float, val bottom: Float) {
    companion object {
        val DEFAULT = CropFractions(0f, 0.35f, 1f, 1f)
    }
}

/** Driver settings, encrypted on this device. */
class SessionManager private constructor(private val prefs: SharedPreferences) {

    /** Every feature is free, so this is always true. */
    val isPro: Boolean get() = true

    // ---- Settings ----

    var config: DriverConfig
        get() = DriverConfig().let { d ->
            DriverConfig(
                double(K_GOAL, d.dailyGoal), double(K_HOURLY, d.minHourly),
                double(K_MILE, d.minPerMile), double(K_COST, d.costPerMile),
            )
        }
        set(v) = prefs.edit()
            .putString(K_GOAL, v.dailyGoal.toString()).putString(K_HOURLY, v.minHourly.toString())
            .putString(K_MILE, v.minPerMile.toString()).putString(K_COST, v.costPerMile.toString()).apply()

    /** Minutes after midnight, or null when unset. */
    var finishMinute: Int?
        get() = prefs.getInt(K_FINISH, -1).takeIf { it in 0..1439 }
        set(v) = prefs.edit().putInt(K_FINISH, v ?: -1).apply()

    /** When the driver last set the goal count back to $0, or 0. Older rides stay saved but stop counting toward the goal. */
    var goalResetMs: Long
        get() = prefs.getLong("goal_reset", 0L)
        set(v) = prefs.edit().putLong("goal_reset", v).apply()

    var anchor: DestinationAnchor?
        get() {
            val label = prefs.getString(K_HOME, null) ?: return null
            val lat = prefs.getString(K_HOME_LAT, null)?.toDoubleOrNull()
            val lon = prefs.getString(K_HOME_LON, null)?.toDoubleOrNull()
            return DestinationAnchor(label, if (lat != null && lon != null) GeoPoint(lat, lon) else null)
        }
        set(v) = prefs.edit().putString(K_HOME, v?.label)
            .putString(K_HOME_LAT, v?.location?.lat?.toString())
            .putString(K_HOME_LON, v?.location?.lon?.toString()).apply()

    var driverPackages: Set<String>
        get() = (prefs.getString(K_PACKAGES, null) ?: DEFAULT_PACKAGE)
            .split(',').map { it.trim() }.filter { it.isNotEmpty() }.toSet().ifEmpty { setOf(DEFAULT_PACKAGE) }
        set(v) = prefs.edit().putString(K_PACKAGES, v.joinToString(",")).apply()

    var deadhead: Double
        get() = double(K_DEADHEAD, 1.0)
        set(v) = prefs.edit().putString(K_DEADHEAD, v.toString()).apply()

    fun crop(landscape: Boolean): CropFractions {
        val v = prefs.getString(cropKey(landscape), null)?.split(',')?.mapNotNull { it.toFloatOrNull() }
        return if (v?.size == 4) CropFractions(v[0], v[1], v[2], v[3]) else CropFractions.DEFAULT
    }

    fun setCrop(landscape: Boolean, c: CropFractions) =
        prefs.edit().putString(cropKey(landscape), "${c.left},${c.top},${c.right},${c.bottom}").apply()

    /** The driver has read what screen reading and location are used for. Asked again in 1.0.6, which added ride tracking. */
    var disclosureAccepted: Boolean
        get() = prefs.getBoolean("disclosure_rides", false)
        set(v) = prefs.edit().putBoolean("disclosure_rides", v).apply()

    /** HUD position for one screen shape, or null until the driver has dragged it there. */
    fun hudPosition(screen: String): Pair<Int, Int>? {
        val v = prefs.getString("hud_$screen", null)?.split(',')?.mapNotNull { it.toIntOrNull() }
        return if (v?.size == 2) v[0] to v[1] else null
    }

    fun setHudPosition(screen: String, x: Int, y: Int) = prefs.edit().putString("hud_$screen", "$x,$y").apply()

    private fun cropKey(landscape: Boolean) = if (landscape) "crop_landscape" else "crop_portrait"
    private fun double(key: String, default: Double) = prefs.getString(key, null)?.toDoubleOrNull() ?: default

    companion object {
        const val DEFAULT_PACKAGE = "com.ubercab.driver"
        private const val FILE = "session_secure"
        private const val K_GOAL = "goal"
        private const val K_HOURLY = "min_hourly"
        private const val K_MILE = "min_mile"
        private const val K_COST = "cost_mile"
        private const val K_FINISH = "finish"
        private const val K_HOME = "home"
        private const val K_HOME_LAT = "home_lat"
        private const val K_HOME_LON = "home_lon"
        private const val K_PACKAGES = "packages"
        private const val K_DEADHEAD = "deadhead"

        @Volatile private var instance: SessionManager? = null

        fun get(context: Context): SessionManager = instance ?: synchronized(this) {
            instance ?: SessionManager(open(context.applicationContext)).also { instance = it }
        }

        private fun open(context: Context): SharedPreferences = try {
            create(context)
        } catch (e: Exception) {
            // The keystore key can be lost after some OS updates. The file is then unreadable for good,
            // so start again with default settings.
            context.deleteSharedPreferences(FILE)
            create(context)
        }

        private fun create(context: Context): SharedPreferences = EncryptedSharedPreferences.create(
            context,
            FILE,
            MasterKey.Builder(context).setKeyScheme(MasterKey.KeyScheme.AES256_GCM).build(),
            EncryptedSharedPreferences.PrefKeyEncryptionScheme.AES256_SIV,
            EncryptedSharedPreferences.PrefValueEncryptionScheme.AES256_GCM,
        )
    }
}
