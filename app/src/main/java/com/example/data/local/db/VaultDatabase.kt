package com.example.data.local.db

import android.content.Context
import androidx.room.Database
import androidx.room.Room
import androidx.room.RoomDatabase
import androidx.room.migration.Migration
import androidx.sqlite.db.SupportSQLiteDatabase
import com.example.data.local.dao.VaultMediaDao
import com.example.data.local.entity.VaultMediaEntity

@Database(
    entities = [VaultMediaEntity::class],
    version = 3,
    exportSchema = false
)
abstract class VaultDatabase : RoomDatabase() {
    abstract fun vaultMediaDao(): VaultMediaDao

    companion object {
        private const val DB_NAME = "obsidian_vault.db"

        val MIGRATION_1_2 = object : Migration(1, 2) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL(
                    "ALTER TABLE vault_media ADD COLUMN encryption_algo TEXT NOT NULL DEFAULT 'AES-256-GCM'"
                )
                db.execSQL(
                    "ALTER TABLE vault_media ADD COLUMN key_alias TEXT NOT NULL DEFAULT 'obsidian_vault_master_key_v1'"
                )
                db.execSQL(
                    "ALTER TABLE vault_media ADD COLUMN chunk_size_bytes INTEGER NOT NULL DEFAULT 262144"
                )
                db.execSQL(
                    "ALTER TABLE vault_media ADD COLUMN integrity_sha256 TEXT NOT NULL DEFAULT ''"
                )
                db.execSQL(
                    "ALTER TABLE vault_media ADD COLUMN is_verified INTEGER NOT NULL DEFAULT 0"
                )
                db.execSQL(
                    "ALTER TABLE vault_media ADD COLUMN original_deleted INTEGER NOT NULL DEFAULT 0"
                )
                db.execSQL(
                    "ALTER TABLE vault_media ADD COLUMN import_status TEXT NOT NULL DEFAULT 'COMPLETED'"
                )
                db.execSQL(
                    "CREATE INDEX IF NOT EXISTS index_vault_media_is_verified ON vault_media(is_verified)"
                )
            }
        }

        val MIGRATION_2_3 = object : Migration(2, 3) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL(
                    "ALTER TABLE vault_media ADD COLUMN original_relative_path TEXT NOT NULL DEFAULT ''"
                )
                db.execSQL(
                    "ALTER TABLE vault_media ADD COLUMN original_volume_name TEXT NOT NULL DEFAULT ''"
                )
            }
        }

        @Volatile
        private var INSTANCE: VaultDatabase? = null

        fun getInstance(context: Context): VaultDatabase {
            return INSTANCE ?: synchronized(this) {
                INSTANCE ?: Room.databaseBuilder(
                    context.applicationContext,
                    VaultDatabase::class.java,
                    DB_NAME
                )
                    .addMigrations(MIGRATION_1_2, MIGRATION_2_3)
                    .build()
                    .also { INSTANCE = it }
            }
        }
    }
}
