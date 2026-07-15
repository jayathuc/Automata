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

    /**
     * Edit an existing task and bump it to the top of the list — matches the
     * UX where a just-edited task should be easy to find and re-run. Also
     * defends against fields the form doesn't render (sortOrder, roundTrip)
     * silently drifting: the caller passes in the config it built, we
     * override sortOrder to min-1 so it lands at position 0.
     */
    suspend fun updateTaskConfig(config: TaskConfig) {
        val dao = database.taskConfigDao()
        val minOrder = dao.getMinSortOrder() ?: 0
        dao.update(config.copy(sortOrder = minOrder - 1))
    }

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
