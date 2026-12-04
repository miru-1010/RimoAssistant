package com.kylon.assistant.data.local

import androidx.room.Dao
import androidx.room.Delete
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import androidx.room.Transaction
import androidx.room.Update
import com.kylon.assistant.data.local.entity.MemoryEntity
import com.kylon.assistant.data.local.entity.PlaceEntity
import com.kylon.assistant.data.local.entity.RoutineEntity
import kotlinx.coroutines.flow.Flow

@Dao
abstract class KylonDao {

    // ───────── Place ─────────

    @Insert(onConflict = OnConflictStrategy.ABORT)
    abstract suspend fun insertPlace(place: PlaceEntity): Long

    @Update
    abstract suspend fun updatePlace(place: PlaceEntity)

    @Delete
    abstract suspend fun deletePlace(place: PlaceEntity)

    @Query("SELECT * FROM places WHERE id = :id")
    abstract suspend fun getPlaceById(id: Long): PlaceEntity?

    @Query("SELECT * FROM places ORDER BY name ASC")
    abstract fun observePlaces(): Flow<List<PlaceEntity>>

    @Query("SELECT * FROM places WHERE is_favorite_route_target = 1 ORDER BY name ASC")
    abstract fun observeFavoriteRouteTargets(): Flow<List<PlaceEntity>>

    /** 이름 완전 일치 */
    @Query("SELECT * FROM places WHERE name = :name LIMIT 1")
    abstract suspend fun findPlaceByExactName(name: String): PlaceEntity?

    /** 별칭 완전 일치 (JSON 배열 내 "별칭" 토큰 매칭) */
    @Query(
        """
        SELECT * FROM places
        WHERE aliases LIKE '%"' || :alias || '"%'
        ORDER BY is_favorite_route_target DESC, name ASC
        """
    )
    abstract suspend fun findPlacesByExactAlias(alias: String): List<PlaceEntity>

    /** 이름·별칭·주소 부분 검색 */
    @Query(
        """
        SELECT * FROM places
        WHERE name LIKE '%' || :query || '%'
           OR aliases LIKE '%' || :query || '%'
           OR address LIKE '%' || :query || '%'
        ORDER BY
            CASE
                WHEN name = :query THEN 0
                WHEN aliases LIKE '%"' || :query || '"%' THEN 1
                ELSE 2
            END,
            is_favorite_route_target DESC,
            name ASC
        """
    )
    abstract suspend fun searchPlaces(query: String): List<PlaceEntity>

    // ───────── Routine ─────────

    @Insert(onConflict = OnConflictStrategy.ABORT)
    abstract suspend fun insertRoutine(routine: RoutineEntity): Long

    @Update
    abstract suspend fun updateRoutine(routine: RoutineEntity)

    @Delete
    abstract suspend fun deleteRoutine(routine: RoutineEntity)

    @Query("SELECT * FROM routines WHERE id = :id")
    abstract suspend fun getRoutineById(id: Long): RoutineEntity?

    @Query("SELECT * FROM routines ORDER BY time_string ASC")
    abstract fun observeRoutines(): Flow<List<RoutineEntity>>

    @Query("SELECT * FROM routines ORDER BY time_string ASC")
    abstract suspend fun getAllRoutines(): List<RoutineEntity>

    @Query("SELECT * FROM routines WHERE place_id = :placeId ORDER BY time_string ASC")
    abstract suspend fun getRoutinesByPlaceId(placeId: Long): List<RoutineEntity>

    @Query("SELECT * FROM routines WHERE title LIKE '%' || :query || '%' ORDER BY time_string ASC")
    abstract suspend fun searchRoutines(query: String): List<RoutineEntity>

    /** 1회성 건너뛰기 날짜 추가 ("이번 주만 쉬어") */
    @Transaction
    open suspend fun addSkippedDate(routineId: Long, date: String) {
        val routine = getRoutineById(routineId) ?: return
        if (date in routine.skippedDates) return
        updateRoutine(routine.copy(skippedDates = routine.skippedDates + date))
    }

    /** 건너뛰기 날짜 제거 */
    @Transaction
    open suspend fun removeSkippedDate(routineId: Long, date: String) {
        val routine = getRoutineById(routineId) ?: return
        if (date !in routine.skippedDates) return
        updateRoutine(routine.copy(skippedDates = routine.skippedDates - date))
    }

    // ───────── Memory ─────────

    /** key 중복 시 덮어쓰기 */
    @Insert(onConflict = OnConflictStrategy.REPLACE)
    abstract suspend fun upsertMemory(memory: MemoryEntity): Long

    @Query("SELECT * FROM memories WHERE `key` = :key LIMIT 1")
    abstract suspend fun getMemoryByKey(key: String): MemoryEntity?

    @Query("SELECT * FROM memories ORDER BY updated_at DESC")
    abstract fun observeMemories(): Flow<List<MemoryEntity>>

    @Query("SELECT * FROM memories ORDER BY updated_at DESC")
    abstract suspend fun getAllMemories(): List<MemoryEntity>

    @Query(
        """
        SELECT * FROM memories
        WHERE `key` LIKE '%' || :query || '%' OR value LIKE '%' || :query || '%'
        ORDER BY updated_at DESC
        """
    )
    abstract suspend fun searchMemories(query: String): List<MemoryEntity>

    @Query("DELETE FROM memories WHERE `key` = :key")
    abstract suspend fun deleteMemoryByKey(key: String)

    @Query("DELETE FROM memories WHERE id = :id")
    abstract suspend fun deleteMemoryById(id: Long)
}