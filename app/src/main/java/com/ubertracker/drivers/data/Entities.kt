package com.ubertracker.drivers.data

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
