package com.jayathu.automata.data.db

import androidx.room.Dao
import androidx.room.Delete
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import androidx.room.Update
import com.jayathu.automata.data.model.TaskConfig
import kotlinx.coroutines.flow.Flow

@Dao
interface TaskConfigDao {
    // Primary order is sortOrder ASC; id DESC is a deterministic tiebreaker
    // for ties (which shouldn't happen post-migration but keeps order stable
    // if the user creates several tasks before the first reorder).
    @Query("SELECT * FROM task_configs ORDER BY sortOrder ASC, id DESC")
    fun getAll(): Flow<List<TaskConfig>>

    @Query("SELECT * FROM task_configs WHERE id = :id")
    suspend fun getById(id: Long): TaskConfig?

    @Query("SELECT MIN(sortOrder) FROM task_configs")
    suspend fun getMinSortOrder(): Int?

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insert(config: TaskConfig): Long

    @Update
    suspend fun update(config: TaskConfig)

    @Update
    suspend fun updateAll(configs: List<TaskConfig>)

    @Delete
    suspend fun delete(config: TaskConfig)
}
