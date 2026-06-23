package com.jayathu.automata.data.repository

import com.jayathu.automata.data.db.AutomataDatabase
import com.jayathu.automata.data.model.SavedLocation
import com.jayathu.automata.data.model.TaskConfig
import kotlinx.coroutines.flow.Flow

class AutomataRepository(private val database: AutomataDatabase) {

    // Task Configs
    fun getAllTaskConfigs(): Flow<List<TaskConfig>> = database.taskConfigDao().getAll()

    suspend fun getTaskConfig(id: Long): TaskConfig? = database.taskConfigDao().getById(id)

    suspend fun saveTaskConfig(config: TaskConfig): Long {
        // Place the new task at the top by giving it a sortOrder one less than
        // the current minimum. This avoids re-writing every existing row on insert.
        val minOrder = database.taskConfigDao().getMinSortOrder() ?: 0
        return database.taskConfigDao().insert(config.copy(sortOrder = minOrder - 1))
    }

    suspend fun updateTaskConfig(config: TaskConfig) = database.taskConfigDao().update(config)

    suspend fun deleteTaskConfig(config: TaskConfig) = database.taskConfigDao().delete(config)

    /**
     * Persists the supplied list as the new ordering — index 0 is the top.
     * Renumbers sortOrder to a contiguous 0..N-1 range so the in-memory order
     * matches the on-disk order exactly.
     */
    suspend fun reorderTaskConfigs(orderedTop: List<TaskConfig>) {
        val renumbered = orderedTop.mapIndexed { index, config ->
            config.copy(sortOrder = index)
        }
        database.taskConfigDao().updateAll(renumbered)
    }

    // Saved Locations
    fun getAllSavedLocations(): Flow<List<SavedLocation>> = database.savedLocationDao().getAll()

    suspend fun saveSavedLocation(location: SavedLocation): Long =
        database.savedLocationDao().insert(location)

    suspend fun updateSavedLocation(location: SavedLocation) =
        database.savedLocationDao().update(location)

    suspend fun deleteSavedLocation(location: SavedLocation) =
        database.savedLocationDao().delete(location)
}
