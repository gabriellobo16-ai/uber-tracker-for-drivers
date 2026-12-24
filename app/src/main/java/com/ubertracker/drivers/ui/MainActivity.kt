package com.ubertracker.drivers.ui

import android.Manifest
import android.app.AlertDialog
import android.content.Intent
import android.content.pm.PackageManager
import android.content.res.ColorStateList
import android.media.projection.MediaProjectionConfig
import android.media.projection.MediaProjectionManager
import android.graphics.Rect
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import android.text.Editable
import android.text.TextWatcher
import android.view.View
import android.widget.Button
import android.widget.EditText
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.result.contract.ActivityResultContracts
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import com.ubertracker.drivers.BuildConfig
import com.ubertracker.drivers.R
import com.ubertracker.drivers.data.SessionManager
import com.ubertracker.drivers.data.TelemetryRepository
import com.ubertracker.drivers.data.ZonePackCodec
import com.ubertracker.drivers.engine.CheatCodeEngine
import com.ubertracker.drivers.engine.DemandLevelInput
import com.ubertracker.drivers.engine.DemandPaceEstimator
import com.ubertracker.drivers.engine.DestinationAnchor
import com.ubertracker.drivers.engine.DriverConfig
import com.ubertracker.drivers.engine.DropoffTag
import com.ubertracker.drivers.engine.GeoPoint
import com.ubertracker.drivers.engine.HudText
import com.ubertracker.drivers.engine.ParsedOffer
import com.ubertracker.drivers.engine.ShiftClock
import com.ubertracker.drivers.engine.Verdict
import com.ubertracker.drivers.engine.Zone
import com.ubertracker.drivers.engine.ZoneAndDestinationEngine
import com.ubertracker.drivers.service.CaptureOverlayService
import com.ubertracker.drivers.service.ForegroundAppWatcher
import com.ubertracker.drivers.service.LocationSource
import com.ubertracker.drivers.service.UberStatus
import com.ubertracker.drivers.update.AppUpdater
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.util.Locale
import kotlin.math.roundToInt

class MainActivity : ComponentActivity() {
    private lateinit var session: SessionManager
    private lateinit var repository: TelemetryRepository
    private lateinit var location: LocationSource
    private lateinit var updater: AppUpdater

    /** What to do once a location permission answer arrives. */
    private var afterLocation: (() -> Unit)? = null

    private val askOnlinePermissions =
        registerForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) { afterRuntimePermissions() }

    private val askLocation = registerForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) {
        val next = afterLocation
        afterLocation = null
        if (location.permitted) next?.invoke() else toast("Location permission is needed for that.")
    }

    private val askCapture = registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { r ->
        val consent = r.data.takeIf { r.resultCode == RESULT_OK }
        if (consent == null) toast("Screen reading is off. Tap the banner on the strip to turn it on.")
        // With no consent the strip still starts, unless it is already showing.
        val rearming = CaptureOverlayService.isRunning
        if (consent != null || !rearming) {
            startForegroundService(CaptureOverlayService.startIntent(this, consent))
        }
        if (rearming) moveTaskToBack(true) // straight back to the driver app
    }

    private val createCsv = registerForActivityResult(ActivityResultContracts.CreateDocument("text/csv")) { uri ->
        if (uri != null) export(uri) { ZonePackCodec.encodeCsv(repository.allOffers()) }
    }
    private val createZonePack = registerForActivityResult(ActivityResultContracts.CreateDocument("application/json")) { uri ->
        if (uri != null) export(uri) { ZonePackCodec.encodeZones(repository.zones()) }
    }
    private val openZonePack = registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) import(uri)
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)
        session = SessionManager.get(this)
        repository = TelemetryRepository(this)
        location = LocationSource(this)
        updater = AppUpdater(this, lifecycleScope)
        wire()
        showSettings()
        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                launch {
                    combine(CaptureOverlayService.running, CaptureOverlayService.uberStatus) { on, uber -> on to uber }
                        .collect { (on, uber) -> showOnline(on, uber) }
                }
                // Follows the HUD while online, so both always show the same numbers.
                CaptureOverlayService.hudState.collect { showProgress() }
            }
        }
        if (savedInstanceState == null) handle(intent)
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        handle(intent)
    }

    override fun onStart() {
        super.onStart()
        CaptureOverlayService.mainScreenOpen.value = true
    }

    override fun onStop() {
        CaptureOverlayService.mainScreenOpen.value = false
        super.onStop()
    }

    override fun onResume() {
        super.onResume()
        updater.onResume()
    }

    private fun handle(intent: Intent) {
        when (intent.action) {
            ACTION_CALCULATOR -> scrollTo(R.id.section_calc)
            ACTION_DESTINATION -> scrollTo(R.id.section_anchor)
            ACTION_REARM -> if (CaptureOverlayService.isRunning) requestCapture()
        }
    }

    private fun scrollTo(id: Int) {
        val scroll = findViewById<ScrollView>(R.id.scroll)
        scroll.post {
            val target = findViewById<View>(id)
            val at = Rect(0, 0, target.width, target.height)
            scroll.offsetDescendantRectToMyCoords(target, at)
            scroll.smoothScrollTo(0, at.top - scroll.paddingTop)
        }
    }

    // ---- Online flow: only the button starts it ----

    private fun toggleOnline() {
        if (CaptureOverlayService.isRunning) {
            startService(CaptureOverlayService.stopIntent(this))
            return
        }
        if (!Settings.canDrawOverlays(this)) {
            dialog(
                "Allow the floating strip",
                "The goal strip floats above other apps. Turn on \"Display over other apps\" for this app, then come back and tap I'm Online.",
                "Open settings",
            ) { startActivity(Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION, Uri.parse("package:$packageName"))) }
            return
        }
        if (!session.disclosureAccepted) {
            dialog(
                "What the app reads while you're online",
                "• Your screen, only while your driver app is showing, to find the fare, miles, and minutes on offers. Pictures are thrown away right after reading.\n" +
                    "• Which app is in front, so reading pauses when your driver app isn't.\n" +
                    "• Your location, to learn which areas pay you best. This continues while the app is in the background.\n\n" +
                    "All of it stays on this device and stops when you tap I'm Offline. If you don't allow usage access, reading continues over any app.",
                "Agree",
            ) {
                session.disclosureAccepted = true
                askRuntimePermissions()
            }
            return
        }
        askRuntimePermissions()
    }

    private fun askRuntimePermissions() {
        val wanted = buildList {
            if (Build.VERSION.SDK_INT >= 33) add(Manifest.permission.POST_NOTIFICATIONS)
            addAll(LOCATION)
        }.filter { checkSelfPermission(it) != PackageManager.PERMISSION_GRANTED }
        if (wanted.isEmpty()) afterRuntimePermissions() else askOnlinePermissions.launch(wanted.toTypedArray())
    }

    /** A "no" to notifications or location only turns those parts off, so carry on either way. */
    private fun afterRuntimePermissions() {
        if (ForegroundAppWatcher.hasAccess(this)) return requestCapture()
        AlertDialog.Builder(this)
            .setTitle("Pause reading outside your driver app?")
            .setMessage("With Usage Access on, reading pauses whenever your driver app is not on screen.")
            .setPositiveButton("Open settings") { _, _ -> startActivity(Intent(Settings.ACTION_USAGE_ACCESS_SETTINGS)) }
            .setNegativeButton("Continue without") { _, _ -> requestCapture() }
            .show()
    }

    private fun requestCapture() {
        val manager = getSystemService(MediaProjectionManager::class.java)
        askCapture.launch(
            if (Build.VERSION.SDK_INT >= 34) manager.createScreenCaptureIntent(MediaProjectionConfig.createConfigForDefaultDisplay())
            else manager.createScreenCaptureIntent(),
        )
    }

    // ---- Screen ----

    private fun wire() {
        click(R.id.btn_online) { toggleOnline() }
        click(R.id.btn_save) { saveSettings() }
        click(R.id.btn_calibrate) { startActivity(Intent(this, CalibrationActivity::class.java)) }
        click(R.id.btn_home_here) { withLocation(::saveHome) }
        click(R.id.btn_zone_add) { addZone() }
        click(R.id.btn_export_csv) { createCsv.launch("offers.csv") }
        click(R.id.btn_export_zones) { createZonePack.launch("zone-pack.json") }
        // Some file apps label JSON as plain text or as an unknown type.
        click(R.id.btn_import_zones) { openZonePack.launch(arrayOf("application/json", "text/*", "application/octet-stream")) }
        click(R.id.btn_update) { updater.check() }
        label(R.id.version_text).text = "Version ${BuildConfig.VERSION_NAME}. The app goes online only when you tap this button."
        click(R.id.btn_calc_log) { logManual() }
        click(R.id.btn_calc_undo) {
            lifecycleScope.launch {
                val undone = withContext(Dispatchers.IO) { repository.undoLast(System.currentTimeMillis()) }
                toast(if (undone != null) "Removed the last trip" else "Nothing to undo today.")
                showProgress()
            }
        }
        val recalculate = object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) = Unit
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) = Unit
            override fun afterTextChanged(s: Editable?) = showCalculation()
        }
        listOf(R.id.calc_fare, R.id.calc_miles, R.id.calc_minutes).forEach { field(it).addTextChangedListener(recalculate) }
    }

    private fun showOnline(on: Boolean, uber: UberStatus?) {
        label(R.id.status).text = when {
            !on -> "You're offline. Nothing is running."
            uber != null -> "You're online. ${uber.label}\nThe HUD appears when you leave this screen."
            else -> "You're online. The HUD appears when you leave this screen."
        }
        findViewById<Button>(R.id.btn_online).apply {
            setText(if (on) R.string.go_offline else R.string.go_online)
            backgroundTintList = ColorStateList.valueOf(getColor(if (on) R.color.neon_red else R.color.neon_green))
        }
    }

    private fun showProgress() {
        lifecycleScope.launch {
            val now = System.currentTimeMillis()
            val config = session.config
            val t = withContext(Dispatchers.IO) { repository.load(now) }
            val live = CaptureOverlayService.hudState.value
            val demand = live?.demand ?: DemandPaceEstimator().estimate(
                nowMs = now, samples = t.samples, buckets = t.buckets, config = config, earnedToday = t.earnedToday,
                onlineMinutesToday = t.onlineMinutesToday, onlineMinutesInWindow = 0,
                hoursLeft = ShiftClock().hoursLeft(now, session.finishMinute),
            )
            label(R.id.goal_amount).text = String.format(Locale.US, "$%.0f / $%.0f", t.earnedToday, config.dailyGoal)
            findViewById<LiquidTankView>(R.id.goal_tank).setPercent((t.earnedToday / config.dailyGoal * 100).toFloat())
            label(R.id.progress_text).text =
                "${if (t.tripsToday == 1) "1 trip" else "${t.tripsToday} trips"} logged · ${t.dodgedToday} bad ${if (t.dodgedToday == 1) "offer" else "offers"} dodged"
            label(R.id.pace_text).text = HudText.pace(demand)
            label(R.id.forecast_text).text = HudText.forecast(demand)

            label(R.id.coach_text).text = when {
                live == null -> "Offline"
                live.coach.isEmpty() -> "Watching"
                else -> live.coach
            }
            label(R.id.coach_detail).text =
                if (live == null) "Go online to get advice on where to wait." else "Advice starts after 5 minutes without a trip."
            showZones(t.zones, ZoneAndDestinationEngine(t.zones, t.samples), config)
        }
    }

    private fun showZones(zones: List<Zone>, stats: ZoneAndDestinationEngine, config: DriverConfig) {
        val engine = CheatCodeEngine(stats, config)
        val tagged = zones.groupBy { engine.dropoffTag(it) }
        fun names(tag: DropoffTag) = tagged[tag].orEmpty().take(6).joinToString(", ") { z ->
            "${z.label} (${stats.averageWait(z.key)!!.roundToInt()} min wait)"
        }
        val lines = listOf("Dead drops" to DropoffTag.DEAD, "Safe drops" to DropoffTag.HIGH, "Average" to DropoffTag.MED)
            .filter { (_, tag) -> tag in tagged }.map { (title, tag) -> "$title: ${names(tag)}" }
        label(R.id.trap_text).text =
            if (lines.isEmpty()) "Learning. An area is rated after ${ZoneAndDestinationEngine.MIN_WAITS} of your own waits there."
            else lines.joinToString("\n")
        label(R.id.zone_stats).text =
            if (stats.scores.isEmpty()) "Learning. A zone is ranked after ${ZoneAndDestinationEngine.MIN_OFFERS} offers and ${ZoneAndDestinationEngine.MIN_WAITS} waits there."
            else stats.scores.take(6).joinToString("\n") {
                "${it.zone.label}: $${it.expectedHourly.roundToInt()}/hr · ${it.averageWaitMinutes.roundToInt()} min wait · ${it.offers} offers"
            }
        label(R.id.zone_list).text =
            if (zones.isEmpty()) "No zones yet." else "Your zones: " + zones.take(12).joinToString(", ") { it.label }
    }

    // ---- Calculator ----

    private fun manualOffer(): ParsedOffer? {
        val fare = number(R.id.calc_fare) ?: return null
        val miles = number(R.id.calc_miles) ?: return null
        val minutes = number(R.id.calc_minutes)?.takeIf { it > 0 } ?: return null
        return ParsedOffer(fare, 0.0, 0.0, miles, minutes, null, null, true)
    }

    private fun showCalculation() {
        val out = label(R.id.calc_result)
        val offer = manualOffer()
        if (offer == null) {
            out.text = "Enter all three to see $/hr and $/mi."
            out.setTextColor(getColor(R.color.text_primary))
            return
        }
        val e = CheatCodeEngine(ZoneAndDestinationEngine(emptyList(), emptyList()), session.config)
            .evaluate(offer, DemandLevelInput.UNKNOWN, null, null)
        out.text = "${if (e.verdict == Verdict.ACCEPT) "YES" else "NO"} · ${HudText.numbers(e)}\n${HudText.detail(e)}"
        out.setTextColor(getColor(if (e.verdict == Verdict.ACCEPT) R.color.neon_green else R.color.text_primary))
    }

    private fun logManual() {
        val o = manualOffer() ?: return toast("Enter the fare, miles, and minutes first.")
        lifecycleScope.launch {
            withContext(Dispatchers.IO) {
                repository.logManualTrip(o.fare!!, o.totalMiles!!, o.totalMinutes!!, System.currentTimeMillis())
            }
            listOf(R.id.calc_fare, R.id.calc_miles, R.id.calc_minutes).forEach { field(it).text.clear() }
            toast("Trip logged")
            showProgress()
        }
    }

    // ---- Settings ----

    private fun showSettings() {
        fun plain(v: Double) = if (v % 1.0 == 0.0) v.toLong().toString() else v.toString()
        val c = session.config
        field(R.id.set_goal).setText(plain(c.dailyGoal))
        field(R.id.set_hourly).setText(plain(c.minHourly))
        field(R.id.set_per_mile).setText(plain(c.minPerMile))
        field(R.id.set_cost).setText(plain(c.costPerMile))
        field(R.id.set_finish).setText(session.finishMinute?.let(ShiftClock::formatTime).orEmpty())
        field(R.id.set_home).setText(session.anchor?.label.orEmpty())
        field(R.id.set_packages).setText(session.driverPackages.joinToString(", "))
        showHome()
    }

    private fun showHome() {
        label(R.id.home_status).text =
            if (session.anchor?.location != null) "Destination location saved." else "No destination location saved."
    }

    private fun saveSettings() {
        val goal = number(R.id.set_goal)
        val hourly = number(R.id.set_hourly)
        val mile = number(R.id.set_per_mile)
        val cost = number(R.id.set_cost)
        if (goal == null || goal <= 0 || hourly == null || mile == null || cost == null) {
            return toast("Fill in the goal, both minimums, and the vehicle cost.")
        }
        val finishText = field(R.id.set_finish).text.toString()
        val finish = ShiftClock.parseTime(finishText)
        if (finishText.isNotBlank() && finish == null) return toast("Write the finish time like 22:30.")
        session.config = DriverConfig(goal, hourly, mile, cost)
        session.finishMinute = finish
        val home = field(R.id.set_home).text.toString().trim()
        session.anchor = if (home.isEmpty()) null else DestinationAnchor(home, session.anchor?.location)
        session.driverPackages = field(R.id.set_packages).text.split(',').map { it.trim() }.filter { it.isNotEmpty() }.toSet()
        showSettings()
        showCalculation()
        showProgress()
        toast("Saved")
    }

    private fun saveHome(here: GeoPoint) {
        val name = field(R.id.set_home).text.toString().trim().ifEmpty { "Home" }
        session.anchor = DestinationAnchor(name, here)
        field(R.id.set_home).setText(name)
        showHome()
        toast("Destination saved")
    }

    // ---- Zones and files ----

    private fun addZone() {
        val name = field(R.id.zone_name).text.toString().trim()
        if (name.isEmpty()) return toast("Give the zone a name first.")
        val words = field(R.id.zone_keywords).text.split(',').map { it.trim() }.filter { it.isNotEmpty() }
        withLocation { here ->
            lifecycleScope.launch {
                withContext(Dispatchers.IO) { repository.addCustomZone(name, words, here) }
                field(R.id.zone_name).text.clear()
                field(R.id.zone_keywords).text.clear()
                toast("Zone added")
                showProgress()
            }
        }
    }

    private fun export(uri: Uri, content: suspend () -> String) {
        lifecycleScope.launch {
            val ok = withContext(Dispatchers.IO) {
                runCatching {
                    val bytes = content().toByteArray()
                    contentResolver.openOutputStream(uri, "wt")!!.use { it.write(bytes) }
                }.isSuccess
            }
            toast(if (ok) "Exported" else "The file could not be written.")
        }
    }

    private fun import(uri: Uri) {
        lifecycleScope.launch {
            val message = withContext(Dispatchers.IO) {
                try {
                    val text = contentResolver.openInputStream(uri)!!.bufferedReader().use { r ->
                        val buffer = CharArray(8192)
                        val out = StringBuilder()
                        while (out.length <= ZonePackCodec.MAX_IMPORT_CHARS) {
                            val n = r.read(buffer)
                            if (n < 0) break
                            out.append(buffer, 0, n)
                        }
                        out.toString()
                    }
                    "Added ${repository.importZones(ZonePackCodec.decodeZones(text))} zones"
                } catch (e: ZonePackCodec.BadZonePackException) {
                    e.message!!
                } catch (e: Exception) {
                    "That file could not be opened."
                }
            }
            toast(message)
            showProgress()
        }
    }

    // ---- Helpers ----

    private fun withLocation(action: (GeoPoint) -> Unit) {
        val run: () -> Unit = {
            lifecycleScope.launch {
                toast("Finding your location…")
                val here = location.current()
                if (here != null) action(here) else toast("Your location could not be found. Check that location is on.")
            }
        }
        if (location.permitted) run() else {
            afterLocation = run
            askLocation.launch(LOCATION.toTypedArray())
        }
    }

    private fun dialog(title: String, message: String, positive: String, onPositive: () -> Unit) {
        AlertDialog.Builder(this).setTitle(title).setMessage(message)
            .setPositiveButton(positive) { _, _ -> onPositive() }
            .setNegativeButton("Not now", null).show()
    }

    private fun click(id: Int, action: () -> Unit) = findViewById<View>(id).setOnClickListener { action() }
    private fun field(id: Int): EditText = findViewById(id)
    private fun label(id: Int): TextView = findViewById(id)
    private fun number(id: Int): Double? =
        field(id).text.toString().replace(',', '.').toDoubleOrNull()?.takeIf { it.isFinite() && it >= 0 }
    private fun toast(message: String) = Toast.makeText(this, message, Toast.LENGTH_LONG).show()

    companion object {
        const val ACTION_CALCULATOR = "com.ubertracker.drivers.CALCULATOR"
        const val ACTION_DESTINATION = "com.ubertracker.drivers.DESTINATION"
        const val ACTION_REARM = "com.ubertracker.drivers.REARM"
        private val LOCATION = listOf(Manifest.permission.ACCESS_COARSE_LOCATION, Manifest.permission.ACCESS_FINE_LOCATION)
    }
}
