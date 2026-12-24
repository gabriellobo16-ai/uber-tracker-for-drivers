package com.ubertracker.drivers.data

import androidx.room.ColumnInfo
import androidx.room.Entity
import androidx.room.Index
import androidx.room.PrimaryKey

@Entity(tableName = "offers", indices = [Index("timestampMs")])
data class OfferEntity(
    @PrimaryKey(autoGenerate = true) val id: Long = 0,
    val timestampMs: Long,
    val fare: Double?,
    val pickupMiles: Double?,
    val pickupMinutes: Double?,
    val tripMiles: Double?,
    val tripMinutes: Double?,
    val originZone: String?,
    val dropoffZone: String?,
    val idleZone: String?,
    val idleMinutes: Double?,
    /** Name of an engine Verdict. */
    val verdict: String,
    val accepted: Boolean = false,
    val acceptedAtMs: Long? = null,
    val tip: Double = 0.0,
    /** "OCR" or "MANUAL". */
    val source: String,
    /** Addresses as printed on the card. */
    val pickupArea: String? = null,
    val dropoffArea: String? = null,
    /** Where the driver was when the offer came in. */
    val lat: Double? = null,
    val lon: Double? = null,
    /** Accepted but not finished. Its fare is not counted yet. */
    @ColumnInfo(defaultValue = "0") val inProgress: Boolean = false,
    /** Set by automatic tracking only, so they are real times and not estimates. */
    val pickedUpAtMs: Long? = null,
    val completedAtMs: Long? = null,
)

@Entity(tableName = "shifts")
data class ShiftEntity(
    @PrimaryKey(autoGenerate = true) val id: Long = 0,
    val startMs: Long,
    /** Moved forward every minute while online, so a killed app still leaves a sensible end time. */
    val endMs: Long,
)

@Entity(tableName = "track_points", indices = [Index("shiftId")])
data class TrackPointEntity(
    @PrimaryKey(autoGenerate = true) val id: Long = 0,
    val shiftId: Long,
    val timeMs: Long,
    val lat: Double,
    val lon: Double,
    /** First position after going online, so time spent offline is not counted as driving. */
    val newStretch: Boolean,
)

@Entity(tableName = "zones")
data class ZoneEntity(
    @PrimaryKey val key: String,
    val label: String,
    val lat: Double?,
    val lon: Double?,
    /** Comma-separated words the driver chose; empty for learned zones. */
    val keywords: String = "",
    val custom: Boolean = false,
    val samples: Int = 0,
)

@Entity(tableName = "hour_buckets", primaryKeys = ["epochDay", "hour"])
data class HourBucketEntity(
    val epochDay: Long,
    val hour: Int,
    val dayOfWeek: Int,
    val onlineMinutes: Int = 0,
    val offers: Int = 0,
)
