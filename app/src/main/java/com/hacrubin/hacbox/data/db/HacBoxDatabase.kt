package com.hacrubin.hacbox.data.db

import android.content.Context
import androidx.room.Database
import androidx.room.Room
import androidx.room.RoomDatabase
import androidx.room.migration.Migration
import androidx.sqlite.db.SupportSQLiteDatabase

@Database(
    entities = [
        ProxyGroupEntity::class,
        ProxyProfileEntity::class,
        RoutingRuleEntity::class,
        PolicyGroupEntity::class,
        AppTrafficDailyEntity::class,
        NodeTrafficDailyEntity::class,
        DomainTrafficDailyEntity::class,
        TrafficHourlyEntity::class,
        RoutingProfileEntity::class,
        CustomRuleSetEntity::class,
        SyncTxStateEntity::class,
    ],
    version = 7,
    exportSchema = false,
)
abstract class HacBoxDatabase : RoomDatabase() {
    abstract fun groupDao(): ProxyGroupDao
    abstract fun profileDao(): ProxyProfileDao
    abstract fun routingRuleDao(): RoutingRuleDao
    abstract fun policyGroupDao(): PolicyGroupDao
    abstract fun trafficStatsDao(): TrafficStatsDao
    abstract fun routingProfileDao(): RoutingProfileDao
    abstract fun customRuleSetDao(): CustomRuleSetDao
    abstract fun syncTxDao(): SyncTxDao

    companion object {
        val MIGRATION_1_2 = object : Migration(1, 2) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL(
                    """
                    CREATE TABLE IF NOT EXISTS `app_traffic_daily` (
                        `dayKey` TEXT NOT NULL,
                        `packageName` TEXT NOT NULL,
                        `proxyUp` INTEGER NOT NULL,
                        `proxyDown` INTEGER NOT NULL,
                        `directUp` INTEGER NOT NULL,
                        `directDown` INTEGER NOT NULL,
                        PRIMARY KEY(`dayKey`, `packageName`)
                    )
                    """.trimIndent(),
                )
                db.execSQL(
                    """
                    CREATE TABLE IF NOT EXISTS `traffic_hourly` (
                        `dayKey` TEXT NOT NULL,
                        `hour` INTEGER NOT NULL,
                        `proxyUp` INTEGER NOT NULL,
                        `proxyDown` INTEGER NOT NULL,
                        `directUp` INTEGER NOT NULL,
                        `directDown` INTEGER NOT NULL,
                        PRIMARY KEY(`dayKey`, `hour`)
                    )
                    """.trimIndent(),
                )
                db.execSQL(
                    """
                    CREATE TABLE IF NOT EXISTS `custom_rule_sets` (
                        `tag` TEXT NOT NULL,
                        `name` TEXT NOT NULL,
                        `sourceType` TEXT NOT NULL,
                        `format` TEXT NOT NULL,
                        `url` TEXT NOT NULL,
                        `mirrorAware` INTEGER NOT NULL,
                        `autoUpdateIntervalHours` INTEGER NOT NULL,
                        `fileSizeBytes` INTEGER NOT NULL,
                        `lastUpdatedMs` INTEGER NOT NULL,
                        `lastError` TEXT NOT NULL,
                        PRIMARY KEY(`tag`)
                    )
                    """.trimIndent(),
                )
            }
        }

        val MIGRATION_2_3 = object : Migration(2, 3) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL(
                    """
                    CREATE TABLE IF NOT EXISTS `domain_traffic_daily` (
                        `dayKey` TEXT NOT NULL,
                        `domain` TEXT NOT NULL,
                        `proxyUp` INTEGER NOT NULL,
                        `proxyDown` INTEGER NOT NULL,
                        `directUp` INTEGER NOT NULL,
                        `directDown` INTEGER NOT NULL,
                        PRIMARY KEY(`dayKey`, `domain`)
                    )
                    """.trimIndent(),
                )
                db.execSQL(
                    """
                    CREATE TABLE IF NOT EXISTS `routing_profiles` (
                        `id` TEXT NOT NULL,
                        `name` TEXT NOT NULL,
                        `defaultOutbound` TEXT NOT NULL,
                        `orderIndex` INTEGER NOT NULL,
                        `originGroupId` INTEGER NOT NULL,
                        PRIMARY KEY(`id`)
                    )
                    """.trimIndent(),
                )
                db.execSQL(
                    """
                    INSERT OR IGNORE INTO `routing_profiles` (`id`, `name`, `defaultOutbound`, `orderIndex`, `originGroupId`)
                    VALUES ('default', 'Default', 'proxy', 0, 0)
                    """.trimIndent(),
                )
                db.execSQL(
                    "ALTER TABLE `routing_rules` ADD COLUMN `profileId` TEXT NOT NULL DEFAULT 'default'",
                )
                db.execSQL(
                    "ALTER TABLE `proxy_groups` ADD COLUMN `routingProfileId` TEXT NOT NULL DEFAULT ''",
                )
            }
        }

        val MIGRATION_3_4 = object : Migration(3, 4) {
            override fun migrate(db: SupportSQLiteDatabase) {
                // Profile totals predate daily tracking and cannot be assigned to a date.
                db.execSQL(
                    """
                    CREATE TABLE IF NOT EXISTS `node_traffic_daily` (
                        `dayKey` TEXT NOT NULL,
                        `profileId` INTEGER NOT NULL,
                        `uplinkBytes` INTEGER NOT NULL,
                        `downlinkBytes` INTEGER NOT NULL,
                        PRIMARY KEY(`dayKey`, `profileId`)
                    )
                    """.trimIndent(),
                )
            }
        }

        val MIGRATION_4_5 = object : Migration(4, 5) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("ALTER TABLE `proxy_groups` ADD COLUMN `finalOutbound` TEXT NOT NULL DEFAULT ''")
            }
        }

        val MIGRATION_5_6 = object : Migration(5, 6) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL(
                    """
                    CREATE TABLE IF NOT EXISTS `sync_tx_state` (
                        `id` INTEGER NOT NULL,
                        `lastCommittedTxId` TEXT NOT NULL,
                        `committedAtMs` INTEGER NOT NULL,
                        PRIMARY KEY(`id`)
                    )
                    """.trimIndent(),
                )
            }
        }

        val MIGRATION_6_7 = object : Migration(6, 7) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("ALTER TABLE `proxy_groups` ADD COLUMN `pendingSyncRouting` INTEGER NOT NULL DEFAULT 0")
            }
        }
        fun build(context: Context): HacBoxDatabase = Room.databaseBuilder(
            context.applicationContext,
            HacBoxDatabase::class.java,
            "hacbox.db",
        )
            .addMigrations(MIGRATION_1_2, MIGRATION_2_3, MIGRATION_3_4, MIGRATION_4_5, MIGRATION_5_6, MIGRATION_6_7)
            .fallbackToDestructiveMigration()
            .build()
    }
}
