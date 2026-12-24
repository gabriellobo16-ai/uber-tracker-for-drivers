package com.ubertracker.drivers.data

import android.content.Context
import androidx.room.Database
import androidx.room.Room
import androidx.room.RoomDatabase

@Database(
    entities = [OfferEntity::class, ZoneEntity::class, HourBucketEntity::class],
    version = 1,
    exportSchema = true,
)
abstract class AppDatabase : RoomDatabase() {
    abstract fun offers(): OfferDao
    abstract fun zones(): ZoneDao
    abstract fun buckets(): HourBucketDao

    companion object {
        @Volatile private var instance: AppDatabase? = null

        fun get(context: Context): AppDatabase = instance ?: synchronized(this) {
            instance ?: Room.databaseBuilder(
                context.applicationContext, AppDatabase::class.java, "ubertracker.db",
            ).build().also { instance = it }
        }
    }
}
