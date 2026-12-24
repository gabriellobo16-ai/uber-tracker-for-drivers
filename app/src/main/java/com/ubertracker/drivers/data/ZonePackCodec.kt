package com.ubertracker.drivers.data

import org.json.JSONArray
import org.json.JSONException
import org.json.JSONObject
import java.time.Instant

/** Reads and writes files the driver picks. Nothing here touches the network. */
object ZonePackCodec {
    private const val FORMAT = "uber-tracker-zone-pack"
    private const val VERSION = 1
    const val MAX_IMPORT_CHARS = 2_000_000
    private const val MAX_ZONES = 2_000

    class BadZonePackException(message: String) : Exception(message)

    fun encodeZones(zones: List<ZoneEntity>): String {
        val array = JSONArray()
        zones.filter { it.lat != null && it.lon != null }.forEach { z ->
            array.put(
                JSONObject()
                    .put("label", z.label)
                    .put("lat", z.lat)
                    .put("lon", z.lon)
                    .put("custom", z.custom)
                    .put("key", z.key)
                    .put("keywords", JSONArray(z.keywords.split(',').map { it.trim() }.filter { it.isNotEmpty() })),
            )
        }
        return JSONObject().put("format", FORMAT).put("version", VERSION).put("zones", array).toString(2)
    }

    @Throws(BadZonePackException::class)
    fun decodeZones(text: String): List<ZoneEntity> {
        if (text.length > MAX_IMPORT_CHARS) throw BadZonePackException("That file is too large to be a zone pack.")
        try {
            val root = JSONObject(text)
            if (root.optString("format") != FORMAT) throw BadZonePackException("That file is not a zone pack.")
            if (root.optInt("version") != VERSION) throw BadZonePackException("That zone pack was made by a different app version.")
            val array = root.getJSONArray("zones")
            if (array.length() > MAX_ZONES) throw BadZonePackException("That zone pack has too many zones.")
            return (0 until array.length()).map { i ->
                val o = array.getJSONObject(i)
                val label = o.getString("label").trim()
                val lat = o.getDouble("lat")
                val lon = o.getDouble("lon")
                if (label.isEmpty() || label.length > 60 || lat !in -90.0..90.0 || lon !in -180.0..180.0) {
                    throw BadZonePackException("Zone ${i + 1} in that file has an invalid name or location.")
                }
                val words = o.optJSONArray("keywords") ?: JSONArray()
                val custom = o.optBoolean("custom", true)
                ZoneEntity(
                    key = if (custom) "custom:" + label.lowercase() else o.getString("key").take(80),
                    label = label, lat = lat, lon = lon,
                    keywords = (0 until words.length()).map { words.getString(it).replace(",", " ").trim() }
                        .filter { it.isNotEmpty() }.take(50).joinToString(","),
                    custom = custom,
                )
            }.distinctBy { it.key }
        } catch (e: JSONException) {
            throw BadZonePackException("That file could not be read as a zone pack.")
        }
    }

    fun encodeCsv(offers: List<OfferEntity>): String = buildString {
        append("time_utc,source,fare,tip,pickup_miles,pickup_minutes,trip_miles,trip_minutes,origin_zone,dropoff_zone,idle_minutes,verdict,logged\r\n")
        offers.forEach { o ->
            append(
                listOf(
                    Instant.ofEpochMilli(o.timestampMs), o.source, o.fare, o.tip, o.pickupMiles, o.pickupMinutes,
                    o.tripMiles, o.tripMinutes, o.originZone, o.dropoffZone, o.idleMinutes, o.verdict, o.accepted,
                ).joinToString(",") { cell(it) },
            )
            append("\r\n")
        }
    }

    /** Quotes when needed, and stops spreadsheet apps from running screen text as a formula. */
    private fun cell(value: Any?): String {
        if (value == null) return ""
        var s = value.toString()
        if (value is String && s.isNotEmpty() && s[0] in "=+-@\t\r") s = "'$s"
        return if (s.any { it in ",\"\r\n" }) "\"" + s.replace("\"", "\"\"") + "\"" else s
    }
}
