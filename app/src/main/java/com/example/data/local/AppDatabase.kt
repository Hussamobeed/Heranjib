package com.example.data.local

import android.content.Context
import androidx.room.Database
import androidx.room.Room
import androidx.room.RoomDatabase
import com.example.data.local.entity.AppLog
import com.example.data.local.entity.BatchMeta
import com.example.data.local.entity.DailyStatistic
import com.example.data.local.entity.Settings
import com.example.data.local.entity.SmsMessage
import com.example.data.local.entity.Transaction
import com.example.data.local.entity.Voucher
import com.example.data.local.entity.VoucherCategory
import com.example.data.local.dao.AppDao

@Database(
    entities = [
        VoucherCategory::class, 
        Voucher::class, 
        Transaction::class, 
        Settings::class,
        SmsMessage::class,
        AppLog::class,
        DailyStatistic::class,
        BatchMeta::class
    ],
    version = 11,
    exportSchema = false
)
abstract class AppDatabase : RoomDatabase() {
    abstract fun appDao(): AppDao
    
    companion object {
        @Volatile
        private var INSTANCE: AppDatabase? = null

        val MIGRATION_7_8 = object : androidx.room.migration.Migration(7, 8) {
            override fun migrate(db: androidx.sqlite.db.SupportSQLiteDatabase) {
                db.execSQL("ALTER TABLE settings ADD COLUMN giftEnabled INTEGER NOT NULL DEFAULT 1")
                db.execSQL("ALTER TABLE settings ADD COLUMN giftThreshold INTEGER NOT NULL DEFAULT 10")
                db.execSQL("ALTER TABLE settings ADD COLUMN giftCategoryPreference TEXT NOT NULL DEFAULT 'MOST_BOUGHT'")
            }
        }

        val MIGRATION_8_9 = object : androidx.room.migration.Migration(8, 9) {
            override fun migrate(db: androidx.sqlite.db.SupportSQLiteDatabase) {
                db.execSQL("ALTER TABLE vouchers ADD COLUMN remoteId TEXT")
                db.execSQL("ALTER TABLE vouchers ADD COLUMN password TEXT NOT NULL DEFAULT ''")
                db.execSQL("ALTER TABLE vouchers ADD COLUMN profile TEXT NOT NULL DEFAULT ''")
                db.execSQL("ALTER TABLE vouchers ADD COLUMN syncedStatus INTEGER NOT NULL DEFAULT -1")
                db.execSQL("CREATE UNIQUE INDEX index_vouchers_remoteId ON vouchers(remoteId)")
                db.execSQL("ALTER TABLE transactions ADD COLUMN sabaSynced INTEGER NOT NULL DEFAULT 0")
                db.execSQL("ALTER TABLE app_logs ADD COLUMN sabaSynced INTEGER NOT NULL DEFAULT 0")
            }
        }

        // 3.5.0: remember which SABA batch each voucher came from so the
        // inventory snapshot can group counts by batch. Disabled vouchers
        // reuse the existing status column (4), so no status migration.
        val MIGRATION_9_10 = object : androidx.room.migration.Migration(9, 10) {
            override fun migrate(db: androidx.sqlite.db.SupportSQLiteDatabase) {
                db.execSQL("ALTER TABLE vouchers ADD COLUMN batchId TEXT")
            }
        }

        // 3.5.1: batch display metadata (name/profile/price/import date)
        // for the Settings batch-management screen. Existing batches have
        // no row until a sync backfills batchesMeta; the UI falls back to
        // category/profile and an unknown import date until then.
        val MIGRATION_10_11 = object : androidx.room.migration.Migration(10, 11) {
            override fun migrate(db: androidx.sqlite.db.SupportSQLiteDatabase) {
                db.execSQL(
                    "CREATE TABLE IF NOT EXISTS batch_meta (" +
                        "batchId TEXT NOT NULL PRIMARY KEY, name TEXT, profile TEXT, " +
                        "price INTEGER, importedAt INTEGER, quantity INTEGER)"
                )
            }
        }

        fun getDatabase(context: Context): AppDatabase {
            return INSTANCE ?: synchronized(this) {
                val instance = Room.databaseBuilder(
                    context.applicationContext,
                    AppDatabase::class.java,
                    "hotspot_voucher_db"
                )
                .addMigrations(MIGRATION_7_8, MIGRATION_8_9, MIGRATION_9_10, MIGRATION_10_11)
                .build()
                INSTANCE = instance
                instance
            }
        }
    }
}

