package com.hacrubin.hacbox.data.db

import android.content.Context
import androidx.room.Database
import androidx.room.Room
import androidx.room.RoomDatabase

@Database(
    entities = [
        ProxyGroupEntity::class,
        ProxyProfileEntity::class,
        RoutingRuleEntity::class,
        PolicyGroupEntity::class,
    ],
    version = 1,
    exportSchema = false,
)
abstract class HacBoxDatabase : RoomDatabase() {
    abstract fun groupDao(): ProxyGroupDao
    abstract fun profileDao(): ProxyProfileDao
    abstract fun routingRuleDao(): RoutingRuleDao
    abstract fun policyGroupDao(): PolicyGroupDao

    companion object {
        fun build(context: Context): HacBoxDatabase = Room.databaseBuilder(
            context.applicationContext,
            HacBoxDatabase::class.java,
            "hacbox.db",
        )
            .fallbackToDestructiveMigration()
            .build()
    }
}
