package com.ubertracker.drivers.data

import android.content.Context
import androidx.room.Database
import androidx.room.Room
import androidx.room.RoomDatabase
import androidx.room.migration.Migration
import androidx.sqlite.db.SupportSQLiteDatabase

@Database(
    entities = [
        OfferEntity::class, ZoneEntity::class, HourBucketEntity::class, ShiftEntity::class, TrackPointEntity::class,
    ],
    version = 3,
    exportSchema = true,
)
abstract class AppDatabase : RoomDatabase() {
    abstract fun offers(): OfferDao
    abstract fun zones(): ZoneDao
    abstract fun buckets(): HourBucketDao
    abstract fun shifts(): ShiftDao

    companion object {
        /** Version 1.0.5: shifts, routes and card addresses. Everything already saved is kept. */
        private val ADD_SHIFTS = object : Migration(1, 2) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("ALTER TABLE `offers` ADD COLUMN `pickupArea` TEXT")
                db.execSQL("ALTER TABLE `offers` ADD COLUMN `dropoffArea` TEXT")
                db.execSQL("ALTER TABLE `offers` ADD COLUMN `lat` REAL")
                db.execSQL("ALTER TABLE `offers` ADD COLUMN `lon` REAL")
                db.execSQL("CREATE TABLE IF NOT EXISTS `shifts` (`id` INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL, `startMs` INTEGER NOT NULL, `endMs` INTEGER NOT NULL)")
                db.execSQL("CREATE TABLE IF NOT EXISTS `track_points` (`id` INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL, `shiftId` INTEGER NOT NULL, `timeMs` INTEGER NOT NULL, `lat` REAL NOT NULL, `lon` REAL NOT NULL, `newStretch` INTEGER NOT NULL)")
                db.execSQL("CREATE INDEX IF NOT EXISTS `index_track_points_shiftId` ON `track_points` (`shiftId`)")
            }
        }

        /** Version 1.0.6: rides that are tracked from accept to drop-off. */
        private val ADD_TRACKING = object : Migration(2, 3) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("ALTER TABLE `offers` ADD COLUMN `inProgress` INTEGER NOT NULL DEFAULT 0")
                db.execSQL("ALTER TABLE `offers` ADD COLUMN `pickedUpAtMs` INTEGER")
                db.execSQL("ALTER TABLE `offers` ADD COLUMN `completedAtMs` INTEGER")
            }
        }

        @Volatile private var instance: AppDatabase? = null

        fun get(context: Context): AppDatabase = instance ?: synchronized(this) {
            instance ?: Room.databaseBuilder(
                context.applicationContext, AppDatabase::class.java, "ubertracker.db",
            ).addMigrations(ADD_SHIFTS, ADD_TRACKING).build().also { instance = it }
        }
    }
}
