package com.jayathu.automata.ui.screens

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.Map
import androidx.compose.material3.Button
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SegmentedButton
import androidx.compose.material3.SegmentedButtonDefaults
import androidx.compose.material3.SingleChoiceSegmentedButtonRow
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import com.jayathu.automata.data.model.DecisionMode
import com.jayathu.automata.data.model.TaskConfig

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun TaskConfigScreen(
    existingConfig: TaskConfig?,
    pickedPickup: String? = null,
    pickedDestination: String? = null,
    isSaving: Boolean = false,
    onPickOnMap: (fieldKey: String) -> Unit = {},
    onSave: (TaskConfig) -> Unit,
    onDelete: (() -> Unit)?,
    onBack: () -> Unit
) {
    var name by rememberSaveable { mutableStateOf(existingConfig?.name ?: "") }
    var pickup by rememberSaveable { mutableStateOf(existingConfig?.pickupAddress ?: "") }
    var destination by rememberSaveable { mutableStateOf(existingConfig?.destinationAddress ?: "") }

    // Apply map-picked values when they arrive. The tracking variable prevents
    // re-applying a stale pick when the composable re-enters after navigation.
    val lastAppliedPickup = rememberSaveable { mutableStateOf<String?>(null) }
    val lastAppliedDest = rememberSaveable { mutableStateOf<String?>(null) }
    LaunchedEffect(pickedPickup) {
        if (pickedPickup != null && pickedPickup != lastAppliedPickup.value) {
            pickup = pickedPickup
            lastAppliedPickup.value = pickedPickup
        }
    }
    LaunchedEffect(pickedDestination) {
        if (pickedDestination != null && pickedDestination != lastAppliedDest.value) {
            destination = pickedDestination
            lastAppliedDest.value = pickedDestination
        }
    }
    var rideType by rememberSaveable { mutableStateOf(existingConfig?.rideType ?: "Bike") }
    var enablePickMe by rememberSaveable { mutableStateOf(existingConfig?.enablePickMe ?: true) }
    var enableUber by rememberSaveable { mutableStateOf(existingConfig?.enableUber ?: true) }
    var decisionMode by rememberSaveable { mutableStateOf(existingConfig?.decisionMode ?: DecisionMode.CHEAPEST) }
    val isEditing = existingConfig != null
    val isValid = name.isNotBlank() && destination.isNotBlank() && (enablePickMe || enableUber)

    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text(if (isEditing) "Edit Task" else "New Task") },
                colors = TopAppBarDefaults.topAppBarColors(
                    containerColor = MaterialTheme.colorScheme.primaryContainer,
                    titleContentColor = MaterialTheme.colorScheme.onPrimaryContainer
                ),
                navigationIcon = {
                    IconButton(onClick = onBack) {
                        Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = "Back")
                    }
                },
                actions = {
                    if (isEditing && onDelete != null) {
                        IconButton(onClick = onDelete) {
                            Icon(
                                Icons.Default.Delete,
                                contentDescription = "Delete",
                                tint = MaterialTheme.colorScheme.error
                            )
                        }
                    }
                }
            )
        }
    ) { padding ->
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(padding)
                .padding(16.dp)
                .verticalScroll(rememberScrollState()),
            verticalArrangement = Arrangement.spacedBy(16.dp)
        ) {
            OutlinedTextField(
                value = name,
                onValueChange = { name = it },
                label = { Text("Task Name") },
                placeholder = { Text("e.g., Morning Commute") },
                modifier = Modifier.fillMaxWidth(),
                singleLine = true
            )

            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically
            ) {
                OutlinedTextField(
                    value = pickup,
                    onValueChange = { pickup = it },
                    label = { Text("Pickup Address") },
                    placeholder = { Text("Leave empty for current location") },
                    modifier = Modifier.weight(1f),
                    singleLine = true
                )
                IconButton(onClick = { onPickOnMap("pickup") }) {
                    Icon(Icons.Default.Map, contentDescription = "Pick on map")
                }
            }

            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically
            ) {
                OutlinedTextField(
                    value = destination,
                    onValueChange = { destination = it },
                    label = { Text("Destination Address") },
                    placeholder = { Text("e.g., 123 Main Street") },
                    modifier = Modifier.weight(1f),
                    singleLine = true
                )
                IconButton(onClick = { onPickOnMap("destination") }) {
                    Icon(Icons.Default.Map, contentDescription = "Pick on map")
                }
            }

            // Ride type
            Text("Ride Type", style = MaterialTheme.typography.titleMedium)
            SingleChoiceSegmentedButtonRow(modifier = Modifier.fillMaxWidth()) {
                listOf("Bike", "Tuk", "Car").forEachIndexed { index, type ->
                    SegmentedButton(
                        selected = rideType == type,
                        onClick = { rideType = type },
                        shape = SegmentedButtonDefaults.itemShape(index = index, count = 3)
                    ) {
                        Text(type)
                    }
                }
            }

            // App toggles
            Text("Apps to Compare", style = MaterialTheme.typography.titleMedium)
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text("PickMe", style = MaterialTheme.typography.bodyLarge)
                Switch(checked = enablePickMe, onCheckedChange = { enablePickMe = it })
            }
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text("Uber", style = MaterialTheme.typography.bodyLarge)
                Switch(checked = enableUber, onCheckedChange = { enableUber = it })
            }

            // Decision mode
            Text("Decision Mode", style = MaterialTheme.typography.titleMedium)
            val modes = listOf(DecisionMode.CHEAPEST, DecisionMode.FASTEST, DecisionMode.RACE)
            SingleChoiceSegmentedButtonRow(modifier = Modifier.fillMaxWidth()) {
                modes.forEachIndexed { index, mode ->
                    SegmentedButton(
                        selected = decisionMode == mode,
                        onClick = { decisionMode = mode },
                        shape = SegmentedButtonDefaults.itemShape(index = index, count = modes.size)
                    ) {
                        Text(
                            when (mode) {
                                DecisionMode.CHEAPEST -> "Cheapest"
                                DecisionMode.FASTEST -> "Fastest"
                                DecisionMode.RACE -> "Race"
                            }
                        )
                    }
                }
            }
            Text(
                text = when (decisionMode) {
                    DecisionMode.CHEAPEST -> "Compares fares across apps and books the lower one."
                    DecisionMode.FASTEST -> "Compares predicted wait times and books the faster one."
                    DecisionMode.RACE -> "Books both apps — first driver match wins, the other is auto-cancelled."
                },
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )

            Spacer(modifier = Modifier.height(8.dp))

            Button(
                onClick = {
                    // Use .copy() on existing tasks so fields not present in
                    // the form (sortOrder, roundTrip) carry over unchanged.
                    // Building from scratch was resetting sortOrder to 0,
                    // which pushed edited tasks below any task with a
                    // negative sortOrder — the "moved down after edit" bug.
                    val saved = existingConfig?.copy(
                        name = name.trim(),
                        pickupAddress = pickup.trim(),
                        destinationAddress = destination.trim(),
                        rideType = rideType,
                        enablePickMe = enablePickMe,
                        enableUber = enableUber,
                        decisionMode = decisionMode
                    ) ?: TaskConfig(
                        name = name.trim(),
                        pickupAddress = pickup.trim(),
                        destinationAddress = destination.trim(),
                        rideType = rideType,
                        enablePickMe = enablePickMe,
                        enableUber = enableUber,
                        decisionMode = decisionMode
                    )
                    onSave(saved)
                },
                modifier = Modifier.fillMaxWidth(),
                enabled = isValid && !isSaving
            ) {
                Text(if (isEditing) "Update Task" else "Create Task")
            }
        }
    }
}
