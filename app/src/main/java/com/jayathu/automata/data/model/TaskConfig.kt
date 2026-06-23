package com.jayathu.automata.data.model

import androidx.room.Entity
import androidx.room.PrimaryKey

@Entity(tableName = "task_configs")
data class TaskConfig(
    @PrimaryKey(autoGenerate = true) val id: Long = 0,
    val name: String,
    val pickupAddress: String,
    val destinationAddress: String,
    val rideType: String = "Bike",
    val enablePickMe: Boolean = true,
    val enableUber: Boolean = true,
    val decisionMode: DecisionMode = DecisionMode.CHEAPEST,
    val roundTrip: Boolean = false,
    // Lower value = higher in the list. New tasks get currentMin - 1 so they
    // appear at the top. Reorder operations renumber everything contiguously.
    val sortOrder: Int = 0
)

/** Same task with pickup/destination swapped. Keeps id/name — for ephemeral reverse-run. */
fun TaskConfig.swapped(): TaskConfig =
    copy(pickupAddress = destinationAddress, destinationAddress = pickupAddress)

enum class DecisionMode {
    CHEAPEST,
    FASTEST,
    RACE
}
