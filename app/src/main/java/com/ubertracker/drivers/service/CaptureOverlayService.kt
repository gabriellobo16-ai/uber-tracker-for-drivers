package com.ubertracker.drivers.service

import android.app.Activity
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.content.res.Configuration
import android.graphics.drawable.Icon
import android.hardware.display.DisplayManager
import android.location.Location
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionManager
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.provider.Settings
import android.view.Display
import android.widget.Toast
import com.ubertracker.drivers.R
import com.ubertracker.drivers.data.OfferEntity
import com.ubertracker.drivers.data.SessionManager
import com.ubertracker.drivers.data.Telemetry
import com.ubertracker.drivers.data.TelemetryRepository
import com.ubertracker.drivers.engine.AreaNames
import com.ubertracker.drivers.engine.CheatCodeEngine
import com.ubertracker.drivers.engine.DemandPaceEstimator
import com.ubertracker.drivers.engine.GeoPoint
import com.ubertracker.drivers.engine.HudText
import com.ubertracker.drivers.engine.OfferEvaluation
import com.ubertracker.drivers.engine.OfferParser
import com.ubertracker.drivers.engine.OfferStabilizer
import com.ubertracker.drivers.engine.ParsedOffer
import com.ubertracker.drivers.engine.ShiftClock
import com.ubertracker.drivers.engine.TrackFilter
import com.ubertracker.drivers.engine.TrackPoint
import com.ubertracker.drivers.engine.TripPhase
import com.ubertracker.drivers.engine.TripTracker
import com.ubertracker.drivers.engine.ZoneAndDestinationEngine
import com.ubertracker.drivers.ui.MainActivity
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlin.math.min
import kotlin.math.roundToInt

/** Exists only between "I'm Online" and "I'm Offline". Nothing in the app starts it any other way. */
class CaptureOverlayService : Service(), HudActions {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val database = Mutex() // keeps an update from overtaking the insert it depends on
    private val clock = ShiftClock()
    private val estimator = DemandPaceEstimator()
    private val stabilizer = OfferStabilizer()

    private lateinit var session: SessionManager
    private lateinit var repository: TelemetryRepository
    private lateinit var location: LocationSource
    private var hud: OverlayHudBinder? = null
    private var ocr: OfferOcrProcessor? = null
    private var projection: MediaProjection? = null

    private var pro = false
    private var capture = CaptureState.OFF
    private var telemetry = Telemetry()
    private var zones = ZoneAndDestinationEngine(emptyList(), emptyList())
    private var engine: CheatCodeEngine? = null

    private var shiftId: Long? = null
    private var lastPoint: TrackPoint? = null
    /** Positions that arrive before the shift has been saved. */
    private val waitingPoints = mutableListOf<TrackPoint>()

    private var onlineSinceMs = 0L
    /** Start of the current wait. Lies in the future while a logged trip is still being driven. */
    private var waitStartMs = 0L
    private var waitZone: String? = null
    /** Start of the time without a passenger, which declined offers do not reset. */
    private var idleSinceMs = 0L

    private class LiveOffer(var offer: ParsedOffer, var evaluation: OfferEvaluation, var dropoffZone: String?, val seenAtMs: Long) {
        var rowId: Long? = null
    }

    private var live: LiveOffer? = null

    private val tracker = TripTracker<LiveOffer>()
    private var rideStartMs = 0L
    private var rideMiles = 0.0

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_START -> {
                val consent = consentFrom(intent)
                if (!isRunning) goOnline(consent) else if (consent != null) rearm(consent)
            }
            ACTION_STOP -> goOffline()
            else -> if (!isRunning) stopSelf()
        }
        return START_NOT_STICKY // never come back without the driver
    }

    // ---- Online / offline ----

    private fun goOnline(consent: Intent?) {
        session = SessionManager.get(this)
        repository = TelemetryRepository(this)
        location = LocationSource(this)
        pro = session.isPro
        val now = System.currentTimeMillis()
        onlineSinceMs = now
        waitStartMs = now
        idleSinceMs = now
        engine = CheatCodeEngine(zones, session.config) // usable before the first database load
        isRunning = true
        enterForeground(withProjection = pro && consent != null)

        if (!Settings.canDrawOverlays(this)) return goOffline()
        if (!showHud()) return goOffline()
        getSystemService(DisplayManager::class.java).registerDisplayListener(displayListener, Handler(Looper.getMainLooper()))

        if (pro) {
            location.start(::recordRoute)
            capture = CaptureState.STOPPED
            if (consent != null) startCapture(consent)
            scope.launch {
                ForegroundAppWatcher(this@CaptureOverlayService) { session.driverPackages }.watch(::onUberStatus)
            }
        }
        // The main screen shows the same numbers, and the HUD would cover its buttons.
        scope.launch {
            mainScreenOpen.collect {
                hud?.setVisible(!it)
                pauseOcrIfNeeded()
                if (!it) refresh() // the goal may have been changed or reset there
            }
        }
        scope.launch {
            shiftId = write { repository.startShift(now) }
            waitingPoints.forEach(::savePoint)
            waitingPoints.clear()
            write { repository.resumeRide(now) }?.let(::resume)
        }
        scope.launch {
            while (true) {
                delay(RIDE_CHECK_MS)
                tracker.tick(uberInFront, System.currentTimeMillis())?.let(::onRideEvent)
            }
        }
        scope.launch {
            refresh()
            waitZone = zones.zoneAt(location.last)?.key
            var ticks = 0
            while (true) {
                delay(TICK_MS)
                if (++ticks % TICKS_PER_MINUTE == 0) {
                    write {
                        repository.addOnline(System.currentTimeMillis(), minutes = 1)
                        shiftId?.let { repository.extendShift(it, System.currentTimeMillis()) }
                    }
                    refresh()
                } else render()
            }
        }
    }

    private fun showHud(): Boolean {
        val h = OverlayHudBinder(this, session::hudPosition, this)
        try {
            h.show()
        } catch (e: RuntimeException) { // permission withdrawn between the check and here
            return false
        }
        h.setVisible(!mainScreenOpen.value)
        hud = h
        return true
    }

    /** Runs quietly while online, for the Ride History map. */
    private fun recordRoute(fix: Location) {
        val point = TrackPoint(System.currentTimeMillis(), GeoPoint(fix.latitude, fix.longitude), newStretch = lastPoint == null)
        if (!TrackFilter.keep(lastPoint, point, fix.accuracy)) return
        lastPoint?.let { if (tracker.phase != TripPhase.NONE) rideMiles += ZoneAndDestinationEngine.milesBetween(it.at, point.at) }
        lastPoint = point
        if (shiftId == null) waitingPoints += point else savePoint(point)
    }

    private fun savePoint(point: TrackPoint) {
        val id = shiftId ?: return
        scope.launch { write { repository.addTrackPoint(id, point) } }
    }

    private fun goOffline() {
        // Outside this service's scope, which is about to be cancelled.
        shiftId?.let { id -> CoroutineScope(Dispatchers.IO).launch { repository.extendShift(id, System.currentTimeMillis()) } }
        if (tracker.phase != TripPhase.NONE) toast("Your ride is still open. Go back online to finish it.")
        scope.cancel() // stops the foreground-app watcher first
        getSystemService(DisplayManager::class.java).unregisterDisplayListener(displayListener)
        if (::location.isInitialized) location.stop()
        releaseCapture()
        hud?.remove()
        hud = null
        stopForeground(STOP_FOREGROUND_REMOVE)
        isRunning = false
        stopSelf()
    }

    override fun onDestroy() {
        if (isRunning) goOffline()
        super.onDestroy()
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        onScreenChanged()
    }

    /** Folding, unfolding and rotating. Some foldables report this before, or without, a configuration change. */
    private val displayListener = object : DisplayManager.DisplayListener {
        override fun onDisplayAdded(displayId: Int) = Unit
        override fun onDisplayRemoved(displayId: Int) = Unit
        override fun onDisplayChanged(displayId: Int) {
            if (displayId == Display.DEFAULT_DISPLAY) onScreenChanged()
        }
    }

    private fun onScreenChanged() {
        val h = hud ?: return
        if (h.densityChanged()) {
            // Text and spacing were sized for the other screen, so build the HUD again.
            h.remove()
            hud = null
            if (!showHud()) return goOffline()
            render()
        } else h.onScreenChanged()
        ocr?.onScreenChanged()
    }

    // ---- Capture ----

    @Suppress("DEPRECATION")
    private fun consentFrom(intent: Intent): Intent? {
        if (intent.getIntExtra(EXTRA_RESULT_CODE, Activity.RESULT_CANCELED) != Activity.RESULT_OK) return null
        return if (Build.VERSION.SDK_INT >= 33) intent.getParcelableExtra(EXTRA_CONSENT, Intent::class.java)
        else intent.getParcelableExtra(EXTRA_CONSENT)
    }

    private fun rearm(consent: Intent) {
        if (!pro) return
        releaseCapture()
        enterForeground(withProjection = true)
        startCapture(consent)
        render()
    }

    private fun startCapture(consent: Intent) {
        try {
            val p = getSystemService(MediaProjectionManager::class.java)
                .getMediaProjection(Activity.RESULT_OK, consent) ?: return
            projection = p
            // Android 14 requires the callback before the virtual display is created.
            p.registerCallback(projectionCallback, Handler(Looper.getMainLooper()))
            stabilizer.reset()
            ocr = OfferOcrProcessor(
                context = this,
                crop = session::crop,
                overlayRect = { hud?.bounds },
                wantsAnotherRead = { stabilizer.wantsAnotherRead },
                wholeScreen = { tracker.watching },
                gapMs = { if (tracker.phase == TripPhase.NONE) 0L else RIDE_READ_GAP_MS },
                onText = ::onScreenText,
                onBlocked = { blocked ->
                    capture = if (blocked) CaptureState.BLOCKED else CaptureState.READY
                    render()
                },
            ).also { it.start(p) }
            pauseOcrIfNeeded()
            capture = CaptureState.READY
        } catch (e: RuntimeException) { // consent expired or was refused by the system
            releaseCapture()
            capture = CaptureState.STOPPED
        }
    }

    private val projectionCallback = object : MediaProjection.Callback() {
        override fun onStop() {
            // Stopped from the status bar chip, the lock screen, or by another capturing app.
            releaseCapture()
            capture = CaptureState.STOPPED
            if (isRunning) {
                enterForeground(withProjection = false)
                render()
            }
        }
    }

    private fun releaseCapture() {
        ocr?.release()
        ocr = null
        projection?.let {
            projection = null
            it.unregisterCallback(projectionCallback)
            it.stop()
        }
    }

    private fun onUberStatus(status: UberStatus) {
        if (!isRunning) return
        val changed = uberStatus.value != status
        liveStatus.value = status
        // Without usage access there is no way to tell, so keep reading.
        val pause = status == UberStatus.STANDBY
        pauseOcrIfNeeded()
        if (capture == CaptureState.READY && pause) capture = CaptureState.PAUSED
        else if (capture == CaptureState.PAUSED && !pause) capture = CaptureState.READY
        if (changed) render()
    }

    /** Ride History lists real offers, so the app must never read its own main screen. */
    private fun pauseOcrIfNeeded() {
        ocr?.paused = uberStatus.value == UberStatus.STANDBY || mainScreenOpen.value
    }

    // ---- Offers ----

    private fun onScreenText(card: String, screen: String) {
        if (!isRunning || mainScreenOpen.value) return
        val offer = OfferParser.parse(card)
        val now = System.currentTimeMillis()
        when (stabilizer.feed(offer, now)) {
            OfferStabilizer.Event.NEW -> onNewOffer(offer, now)
            OfferStabilizer.Event.UPDATE -> onBetterReading(offer)
            OfferStabilizer.Event.NONE -> Unit
        }
        // One screen can end a ride and show the next one, so ask until nothing is left.
        for (i in 0 until 3) onRideEvent(tracker.read(screen, offer.isOfferLike, uberInFront, now) ?: break)
    }

    // ---- Automatic ride tracking ----

    private val uberInFront: Boolean get() = uberStatus.value == UberStatus.UBER_ONLINE

    private fun onRideEvent(event: TripTracker.Event<LiveOffer>) {
        val now = System.currentTimeMillis()
        val ride = event.ride
        when (event) {
            is TripTracker.Accepted -> {
                rideStartMs = now
                rideMiles = 0.0
                // The next wait starts after the ride. Completing it corrects this estimate.
                waitStartMs = now + ((ride.offer.totalMinutes ?: 0.0) * 60_000).toLong()
                idleSinceMs = waitStartMs
                live = null
                hud?.hideOffer()
                toast("Tracking this ride: ${HudText.fareAndMiles(ride.offer)}")
                save(ride) { repository.beginRide(it, now) }
            }
            is TripTracker.PickedUp -> save(ride) { repository.pickUp(it, now) }
            is TripTracker.Completed -> {
                backToWaiting(now, ride.dropoffZone)
                toast(ride.offer.fare?.let { "Added ${HudText.money(it)}" } ?: "The fare wasn't read. Add it with Manual.")
                // Without a fare there is nothing to add, so it does not count as a trip.
                save(ride) { if (ride.offer.fare != null) repository.finishRide(it, now) else repository.dropRide(it) }
            }
            is TripTracker.Canceled -> {
                backToWaiting(now, zones.zoneAt(location.last)?.key)
                toast("Ride canceled. Nothing was added.")
                save(ride) { repository.dropRide(it) }
            }
        }
    }

    private fun backToWaiting(now: Long, zone: String?) {
        waitStartMs = now
        idleSinceMs = now
        waitZone = zone
    }

    private fun save(ride: LiveOffer, change: suspend (rowId: Long) -> Unit) {
        scope.launch {
            // The offer's own insert was queued first, so its row exists by the time this runs.
            write { ride.rowId?.let { change(it) } }
            refresh()
        }
    }

    private fun resume(row: OfferEntity) {
        val offer = ParsedOffer(
            row.fare, row.pickupMiles, row.pickupMinutes, row.tripMiles, row.tripMinutes, row.pickupArea, row.dropoffArea, true,
        )
        val evaluation = evaluate(offer) ?: return
        val ride = LiveOffer(offer, evaluation, row.dropoffZone, row.timestampMs).also { it.rowId = row.id }
        rideStartMs = row.acceptedAtMs ?: row.timestampMs
        val pickedUp = row.pickedUpAtMs
        tracker.resume(ride, offer, if (pickedUp != null) TripPhase.ON_TRIP else TripPhase.TO_PICKUP, pickedUp ?: rideStartMs)
        render()
    }

    private fun rideLines(now: Long): Pair<String, String>? {
        val ride = tracker.ride ?: return null
        val step = if (tracker.phase == TripPhase.TO_PICKUP) "TO PICKUP" else "WITH RIDER"
        return "● $step · ${HudText.fareAndMiles(ride.offer)}" to
            "Tracking: ${(now - rideStartMs) / 60_000} min · ${HudText.miles(rideMiles)} driven"
    }

    private fun evaluate(offer: ParsedOffer): OfferEvaluation? {
        val hours = clock.hoursLeft(System.currentTimeMillis(), session.finishMinute)
        return engine?.evaluate(
            offer, location.last, session.anchor, session.deadhead, ZoneAndDestinationEngine.isCloserMode(hours),
        )
    }

    private fun dropoffKey(offer: ParsedOffer) =
        zones.zoneForText(offer.dropoffArea)?.key ?: AreaNames.key(offer.dropoffArea)

    private fun onNewOffer(offer: ParsedOffer, now: Long) {
        val evaluation = evaluate(offer) ?: return
        val here = location.last
        val origin = zones.zoneAt(here)?.key
        val waited = (now - waitStartMs) / 60_000.0
        val entry = LiveOffer(offer, evaluation, dropoffKey(offer), now)
        val row = OfferEntity(
            timestampMs = now, fare = offer.fare, pickupMiles = offer.pickupMiles, pickupMinutes = offer.pickupMinutes,
            tripMiles = offer.tripMiles, tripMinutes = offer.tripMinutes,
            originZone = origin, dropoffZone = entry.dropoffZone,
            idleZone = waitZone, idleMinutes = waited.takeIf { it in 0.0..MAX_WAIT_MINUTES },
            verdict = evaluation.verdict.name, source = TelemetryRepository.SOURCE_OCR,
            pickupArea = offer.pickupArea, dropoffArea = offer.dropoffArea, lat = here?.lat, lon = here?.lon,
        )
        live = entry
        tracker.offerSeen(entry, offer, now)
        hud?.showOffer(offer, evaluation, session.deadhead)
        hud?.vibrate(evaluation.haptic)
        if (now >= waitStartMs) {
            waitStartMs = now
            waitZone = origin
        }
        scope.launch {
            write {
                entry.rowId = repository.insertOffer(row)
                repository.addOnline(now, offers = 1)
                repository.learnArea(offer.pickupArea, offer.pickupMiles, here)
                repository.rememberDropoffArea(offer.dropoffArea)
            }
            refresh()
        }
    }

    private fun onBetterReading(offer: ParsedOffer) {
        val entry = live ?: return onNewOffer(offer, System.currentTimeMillis())
        val evaluation = evaluate(offer) ?: return
        val verdictChanged = evaluation.verdict != entry.evaluation.verdict
        entry.offer = offer
        entry.evaluation = evaluation
        entry.dropoffZone = dropoffKey(offer)
        tracker.offerSeen(entry, offer, System.currentTimeMillis())
        hud?.showOffer(offer, evaluation, session.deadhead)
        if (verdictChanged) hud?.vibrate(evaluation.haptic)
        scope.launch {
            write { entry.rowId?.let { repository.replaceReading(it, offer, entry.dropoffZone, evaluation.verdict) } }
            refresh()
        }
    }

    // ---- HUD actions ----

    override fun onDeadhead() {
        session.deadhead = when {
            session.deadhead < 1.25 -> 1.5
            session.deadhead < 1.75 -> 2.0
            else -> 1.0
        }
        val entry = live ?: return
        val evaluation = evaluate(entry.offer) ?: return
        entry.evaluation = evaluation
        hud?.showOffer(entry.offer, evaluation, session.deadhead)
        scope.launch {
            write { entry.rowId?.let { repository.updateVerdict(it, evaluation.verdict) } }
            refresh()
        }
    }

    /** "Done" while a ride is tracked, in case its last screen was missed. Otherwise logs the last offer at once. */
    override fun onLog() {
        val now = System.currentTimeMillis()
        tracker.ride?.let {
            tracker.stop(System.currentTimeMillis())
            return onRideEvent(TripTracker.Completed(it))
        }
        val entry = live?.takeIf { now - it.seenAtMs < LOGGABLE_MS && it.offer.fare != null }
        if (entry == null) {
            toast("No recent offer to log. Enter it by hand.")
            return onManual()
        }
        scope.launch {
            val logged = write { entry.rowId?.let { repository.accept(it, now) } }
            if (logged == null) return@launch toast("That trip is already logged.")
            // Assume the trip takes as long as the card said; the next wait starts at the drop-off.
            waitStartMs = now + ((entry.offer.totalMinutes ?: 0.0) * 60_000).toLong()
            waitZone = entry.dropoffZone
            idleSinceMs = waitStartMs
            live = null
            hud?.hideOffer()
            toast("Logged")
            refresh()
        }
    }

    override fun onUndo() {
        tracker.ride?.let {
            tracker.stop(System.currentTimeMillis())
            backToWaiting(System.currentTimeMillis(), zones.zoneAt(location.last)?.key)
            toast("Stopped tracking. Nothing was added.")
            return save(it) { id -> repository.dropRide(id) }
        }
        scope.launch {
            val now = System.currentTimeMillis()
            val undone = write { repository.undoLast(now) }
            if (undone == null) return@launch toast("Nothing to undo today.")
            waitStartMs = min(waitStartMs, now)
            idleSinceMs = min(idleSinceMs, now)
            waitZone = zones.zoneAt(location.last)?.key
            toast("Removed the last trip")
            refresh()
        }
    }

    override fun onTip(amount: Double) {
        scope.launch {
            val added = write { repository.addTip(amount, System.currentTimeMillis()) }
            toast(if (added) "Added $${amount.roundToInt()} tip" else "Log a trip first.")
            refresh()
        }
    }

    override fun readerStruggling() = ocr?.struggling == true

    override fun onResetGoal() {
        if (telemetry.earnedToday <= 0) return toast("Your goal is already at $0.")
        session.goalResetMs = System.currentTimeMillis()
        scope.launch {
            refresh()
            toast("Goal is back to $0. Your rides are still saved.")
        }
    }

    override fun onManual() = open(MainActivity.ACTION_CALCULATOR)
    override fun onEditDestination() = open(MainActivity.ACTION_DESTINATION)
    override fun onRearm() = open(MainActivity.ACTION_REARM)

    override fun onUsageAccess() {
        startActivity(Intent(Settings.ACTION_USAGE_ACCESS_SETTINGS).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
    }

    override fun onMoved(screen: String, x: Int, y: Int) = session.setHudPosition(screen, x, y)

    private fun open(action: String) = startActivity(
        Intent(this, MainActivity::class.java).setAction(action).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
    )

    private fun toast(message: String) = Toast.makeText(this, message, Toast.LENGTH_SHORT).show()

    // ---- State ----

    private suspend fun <T> write(block: suspend () -> T): T =
        withContext(NonCancellable + Dispatchers.IO) { database.withLock { block() } }

    private suspend fun refresh() {
        val config = session.config
        val fresh = withContext(Dispatchers.Default) {
            val t = repository.load(System.currentTimeMillis(), session.goalResetMs)
            t to ZoneAndDestinationEngine(t.zones, t.samples)
        }
        telemetry = fresh.first
        zones = fresh.second
        engine = CheatCodeEngine(zones, config)
        render()
    }

    private fun render() {
        val now = System.currentTimeMillis()
        val hours = clock.hoursLeft(now, session.finishMinute)
        val s = estimator.estimate(
            nowMs = now, samples = telemetry.samples, buckets = telemetry.buckets, config = session.config,
            earnedToday = telemetry.earnedToday, onlineMinutesToday = telemetry.onlineMinutesToday,
            onlineMinutesInWindow = min(45L, (now - onlineSinceMs) / 60_000).toInt(), hoursLeft = hours,
            earnedAllDay = telemetry.earnedAllDay,
        )
        val anchor = session.anchor
        val finish = session.finishMinute?.let(ShiftClock::formatTime)
        val coach = engine?.coach((now - idleSinceMs) / 60_000.0, location.last)?.text.orEmpty()
        val state = HudState(
            uber = uberStatus.value,
            capture = capture,
            demand = s,
            bestZone = zones.best?.let { "Best: ${it.zone.label} ($${it.expectedHourly.roundToInt()}/hr)" } ?: "Best: LEARNING ZONES",
            anchor = if (anchor == null && finish == null) "→ Set destination"
            else "→ ${anchor?.label ?: "Finish"} (${finish ?: "set time"})",
            coach = if (pro && ZoneAndDestinationEngine.isCloserMode(hours)) listOf("CLOSER MODE", coach).filter { it.isNotEmpty() }.joinToString(" · ")
            else coach,
            dodged = telemetry.dodgedToday,
            ride = rideLines(now),
        )
        liveHud.value = state
        hud?.render(state)
    }

    // ---- Notification ----

    private fun enterForeground(withProjection: Boolean) {
        val n = notification()
        if (Build.VERSION.SDK_INT < 29) {
            startForeground(NOTIFICATION_ID, n)
            return
        }
        val base = if (Build.VERSION.SDK_INT >= 34) ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE else 0
        val projectionType = if (withProjection) ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION else 0
        val locationType = if (pro && location.permitted) ServiceInfo.FOREGROUND_SERVICE_TYPE_LOCATION else 0
        try {
            startForeground(NOTIFICATION_ID, n, base or projectionType or locationType)
        } catch (e: SecurityException) {
            // Location can be refused when its permission was only granted "once". Carry on without it.
            startForeground(NOTIFICATION_ID, n, base or projectionType)
        }
    }

    private fun notification(): Notification {
        getSystemService(NotificationManager::class.java).createNotificationChannel(
            NotificationChannel(CHANNEL, getString(R.string.channel_name), NotificationManager.IMPORTANCE_LOW),
        )
        val openApp = PendingIntent.getActivity(
            this, 0, Intent(this, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE,
        )
        val offline = PendingIntent.getService(this, 1, stopIntent(this), PendingIntent.FLAG_IMMUTABLE)
        return Notification.Builder(this, CHANNEL)
            .setSmallIcon(R.drawable.ic_notification)
            .setContentTitle(getString(R.string.notification_title))
            .setContentText(getString(if (pro) R.string.notification_text_pro else R.string.notification_text_free))
            .setContentIntent(openApp)
            .setOngoing(true)
            .addAction(
                Notification.Action.Builder(
                    Icon.createWithResource(this, R.drawable.ic_notification), getString(R.string.go_offline), offline,
                ).build(),
            )
            .build()
    }

    companion object {
        private const val ACTION_START = "com.ubertracker.drivers.START"
        private const val ACTION_STOP = "com.ubertracker.drivers.STOP"
        private const val EXTRA_RESULT_CODE = "result_code"
        private const val EXTRA_CONSENT = "consent"
        private const val CHANNEL = "online"
        private const val NOTIFICATION_ID = 7
        private const val TICK_MS = 10_000L
        private const val RIDE_CHECK_MS = 3_000L
        private const val RIDE_READ_GAP_MS = 1_500L
        private const val TICKS_PER_MINUTE = 6
        private const val LOGGABLE_MS = 10 * 60_000L
        private const val MAX_WAIT_MINUTES = 120.0

        private val liveRunning = MutableStateFlow(false)
        private val liveStatus = MutableStateFlow<UberStatus?>(null)
        private val liveHud = MutableStateFlow<HudState?>(null)

        /** Observed by the main screen. */
        val running: StateFlow<Boolean> get() = liveRunning
        val uberStatus: StateFlow<UberStatus?> get() = liveStatus
        /** Set by the main screen while it is in front. */
        val mainScreenOpen = MutableStateFlow(false)

        /** What the HUD is showing, or null when offline. */
        val hudState: StateFlow<HudState?> get() = liveHud

        var isRunning: Boolean
            get() = liveRunning.value
            private set(value) {
                liveRunning.value = value
                if (!value) {
                    liveStatus.value = null
                    liveHud.value = null
                }
            }

        /** [consent] is the one-time result of the screen capture dialog; null means goal strip only. */
        fun startIntent(context: Context, consent: Intent?): Intent =
            Intent(context, CaptureOverlayService::class.java).setAction(ACTION_START)
                .putExtra(EXTRA_RESULT_CODE, if (consent != null) Activity.RESULT_OK else Activity.RESULT_CANCELED)
                .putExtra(EXTRA_CONSENT, consent)

        fun stopIntent(context: Context): Intent =
            Intent(context, CaptureOverlayService::class.java).setAction(ACTION_STOP)
    }
}
