package com.ubertracker.drivers.data

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import androidx.room.Update
import androidx.room.Upsert

@Dao
interface OfferDao {
    @Insert
    suspend fun insert(offer: OfferEntity): Long

    @Update
    suspend fun update(offer: OfferEntity)

    @Query("SELECT * FROM offers WHERE id = :id")
    suspend fun byId(id: Long): OfferEntity?

    @Query("SELECT * FROM offers WHERE timestampMs >= :sinceMs ORDER BY timestampMs")
    suspend fun since(sinceMs: Long): List<OfferEntity>

    @Query("SELECT * FROM offers ORDER BY timestampMs")
    suspend fun all(): List<OfferEntity>

    @Query("SELECT * FROM offers WHERE accepted = 1 AND inProgress = 0 AND COALESCE(completedAtMs, acceptedAtMs) >= :sinceMs ORDER BY COALESCE(completedAtMs, acceptedAtMs) DESC LIMIT 1")
    suspend fun lastAccepted(sinceMs: Long): OfferEntity?

    @Query("SELECT * FROM offers WHERE inProgress = 1 ORDER BY timestampMs DESC")
    suspend fun open(): List<OfferEntity>

    @Query("DELETE FROM offers WHERE id = :id")
    suspend fun delete(id: Long)
}

@Dao
interface ZoneDao {
    @Upsert
    suspend fun upsert(zone: ZoneEntity)

    @Upsert
    suspend fun upsertAll(zones: List<ZoneEntity>)

    @Query("SELECT * FROM zones WHERE `key` = :key")
    suspend fun byKey(key: String): ZoneEntity?

    @Query("SELECT * FROM zones ORDER BY custom DESC, label")
    suspend fun all(): List<ZoneEntity>
}

@Dao
interface HourBucketDao {
    @Insert(onConflict = OnConflictStrategy.IGNORE)
    suspend fun insertIfMissing(bucket: HourBucketEntity): Long

    @Query("UPDATE hour_buckets SET onlineMinutes = onlineMinutes + :minutes, offers = offers + :offers WHERE epochDay = :epochDay AND hour = :hour")
    suspend fun add(epochDay: Long, hour: Int, minutes: Int, offers: Int)

    @Query("SELECT * FROM hour_buckets WHERE epochDay >= :sinceEpochDay")
    suspend fun since(sinceEpochDay: Long): List<HourBucketEntity>
}

@Dao
interface ShiftDao {
    @Insert
    suspend fun insert(shift: ShiftEntity): Long

    @Query("UPDATE shifts SET endMs = :endMs WHERE id = :id")
    suspend fun setEnd(id: Long, endMs: Long)

    @Query("SELECT * FROM shifts ORDER BY startMs DESC LIMIT 1")
    suspend fun latest(): ShiftEntity?

    @Query("SELECT * FROM shifts ORDER BY startMs DESC")
    suspend fun all(): List<ShiftEntity>

    @Insert
    suspend fun addPoint(point: TrackPointEntity)

    @Query("SELECT * FROM track_points WHERE shiftId = :shiftId ORDER BY timeMs, id")
    suspend fun points(shiftId: Long): List<TrackPointEntity>

    @Query("DELETE FROM track_points WHERE timeMs < :beforeMs")
    suspend fun deletePointsBefore(beforeMs: Long)
}
