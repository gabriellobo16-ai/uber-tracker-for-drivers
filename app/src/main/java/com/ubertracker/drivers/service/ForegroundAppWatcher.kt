package com.ubertracker.drivers.service

import android.app.AppOpsManager
import android.app.usage.UsageEvents
import android.app.usage.UsageStatsManager
import android.content.Context
import android.os.Build
import android.os.Process
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext

enum class UberStatus(val label: String) {
    UBER_ONLINE("● Uber Active"),
    STANDBY("○ Uber Standby"),
    NO_USAGE_ACCESS("! Grant Usage Access"),
}

/** Tells whether a configured driver app is on screen. Runs only inside the online service. */
class ForegroundAppWatcher(
    private val context: Context,
    private val packages: () -> Set<String>,
) {
    private val usage = context.getSystemService(UsageStatsManager::class.java)
    private var foreground: String? = null
    private var queriedUntil = 0L

    /** Polls until the calling coroutine is cancelled. */
    suspend fun watch(onStatus: (UberStatus) -> Unit) {
        while (true) {
            onStatus(withContext(Dispatchers.Default) { check() })
            delay(POLL_MS)
        }
    }

    private fun check(): UberStatus {
        if (!hasAccess(context)) {
            queriedUntil = 0L
            return UberStatus.NO_USAGE_ACCESS
        }
        val now = System.currentTimeMillis()
        // The first look goes back far enough to find an app that has been open for a while. Later
        // looks overlap a little because events can be written late.
        val from = if (queriedUntil == 0L) now - FIRST_LOOKBACK_MS else queriedUntil - OVERLAP_MS
        val events = usage.queryEvents(from, now)
        val event = UsageEvents.Event()
        while (events != null && events.hasNextEvent()) {
            events.getNextEvent(event)
            @Suppress("DEPRECATION") // Same value as ACTIVITY_RESUMED, and available on API 26.
            if (event.eventType == UsageEvents.Event.MOVE_TO_FOREGROUND) foreground = event.packageName
        }
        queriedUntil = now
        return if (foreground in packages()) UberStatus.UBER_ONLINE else UberStatus.STANDBY
    }

    companion object {
        private const val POLL_MS = 2_000L
        private const val OVERLAP_MS = 5_000L
        private const val FIRST_LOOKBACK_MS = 3 * 60 * 60_000L

        fun hasAccess(context: Context): Boolean {
            val ops = context.getSystemService(AppOpsManager::class.java)
            val mode = if (Build.VERSION.SDK_INT >= 29) {
                ops.unsafeCheckOpNoThrow(AppOpsManager.OPSTR_GET_USAGE_STATS, Process.myUid(), context.packageName)
            } else {
                @Suppress("DEPRECATION")
                ops.checkOpNoThrow(AppOpsManager.OPSTR_GET_USAGE_STATS, Process.myUid(), context.packageName)
            }
            return mode == AppOpsManager.MODE_ALLOWED
        }
    }
}
