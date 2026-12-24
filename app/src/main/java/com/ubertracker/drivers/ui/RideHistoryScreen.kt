package com.ubertracker.drivers.ui

import android.content.res.ColorStateList
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.BaseAdapter
import android.widget.ListView
import android.widget.TextView
import com.ubertracker.drivers.R
import com.ubertracker.drivers.data.TelemetryRepository
import com.ubertracker.drivers.data.TelemetryRepository.Companion.toZone
import com.ubertracker.drivers.engine.HistoryText
import com.ubertracker.drivers.engine.RideRecord
import com.ubertracker.drivers.engine.Shift
import com.ubertracker.drivers.engine.ShiftRoute
import com.ubertracker.drivers.engine.ZoneAndDestinationEngine
import com.ubertracker.drivers.service.CaptureOverlayService
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.util.Locale

/** The Ride History tab: one shift at a time, with its route on top and every offer below. */
class RideHistoryScreen(
    private val root: View,
    private val repository: TelemetryRepository,
    private val scope: CoroutineScope,
) {
    private enum class Filter { ALL, ACCEPTED, DECLINED }

    private val map: RouteMapView = root.findViewById(R.id.history_map)
    private val list: ListView = root.findViewById(R.id.history_list)
    private val rows = Rows()

    private var shifts: List<Shift> = emptyList()
    /** Start time of the shift on screen, kept when the phone folds or rotates. Null follows the newest one. */
    var shownStart: Long? = null
    private var chosenId: Long? = null
    private var filter = Filter.ALL
    private var route = ShiftRoute(emptyList(), emptyList(), emptyMap(), 0.0)
    private var zones = ZoneAndDestinationEngine(emptyList(), emptyList())
    private var loading: Job? = null

    init {
        list.adapter = rows
        list.emptyView = root.findViewById(R.id.history_empty)
        list.setOnItemClickListener { _, _, position, _ -> choose(rows.rides[position]) }
        root.findViewById<View>(R.id.history_older).setOnClickListener { step(1) }
        root.findViewById<View>(R.id.history_newer).setOnClickListener { step(-1) }
        mapOf(R.id.filter_all to Filter.ALL, R.id.filter_accepted to Filter.ACCEPTED, R.id.filter_declined to Filter.DECLINED)
            .forEach { (id, f) ->
                root.findViewById<View>(id).setOnClickListener {
                    filter = f
                    showList()
                    if (chosenId != null && rows.rides.none { it.id == chosenId }) clearChoice()
                }
            }
    }

    private val index: Int get() = shifts.indexOfFirst { it.startMs == shownStart }.coerceAtLeast(0)
    private val shift: Shift? get() = shifts.getOrNull(index)

    /** Reads everything again. While online this runs every few seconds, so it keeps the driver's view. */
    fun refresh() {
        if (loading?.isActive == true) return
        load(keepView = true)
    }

    private fun load(keepView: Boolean) {
        loading?.cancel()
        loading = scope.launch {
            val before = shift?.startMs
            withContext(Dispatchers.IO) {
                val s = repository.shiftHistory()
                Pair(s, repository.zones().map { it.toZone() })
            }.let { (s, z) ->
                shifts = s
                zones = ZoneAndDestinationEngine(z, emptyList())
            }
            val current = shift
            route = if (current == null) ShiftRoute(emptyList(), emptyList(), emptyMap(), 0.0)
            else withContext(Dispatchers.IO) { repository.route(current) }
            val same = keepView && before == current?.startMs
            if (!same) chosenId = null
            map.setRoute(route, keepView = same)
            showHeader()
            showList()
        }
    }

    private fun step(by: Int) {
        val next = shifts.getOrNull(index + by) ?: return
        shownStart = if (index + by == 0) null else next.startMs
        chosenId = null
        map.choose(null, null, animate = false)
        load(keepView = false)
    }

    private fun choose(ride: RideRecord) {
        val again = chosenId == ride.id
        chosenId = if (again) null else ride.id
        val picked = if (again) null else ride
        map.choose(picked, picked?.let { zones.zoneForText(it.dropoff)?.center }, animate = true)
        rows.notifyDataSetChanged()
        showNote()
    }

    private fun clearChoice() {
        chosenId = null
        map.choose(null, null, animate = true)
        showNote()
    }

    // ---- Content ----

    private fun text(id: Int): TextView = root.findViewById(id)

    private fun showHeader() {
        val s = shift
        text(R.id.history_date).text = if (s == null) "Ride History" else HistoryText.date(s.startMs)
        val live = s?.id != null && index == 0 && CaptureOverlayService.isRunning
        text(R.id.history_hours).text = when {
            s == null -> "Your shifts will show up here."
            live -> "${HistoryText.time(s.startMs)} – now"
            else -> "${HistoryText.time(s.startMs)} – ${HistoryText.time(s.endMs)}"
        }
        text(R.id.history_miles).text = if (route.legs.isEmpty()) "No miles recorded" else String.format(Locale.US, "%.1f mi driven", route.miles)
        enable(R.id.history_older, index < shifts.lastIndex)
        enable(R.id.history_newer, index > 0)
        showNote()
    }

    private fun enable(id: Int, on: Boolean) = root.findViewById<View>(id).run {
        isEnabled = on
        alpha = if (on) 1f else 0.3f
    }

    /** A line over the map when there is something the picture alone does not explain. */
    private fun showNote() {
        val ride = shift?.rides?.firstOrNull { it.id == chosenId }
        val note = when {
            shift == null -> "Go online to record your first shift."
            ride == null && route.legs.isEmpty() -> "No route was recorded for this shift."
            ride == null -> null
            ride.id in route.stops -> null
            ride.seenAt == null -> "This ride was saved without a location."
            ride.accepted -> "No route was recorded for this ride."
            else -> "Not driven. This is where you were when it came in."
        }
        text(R.id.history_note).run {
            text = note
            visibility = if (note == null) View.GONE else View.VISIBLE
        }
    }

    private fun showList() {
        val all = shift?.rides.orEmpty()
        val accepted = all.filter { it.accepted }
        val declined = all.filterNot { it.accepted }
        chip(R.id.filter_all, "All (${all.size})", filter == Filter.ALL)
        chip(R.id.filter_accepted, "Accepted (${accepted.size})", filter == Filter.ACCEPTED)
        chip(R.id.filter_declined, "Declined (${declined.size})", filter == Filter.DECLINED)
        rows.rides = when (filter) {
            Filter.ALL -> all
            Filter.ACCEPTED -> accepted
            Filter.DECLINED -> declined
        }
        text(R.id.history_empty).text = when {
            shift == null -> "Every offer the app reads while you're online is listed here."
            all.isEmpty() -> "No offers in this shift yet."
            filter == Filter.ACCEPTED -> "No accepted rides. Rides you take are tracked automatically."
            else -> "No declined rides."
        }
        rows.notifyDataSetChanged()
    }

    private fun chip(id: Int, label: String, on: Boolean) = text(id).run {
        text = label
        isSelected = on
        setTextColor(context.getColor(if (on) R.color.ink else R.color.text_primary))
        backgroundTintList = ColorStateList.valueOf(context.getColor(if (on) R.color.art_cyan else R.color.chip))
    }

    private inner class Rows : BaseAdapter() {
        var rides: List<RideRecord> = emptyList()
        override fun getCount() = rides.size
        override fun getItem(position: Int) = rides[position]
        override fun getItemId(position: Int) = rides[position].id
        override fun hasStableIds() = true

        override fun getView(position: Int, reuse: View?, parent: ViewGroup): View {
            val v = reuse ?: LayoutInflater.from(parent.context).inflate(R.layout.item_ride, parent, false)
            val ride = rides[position]
            fun line(id: Int): TextView = v.findViewById(id)
            val color = v.context.getColor(
                if (ride.inProgress) R.color.art_cyan else if (ride.accepted) R.color.neon_green else R.color.neon_red,
            )
            line(R.id.ride_status).run {
                text = if (ride.inProgress) "IN PROGRESS" else if (ride.accepted) "ACCEPTED" else "DECLINED"
                setTextColor(color)
                backgroundTintList = ColorStateList.valueOf(color and 0x00FFFFFF or (0x2E shl 24))
            }
            line(R.id.ride_time).text = HistoryText.rideTime(ride.timeMs)
            val byHand = ride.manual && ride.pickup == null
            line(R.id.ride_pickup).text = ride.pickup ?: if (byHand) "Logged by hand" else "Pickup not read"
            line(R.id.ride_dropoff).run {
                text = ride.dropoff ?: "Drop-off not read"
                visibility = if (byHand) View.GONE else View.VISIBLE
            }
            line(R.id.ride_fare).text = HistoryText.fare(ride)
            line(R.id.ride_miles).text = listOfNotNull(HistoryText.tip(ride), HistoryText.tripMiles(ride)).joinToString("\n")
            v.findViewById<View>(R.id.ride_card).isActivated = ride.id == chosenId
            return v
        }
    }
}
