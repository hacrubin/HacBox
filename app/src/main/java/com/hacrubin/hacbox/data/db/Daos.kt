package com.hacrubin.hacbox.data.db

import androidx.room.Dao
import androidx.room.Delete
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import androidx.room.Update
import kotlinx.coroutines.flow.Flow

@Dao
interface ProxyGroupDao {
    @Query("SELECT * FROM proxy_groups ORDER BY orderIndex ASC, id ASC")
    fun observeAll(): Flow<List<ProxyGroupEntity>>

    @Query("SELECT * FROM proxy_groups ORDER BY orderIndex ASC, id ASC")
    suspend fun getAll(): List<ProxyGroupEntity>

    @Query("SELECT * FROM proxy_groups WHERE id = :id")
    suspend fun getById(id: Long): ProxyGroupEntity?

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insert(group: ProxyGroupEntity): Long

    @Update
    suspend fun update(group: ProxyGroupEntity)

    @Delete
    suspend fun delete(group: ProxyGroupEntity)

    @Query("UPDATE proxy_groups SET orderIndex = :orderIndex WHERE id = :id")
    suspend fun updateOrder(id: Long, orderIndex: Int)

    @Query("SELECT COUNT(*) FROM proxy_groups")
    suspend fun count(): Int

    @Query("DELETE FROM proxy_groups")
    suspend fun deleteAll()
}

@Dao
interface ProxyProfileDao {
    @Query("SELECT * FROM proxy_profiles ORDER BY groupId ASC, orderIndex ASC, id ASC")
    fun observeAll(): Flow<List<ProxyProfileEntity>>

    @Query("SELECT * FROM proxy_profiles ORDER BY groupId ASC, orderIndex ASC, id ASC")
    suspend fun getAll(): List<ProxyProfileEntity>

    @Query("SELECT * FROM proxy_profiles WHERE groupId = :groupId ORDER BY orderIndex ASC, id ASC")
    fun observeByGroup(groupId: Long): Flow<List<ProxyProfileEntity>>

    @Query("SELECT * FROM proxy_profiles WHERE groupId = :groupId ORDER BY orderIndex ASC, id ASC")
    suspend fun getByGroup(groupId: Long): List<ProxyProfileEntity>

    @Query("SELECT * FROM proxy_profiles WHERE id = :id")
    suspend fun getById(id: Long): ProxyProfileEntity?

    @Query("SELECT * FROM proxy_profiles WHERE id = :id")
    fun observeById(id: Long): Flow<ProxyProfileEntity?>

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insert(profile: ProxyProfileEntity): Long

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insertAll(profiles: List<ProxyProfileEntity>): List<Long>

    @Update
    suspend fun update(profile: ProxyProfileEntity)

    @Delete
    suspend fun delete(profile: ProxyProfileEntity)

    @Query("DELETE FROM proxy_profiles WHERE groupId = :groupId")
    suspend fun deleteByGroup(groupId: Long)

    @Query("UPDATE proxy_profiles SET latencyMs = :latencyMs WHERE id = :id")
    suspend fun updateLatency(id: Long, latencyMs: Int)

    @Query("UPDATE proxy_profiles SET latencyMs = -1 WHERE groupId = :groupId")
    suspend fun clearLatencyByGroup(groupId: Long)

    @Query("DELETE FROM proxy_profiles WHERE groupId = :groupId AND latencyMs = 0")
    suspend fun deleteFailedInGroup(groupId: Long)

    @Query("UPDATE proxy_profiles SET uplinkBytes = uplinkBytes + :up, downlinkBytes = downlinkBytes + :down WHERE id = :id")
    suspend fun addTraffic(id: Long, up: Long, down: Long)
}

@Dao
interface RoutingRuleDao {
    @Query("SELECT * FROM routing_rules ORDER BY orderIndex ASC, id ASC")
    fun observeAll(): Flow<List<RoutingRuleEntity>>

    @Query("SELECT * FROM routing_rules ORDER BY orderIndex ASC, id ASC")
    suspend fun getAll(): List<RoutingRuleEntity>

    @Query("SELECT * FROM routing_rules WHERE enabled = 1 ORDER BY orderIndex ASC, id ASC")
    suspend fun getEnabled(): List<RoutingRuleEntity>

    @Query("SELECT * FROM routing_rules WHERE originGroupId = :originGroupId ORDER BY orderIndex ASC, id ASC")
    suspend fun getByOriginGroup(originGroupId: Long): List<RoutingRuleEntity>

    @Query("DELETE FROM routing_rules WHERE originGroupId = :originGroupId")
    suspend fun deleteByOriginGroup(originGroupId: Long)

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insert(rule: RoutingRuleEntity): Long

    @Update
    suspend fun update(rule: RoutingRuleEntity)

    @Delete
    suspend fun delete(rule: RoutingRuleEntity)

    @Query("UPDATE routing_rules SET enabled = :enabled WHERE id = :id")
    suspend fun setEnabled(id: Long, enabled: Boolean)

    @Query("DELETE FROM routing_rules")
    suspend fun deleteAll()

    @Query("SELECT COUNT(*) FROM routing_rules")
    suspend fun count(): Int
}

@Dao
interface PolicyGroupDao {
    @Query("SELECT * FROM policy_groups ORDER BY orderIndex ASC, id ASC")
    fun observeAll(): Flow<List<PolicyGroupEntity>>

    @Query("SELECT * FROM policy_groups ORDER BY orderIndex ASC, id ASC")
    suspend fun getAll(): List<PolicyGroupEntity>

    @Query("SELECT * FROM policy_groups WHERE id = :id")
    suspend fun getById(id: Long): PolicyGroupEntity?

    @Query("SELECT * FROM policy_groups WHERE tag = :tag LIMIT 1")
    suspend fun getByTag(tag: String): PolicyGroupEntity?

    @Query("SELECT * FROM policy_groups WHERE originGroupId = :originGroupId ORDER BY orderIndex ASC, id ASC")
    suspend fun getByOriginGroup(originGroupId: Long): List<PolicyGroupEntity>

    @Query("SELECT * FROM policy_groups WHERE tag = :tag AND originGroupId = :originGroupId LIMIT 1")
    suspend fun getByTagAndOrigin(tag: String, originGroupId: Long): PolicyGroupEntity?

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insert(group: PolicyGroupEntity): Long

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insertAll(groups: List<PolicyGroupEntity>): List<Long>

    @Update
    suspend fun update(group: PolicyGroupEntity)

    @Delete
    suspend fun delete(group: PolicyGroupEntity)

    @Query("DELETE FROM policy_groups WHERE id = :id")
    suspend fun deleteById(id: Long)

    @Query("UPDATE policy_groups SET selected = :selected WHERE tag = :tag")
    suspend fun updateSelected(tag: String, selected: String)

    @Query("UPDATE policy_groups SET selected = :selected WHERE tag = :tag AND originGroupId = :originGroupId")
    suspend fun updateSelectedForOrigin(tag: String, selected: String, originGroupId: Long)

    @Query("DELETE FROM policy_groups WHERE originGroupId = :originGroupId")
    suspend fun deleteByOriginGroup(originGroupId: Long)

    @Query("SELECT COUNT(*) FROM policy_groups WHERE originGroupId = :originGroupId")
    suspend fun countByOriginGroup(originGroupId: Long): Int

    @Query("UPDATE policy_groups SET orderIndex = :orderIndex WHERE id = :id")
    suspend fun updateOrder(id: Long, orderIndex: Int)

    @Query("DELETE FROM policy_groups")
    suspend fun deleteAll()

    @Query("SELECT COUNT(*) FROM policy_groups")
    suspend fun count(): Int
}
