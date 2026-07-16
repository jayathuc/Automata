package com.jayathu.automata.ui.screens

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.animateDpAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.border
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.DirectionsBike
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.ContentCopy
import androidx.compose.material.icons.filled.DragHandle
import androidx.compose.material.icons.filled.Edit
import androidx.compose.material.icons.filled.BatteryAlert
import androidx.compose.material.icons.filled.Notifications
import androidx.compose.material.icons.filled.Reorder
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.Search
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material.icons.filled.SwapVert
import androidx.compose.material.icons.filled.Stop
import androidx.compose.material.icons.filled.Visibility
import androidx.compose.material.icons.filled.Warning
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FloatingActionButton
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Checkbox
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.zIndex
import com.jayathu.automata.data.model.DecisionMode
import com.jayathu.automata.data.model.TaskConfig
import com.jayathu.automata.data.model.swapped
import com.jayathu.automata.engine.AutomationResult
import com.jayathu.automata.engine.ErrorMapper
import com.jayathu.automata.ui.AutomationUiState

@OptIn(ExperimentalMaterial3Api::class, ExperimentalFoundationApi::class)
@Composable
fun DashboardScreen(
    taskConfigs: List<TaskConfig>,
    automationState: AutomationUiState,
    dumpCountdown: Int,
    debugMode: Boolean = false,
    showRunWarning: Boolean = true,
    highlightTaskId: Long? = null,
    onHighlightConsumed: () -> Unit = {},
    onDismissRunWarning: () -> Unit = {},
    onAddTask: () -> Unit,
    onEditTask: (Long) -> Unit,
    onGoTask: (TaskConfig) -> Unit,
    onSaveReversed: (TaskConfig) -> Unit = {},
    onReorderTasks: (List<TaskConfig>) -> Unit = {},
    onAbort: () -> Unit,
    onClearResult: () -> Unit,
    onEnableAccessibility: () -> Unit,
    onEnableNotificationAccess: () -> Unit = {},
    onDumpUi: () -> Unit,
    onSettingsClick: () -> Unit,
    onReportProblem: () -> Unit = {},
    batteryBannerDismissed: Boolean = false,
    onFixReliability: () -> Unit = {},
    onDismissReliability: () -> Unit = {}
) {
    var pendingConfig by remember { mutableStateOf<TaskConfig?>(null) }
    var dontShowAgain by remember { mutableStateOf(false) }
    val listState = rememberLazyListState()
    val snackbarHostState = remember { SnackbarHostState() }
    var highlightedId by remember { mutableStateOf<Long?>(null) }
    var searchVisible by remember { mutableStateOf(false) }
    var searchQuery by remember { mutableStateOf("") }
    // Reorder mode is entered via the "Reorder" item in a task's long-press
    // menu and exited via the check button in the top app bar. Drag handles
    // are only visible (and only respond to drag) while this is true.
    var reorderMode by remember { mutableStateOf(false) }

    // Reorder and search are mutually exclusive — entering reorder mode
    // collapses the search bar (and clears its query via the existing effect).
    LaunchedEffect(reorderMode) {
        if (reorderMode) searchVisible = false
    }
    // If automation starts (e.g., user runs a task from elsewhere) while
    // reorder mode is active, drop out of reorder mode to avoid mixed UI.
    LaunchedEffect(automationState.isRunning) {
        if (automationState.isRunning) reorderMode = false
    }

    // Local mutable copy of the canonical order. Drag operations mutate this
    // directly for instant visual feedback; the database update happens on
    // drag-release. Synced from taskConfigs only when no drag is in progress
    // to avoid clobbering an in-flight reorder.
    val orderedTasks = remember { mutableStateListOf<TaskConfig>() }
    val dragState = remember(listState) {
        DragDropState(
            lazyListState = listState,
            onSwap = { from, to ->
                if (from in orderedTasks.indices && to in orderedTasks.indices) {
                    orderedTasks.add(to, orderedTasks.removeAt(from))
                }
            }
        )
    }
    LaunchedEffect(taskConfigs, dragState.draggedItemIndex) {
        if (dragState.draggedItemIndex == null && orderedTasks != taskConfigs) {
            orderedTasks.clear()
            orderedTasks.addAll(taskConfigs)
        }
    }
    // If reorder mode exits or automation starts while a drag is in flight,
    // pointerInput re-keys and cancels the gesture without firing onDragEnd —
    // clear the dragState manually so the next entry into reorder mode starts
    // from a clean slate.
    val canReorderForCleanup = reorderMode && !automationState.isRunning
    LaunchedEffect(canReorderForCleanup) {
        if (!canReorderForCleanup && dragState.draggedItemIndex != null) {
            dragState.onDragEnd()
        }
    }
    LaunchedEffect(searchVisible) {
        if (!searchVisible) searchQuery = ""
    }

    // Filtered view of orderedTasks. Reorder is disabled while filtering,
    // since "move to position N" doesn't have a sensible meaning when the
    // user only sees a subset of the list.
    val filteredTasks = run {
        val q = searchQuery.trim()
        if (q.isEmpty()) orderedTasks.toList()
        else orderedTasks.filter { config ->
            config.name.contains(q, ignoreCase = true) ||
                config.pickupAddress.contains(q, ignoreCase = true) ||
                config.destinationAddress.contains(q, ignoreCase = true)
        }
    }
    val canReorder = reorderMode && !automationState.isRunning

    LaunchedEffect(highlightTaskId) {
        if (highlightTaskId != null) {
            highlightedId = highlightTaskId
            listState.animateScrollToItem(0)
            snackbarHostState.showSnackbar("Task created")
            kotlinx.coroutines.delay(5000)
            highlightedId = null
            onHighlightConsumed()
        }
    }

    if (pendingConfig != null) {
        AlertDialog(
            onDismissRequest = { pendingConfig = null },
            icon = { Icon(Icons.Default.Warning, contentDescription = null, tint = MaterialTheme.colorScheme.primary) },
            title = { Text("Heads up") },
            text = {
                Column {
                    Text(
                        "Please don't touch the screen while the script is running. If you need to stop it, use the floating stop button that appears on screen.",
                        style = MaterialTheme.typography.bodyMedium
                    )
                    Spacer(modifier = Modifier.height(16.dp))
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Checkbox(
                            checked = dontShowAgain,
                            onCheckedChange = { dontShowAgain = it }
                        )
                        Text(
                            "Don't show this again",
                            style = MaterialTheme.typography.bodySmall,
                            modifier = Modifier.padding(start = 4.dp)
                        )
                    }
                }
            },
            confirmButton = {
                TextButton(onClick = {
                    val config = pendingConfig
                    pendingConfig = null
                    if (dontShowAgain) onDismissRunWarning()
                    if (config != null) onGoTask(config)
                }) {
                    Text("Start")
                }
            },
            dismissButton = {
                TextButton(onClick = { pendingConfig = null }) {
                    Text("Cancel")
                }
            }
        )
    }

    Scaffold(
        topBar = {
            TopAppBar(
                title = {
                    Text(if (reorderMode) "Reorder tasks" else "Automata")
                },
                colors = TopAppBarDefaults.topAppBarColors(
                    containerColor = MaterialTheme.colorScheme.primaryContainer,
                    titleContentColor = MaterialTheme.colorScheme.onPrimaryContainer,
                    navigationIconContentColor = MaterialTheme.colorScheme.onPrimaryContainer,
                    actionIconContentColor = MaterialTheme.colorScheme.onPrimaryContainer
                ),
                actions = {
                    if (reorderMode) {
                        // Single "Done" action. Drag-end already commits to the
                        // database, so this is purely a UI mode exit.
                        IconButton(onClick = { reorderMode = false }) {
                            Icon(Icons.Default.Check, contentDescription = "Done reordering")
                        }
                    } else {
                        if (taskConfigs.isNotEmpty()) {
                            IconButton(onClick = { searchVisible = !searchVisible }) {
                                Icon(
                                    if (searchVisible) Icons.Default.Close else Icons.Default.Search,
                                    contentDescription = if (searchVisible) "Close search" else "Search tasks"
                                )
                            }
                        }
                        if (debugMode) {
                            IconButton(onClick = onDumpUi) {
                                Icon(Icons.Default.Visibility, contentDescription = "Dump UI Tree")
                            }
                        }
                        IconButton(onClick = onSettingsClick) {
                            Icon(Icons.Default.Settings, contentDescription = "Settings")
                        }
                    }
                }
            )
        },
        snackbarHost = { SnackbarHost(snackbarHostState) },
        floatingActionButton = {
            if (!automationState.isRunning && !reorderMode) {
                FloatingActionButton(onClick = onAddTask) {
                    Icon(Icons.Default.Add, contentDescription = "Add Task")
                }
            }
        }
    ) { padding ->
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(padding)
        ) {
            // Accessibility service banner
            AnimatedVisibility(visible = !automationState.accessibilityEnabled) {
                Card(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 16.dp, vertical = 8.dp),
                    colors = CardDefaults.cardColors(
                        containerColor = MaterialTheme.colorScheme.errorContainer
                    )
                ) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(12.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Icon(
                            Icons.Default.Warning,
                            contentDescription = null,
                            tint = MaterialTheme.colorScheme.error
                        )
                        Spacer(modifier = Modifier.width(8.dp))
                        Column(modifier = Modifier.weight(1f)) {
                            Text(
                                "Accessibility service disabled",
                                style = MaterialTheme.typography.labelLarge,
                                color = MaterialTheme.colorScheme.onErrorContainer
                            )
                            Text(
                                "Required for automation to work",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onErrorContainer
                            )
                        }
                        // Blue action button: the card tint plus the red icon
                        // carry the severity; the button stays the app's standard
                        // primary action so tapping looks consistent everywhere.
                        Button(
                            onClick = onEnableAccessibility,
                            colors = ButtonDefaults.buttonColors(
                                containerColor = MaterialTheme.colorScheme.primary,
                                contentColor = MaterialTheme.colorScheme.onPrimary
                            )
                        ) {
                            Text("Enable")
                        }
                    }
                }
            }

            // Notification-access banner (optional — powers Race mode).
            // Styled as a reminder (tertiary) rather than an error since tasks
            // using Cheapest / Shortest ETA modes work fine without it.
            AnimatedVisibility(visible = !automationState.notificationAccessEnabled) {
                Card(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 16.dp, vertical = 8.dp),
                    colors = CardDefaults.cardColors(
                        containerColor = MaterialTheme.colorScheme.tertiaryContainer
                    )
                ) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(12.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Icon(
                            Icons.Default.Notifications,
                            contentDescription = null,
                            tint = MaterialTheme.colorScheme.onTertiaryContainer
                        )
                        Spacer(modifier = Modifier.width(8.dp))
                        Column(modifier = Modifier.weight(1f)) {
                            Text(
                                "Notification access (for Race mode)",
                                style = MaterialTheme.typography.labelLarge,
                                color = MaterialTheme.colorScheme.onTertiaryContainer
                            )
                            Text(
                                "Lets us detect which app confirms a driver first",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onTertiaryContainer
                            )
                        }
                        // Same blue action button as the accessibility banner,
                        // so both prompts share one consistent Enable action.
                        Button(
                            onClick = onEnableNotificationAccess,
                            colors = ButtonDefaults.buttonColors(
                                containerColor = MaterialTheme.colorScheme.primary,
                                contentColor = MaterialTheme.colorScheme.onPrimary
                            )
                        ) {
                            Text("Enable")
                        }
                    }
                }
            }

            // Reliability banner: shown when the OS is still battery-optimizing
            // the app (free to kill it in the background, which tears down the
            // accessibility/notification services). Dismissible, and only
            // relevant while the required accessibility service is on.
            AnimatedVisibility(
                visible = automationState.batteryOptimized &&
                    !batteryBannerDismissed &&
                    automationState.accessibilityEnabled
            ) {
                Card(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 16.dp, vertical = 8.dp),
                    colors = CardDefaults.cardColors(
                        containerColor = MaterialTheme.colorScheme.tertiaryContainer
                    )
                ) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(12.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Icon(
                            Icons.Default.BatteryAlert,
                            contentDescription = null,
                            tint = MaterialTheme.colorScheme.onTertiaryContainer
                        )
                        Spacer(modifier = Modifier.width(8.dp))
                        Column(modifier = Modifier.weight(1f)) {
                            Text(
                                "Improve reliability",
                                style = MaterialTheme.typography.labelLarge,
                                color = MaterialTheme.colorScheme.onTertiaryContainer
                            )
                            Text(
                                "Stop the system turning off permissions in the background",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onTertiaryContainer
                            )
                        }
                        TextButton(onClick = onDismissReliability) {
                            Text(
                                "Later",
                                color = MaterialTheme.colorScheme.onTertiaryContainer
                            )
                        }
                        Button(
                            onClick = onFixReliability,
                            colors = ButtonDefaults.buttonColors(
                                containerColor = MaterialTheme.colorScheme.primary,
                                contentColor = MaterialTheme.colorScheme.onPrimary
                            )
                        ) {
                            Text("Fix")
                        }
                    }
                }
            }

            // UI dump countdown banner
            AnimatedVisibility(visible = dumpCountdown >= 0) {
                Card(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 16.dp, vertical = 8.dp),
                    colors = CardDefaults.cardColors(
                        containerColor = MaterialTheme.colorScheme.tertiaryContainer
                    )
                ) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(12.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Icon(
                            Icons.Default.Visibility,
                            contentDescription = null,
                            tint = MaterialTheme.colorScheme.onTertiaryContainer
                        )
                        Spacer(modifier = Modifier.width(12.dp))
                        Text(
                            text = if (dumpCountdown > 0)
                                "Dumping UI in ${dumpCountdown}s. Switch to the target app now!"
                            else
                                "Dumping UI tree... Check Logcat with tag 'UiInspector'",
                            style = MaterialTheme.typography.labelLarge,
                            color = MaterialTheme.colorScheme.onTertiaryContainer
                        )
                    }
                }
            }

            // Automation status banner. The title reflects the actual running
            // mode (from runningMode), so a race reads "Race in progress"
            // throughout instead of the generic "Automation Running". The
            // subtitle is plain-language: internal step names carry dev-facing
            // detail and bracket prefixes (e.g. "[Uber] Bring Uber to
            // foreground") that must never reach the user.
            AnimatedVisibility(visible = automationState.isRunning) {
                val step = automationState.currentStep
                val isRace = automationState.runningMode == DecisionMode.RACE
                val isRaceWaiting = isRace && (
                    step.contains("Watch for first driver match", ignoreCase = true) ||
                        step.contains("Show race progress", ignoreCase = true)
                    )
                val bannerTitle = when {
                    isRaceWaiting -> "Waiting for a winner"
                    isRace -> "Race in progress"
                    else -> "Automation Running"
                }
                val bannerSubtitle = when {
                    isRaceWaiting -> "Both rides booked. Keeping whichever driver accepts first."
                    step.isBlank() || step == "Starting..." ||
                        step.contains("Force-close", ignoreCase = true) -> "Getting ready"
                    step.contains("PickMe", ignoreCase = true) -> "Working in PickMe"
                    step.contains("Uber", ignoreCase = true) -> "Working in Uber"
                    step.contains("Compar", ignoreCase = true) -> "Comparing prices"
                    else -> "Working on your booking"
                }
                Card(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 16.dp, vertical = 8.dp),
                    colors = CardDefaults.cardColors(
                        containerColor = MaterialTheme.colorScheme.secondaryContainer
                    )
                ) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(12.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        CircularProgressIndicator(
                            modifier = Modifier.size(24.dp),
                            strokeWidth = 2.dp
                        )
                        Spacer(modifier = Modifier.width(12.dp))
                        Column(modifier = Modifier.weight(1f)) {
                            Text(
                                bannerTitle,
                                style = MaterialTheme.typography.labelLarge
                            )
                            Text(
                                bannerSubtitle,
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSecondaryContainer
                            )
                        }
                        IconButton(onClick = onAbort) {
                            Icon(
                                Icons.Default.Stop,
                                contentDescription = "Stop",
                                tint = MaterialTheme.colorScheme.error
                            )
                        }
                    }
                }
            }

            // Result banner
            AnimatedVisibility(visible = automationState.result != null && !automationState.isRunning) {
                automationState.result?.let { result ->
                    ResultBanner(
                        result = result,
                        onDismiss = onClearResult,
                        onReport = onReportProblem
                    )
                }
            }

            // Search bar — toggled by the magnifying-glass icon in the top
            // app bar. Animated in so it doesn't take vertical space when
            // hidden, and clears its query on close (see LaunchedEffect above).
            AnimatedVisibility(visible = searchVisible) {
                OutlinedTextField(
                    value = searchQuery,
                    onValueChange = { searchQuery = it },
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 16.dp, vertical = 8.dp),
                    placeholder = { Text("Search tasks") },
                    leadingIcon = {
                        Icon(Icons.Default.Search, contentDescription = null)
                    },
                    trailingIcon = {
                        if (searchQuery.isNotEmpty()) {
                            IconButton(onClick = { searchQuery = "" }) {
                                Icon(Icons.Default.Close, contentDescription = "Clear search")
                            }
                        }
                    },
                    singleLine = true
                )
            }

            // Task list
            if (taskConfigs.isEmpty()) {
                Column(
                    modifier = Modifier.fillMaxSize(),
                    horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.Center
                ) {
                    Icon(
                        Icons.AutoMirrored.Filled.DirectionsBike,
                        contentDescription = null,
                        modifier = Modifier.height(64.dp).width(64.dp),
                        tint = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                    Spacer(modifier = Modifier.height(16.dp))
                    Text(
                        "No ride tasks yet",
                        style = MaterialTheme.typography.titleMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                    Spacer(modifier = Modifier.height(8.dp))
                    Text(
                        "Tap + to create your first automation",
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
            } else if (filteredTasks.isEmpty()) {
                Column(
                    modifier = Modifier
                        .fillMaxSize()
                        .padding(horizontal = 16.dp),
                    horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.Center
                ) {
                    Text(
                        "No tasks match \"$searchQuery\"",
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
            } else {
                LazyColumn(
                    state = listState,
                    modifier = Modifier
                        .fillMaxSize()
                        .padding(horizontal = 16.dp, vertical = 8.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    val runOrWarn: (TaskConfig) -> Unit = { c ->
                        if (showRunWarning) {
                            pendingConfig = c
                        } else {
                            onGoTask(c)
                        }
                    }
                    items(filteredTasks, key = { it.id }) { config ->
                        // Index inside the (live) orderedTasks — the source of
                        // truth that drag operations mutate. We can't use the
                        // filteredTasks index because filtering may hide rows.
                        val canonicalIndex = orderedTasks.indexOfFirst { it.id == config.id }
                        val isBeingDragged = dragState.draggedItemIndex == canonicalIndex
                        val translationY = dragState.visualOffsetFor(canonicalIndex)

                        Box(
                            modifier = Modifier
                                // animateItem() makes non-dragged cards slide
                                // smoothly into their new layout positions
                                // when a swap fires. We skip it for the
                                // dragged card itself because we control its
                                // visual position manually via translationY —
                                // mixing both would jitter.
                                .then(
                                    if (!isBeingDragged) Modifier.animateItem()
                                    else Modifier
                                )
                                .zIndex(if (isBeingDragged) 1f else 0f)
                                .graphicsLayer {
                                    this.translationY = translationY
                                    if (isBeingDragged) {
                                        shadowElevation = 24f
                                        scaleX = 1.02f
                                        scaleY = 1.02f
                                    }
                                }
                        ) {
                            TaskCard(
                                config = config,
                                isRunning = automationState.isRunning,
                                highlighted = config.id == highlightedId,
                                canReorder = canReorder,
                                // Only offer the "Reorder" menu entry when we
                                // aren't already in reorder mode and there's
                                // more than one task to reorder.
                                canEnterReorderMode = !reorderMode &&
                                    !automationState.isRunning &&
                                    orderedTasks.size > 1,
                                // IMPORTANT: key on the row's stable id, not
                                // on canonicalIndex. The index changes after
                                // every swap, which would cancel and restart
                                // detectDragGestures — leaving the user with a
                                // dead gesture and the "stuck after one swap"
                                // bug. Looking up the current index by id at
                                // drag-start keeps the same gesture coroutine
                                // alive across an arbitrary number of swaps.
                                dragHandleModifier = Modifier.pointerInput(canReorder, config.id) {
                                    if (!canReorder) return@pointerInput
                                    detectDragGestures(
                                        onDragStart = {
                                            val startIndex = orderedTasks.indexOfFirst { it.id == config.id }
                                            if (startIndex >= 0) dragState.onDragStart(startIndex)
                                        },
                                        onDrag = { change, drag ->
                                            change.consume()
                                            dragState.onDrag(drag.y)
                                        },
                                        onDragEnd = {
                                            dragState.onDragEnd()
                                            onReorderTasks(orderedTasks.toList())
                                        },
                                        onDragCancel = { dragState.onDragEnd() }
                                    )
                                },
                                onEdit = { onEditTask(config.id) },
                                onGo = { runOrWarn(config) },
                                onReverseRun = { runOrWarn(config.swapped()) },
                                onSaveReversed = { onSaveReversed(config) },
                                onEnterReorderMode = { reorderMode = true }
                            )
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun ResultBanner(
    result: AutomationResult,
    onDismiss: () -> Unit,
    onReport: () -> Unit = {}
) {
    val info = when (result) {
        is AutomationResult.Success -> {
            val pickMe = result.data["pickme_price"]
            val uber = result.data["uber_price"]
            val winner = result.data["winner"]
            val msg = buildString {
                pickMe?.let { append("PickMe: Rs $it") }
                if (pickMe != null && uber != null) append(" | ")
                uber?.let { append("Uber: Rs $it") }
                winner?.let { append("\nWinner: $it") }
                if (isEmpty()) append("Completed successfully")
            }
            ResultInfo(
                MaterialTheme.colorScheme.primaryContainer,
                MaterialTheme.colorScheme.onPrimaryContainer,
                if (winner != null) "Best Ride Found" else "Prices Found",
                msg
            )
        }
        is AutomationResult.Failed -> {
            val friendly = ErrorMapper.map(result.stepName, result.reason)
            ResultInfo(
                MaterialTheme.colorScheme.errorContainer,
                MaterialTheme.colorScheme.onErrorContainer,
                friendly.title,
                if (friendly.suggestion.isNotBlank())
                    "${friendly.message}\n${friendly.suggestion}"
                else
                    friendly.message
            )
        }
        is AutomationResult.Aborted -> ResultInfo(
            MaterialTheme.colorScheme.surfaceVariant,
            MaterialTheme.colorScheme.onSurfaceVariant,
            "Automation Aborted",
            "Stopped by user"
        )
    }

    Card(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 16.dp, vertical = 8.dp),
        colors = CardDefaults.cardColors(containerColor = info.containerColor)
    ) {
        Column(modifier = Modifier.fillMaxWidth()) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(12.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    Text(info.title, style = MaterialTheme.typography.labelLarge, color = info.contentColor)
                    Text(info.message, style = MaterialTheme.typography.bodySmall, color = info.contentColor)
                }
                IconButton(onClick = onDismiss) {
                    Icon(Icons.Default.Close, contentDescription = "Dismiss", tint = info.contentColor)
                }
            }
            if (result is AutomationResult.Failed) {
                TextButton(
                    onClick = onReport,
                    modifier = Modifier
                        .align(Alignment.End)
                        .padding(end = 8.dp, bottom = 4.dp)
                ) {
                    Text("Report this problem", color = info.contentColor)
                }
            }
        }
    }
}

private data class ResultInfo(
    val containerColor: androidx.compose.ui.graphics.Color,
    val contentColor: androidx.compose.ui.graphics.Color,
    val title: String,
    val message: String
)

/**
 * Tracks an in-progress drag inside a LazyColumn and exposes the visual
 * translation each item should render with.
 *
 * Model: while dragging, the dragged item's "ideal visual top" is the layout
 * offset it had at drag-start plus the cumulative drag delta. As the user's
 * finger crosses other items' vertical midpoints, [onSwap] is invoked to
 * mutate the backing list — the LazyColumn then re-lays out, and
 * [visualOffsetFor] returns the translationY that keeps the dragged card
 * pinned under the finger across that re-layout.
 */
private class DragDropState(
    val lazyListState: LazyListState,
    val onSwap: (from: Int, to: Int) -> Unit
) {
    var draggedItemIndex by mutableStateOf<Int?>(null)
        private set
    private var idealVisualTopPx by mutableFloatStateOf(0f)
    private var draggedItemSizePx by mutableFloatStateOf(0f)

    fun onDragStart(itemIndex: Int) {
        val item = lazyListState.layoutInfo.visibleItemsInfo
            .firstOrNull { it.index == itemIndex } ?: return
        draggedItemIndex = itemIndex
        idealVisualTopPx = item.offset.toFloat()
        draggedItemSizePx = item.size.toFloat()
    }

    fun onDrag(deltaY: Float) {
        val idx = draggedItemIndex ?: return
        idealVisualTopPx += deltaY

        val visualCenter = idealVisualTopPx + draggedItemSizePx / 2f

        // Direction-aware midpoint crossing: swap with the nearest neighbour
        // whose center the dragged card's center has passed. This eliminates
        // the dead zones the previous bounding-box test had inside inter-item
        // gaps — the swap now fires the instant the visual center crosses a
        // neighbour's center, which combined with animateItem() on the other
        // cards gives the "magnetic snap into place" feel.
        val target = lazyListState.layoutInfo.visibleItemsInfo
            .firstOrNull { item ->
                if (item.index == idx) return@firstOrNull false
                val itemCenter = item.offset + item.size / 2f
                if (item.index > idx) visualCenter > itemCenter
                else visualCenter < itemCenter
            }
        if (target != null) {
            onSwap(idx, target.index)
            draggedItemIndex = target.index
            // idealVisualTopPx is intentionally NOT reset — the user's finger
            // is still in the same place, so the rendered card should stay
            // pinned there after the swap.
        }
    }

    fun onDragEnd() {
        draggedItemIndex = null
        idealVisualTopPx = 0f
        draggedItemSizePx = 0f
    }

    /**
     * Returns the translationY in pixels needed to render the dragged item
     * at its "ideal visual top" given its current layout position, or 0 for
     * any non-dragged item.
     */
    fun visualOffsetFor(itemIndex: Int): Float {
        val idx = draggedItemIndex ?: return 0f
        if (idx != itemIndex) return 0f
        val current = lazyListState.layoutInfo.visibleItemsInfo
            .firstOrNull { it.index == itemIndex } ?: return 0f
        return idealVisualTopPx - current.offset.toFloat()
    }
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun TaskCard(
    config: TaskConfig,
    isRunning: Boolean,
    highlighted: Boolean = false,
    canReorder: Boolean = true,
    canEnterReorderMode: Boolean = false,
    dragHandleModifier: Modifier = Modifier,
    onEdit: () -> Unit,
    onGo: () -> Unit,
    onReverseRun: () -> Unit = {},
    onSaveReversed: () -> Unit = {},
    onEnterReorderMode: () -> Unit = {}
) {
    val borderWidth by animateDpAsState(
        targetValue = if (highlighted) 2.dp else 0.dp,
        animationSpec = tween(durationMillis = if (highlighted) 300 else 500),
        label = "cardBorder"
    )
    val borderColor = MaterialTheme.colorScheme.primary
    var menuExpanded by remember { mutableStateOf(false) }

    Box {
        DropdownMenu(
            expanded = menuExpanded,
            onDismissRequest = { menuExpanded = false }
        ) {
            DropdownMenuItem(
                text = { Text("Reverse & run") },
                leadingIcon = { Icon(Icons.Default.SwapVert, contentDescription = null) },
                enabled = !isRunning,
                onClick = {
                    menuExpanded = false
                    onReverseRun()
                }
            )
            DropdownMenuItem(
                text = { Text("Save reversed copy") },
                leadingIcon = { Icon(Icons.Default.ContentCopy, contentDescription = null) },
                onClick = {
                    menuExpanded = false
                    onSaveReversed()
                }
            )
            DropdownMenuItem(
                text = { Text("Edit") },
                leadingIcon = { Icon(Icons.Default.Edit, contentDescription = null) },
                onClick = {
                    menuExpanded = false
                    onEdit()
                }
            )
            if (canEnterReorderMode) {
                DropdownMenuItem(
                    text = { Text("Reorder") },
                    leadingIcon = { Icon(Icons.Default.Reorder, contentDescription = null) },
                    onClick = {
                        menuExpanded = false
                        onEnterReorderMode()
                    }
                )
            }
        }

    Card(
        modifier = Modifier
            .fillMaxWidth()
            .combinedClickable(
                onClick = onEdit,
                onLongClick = { menuExpanded = true }
            )
            .then(
                if (borderWidth > 0.dp)
                    Modifier.border(borderWidth, borderColor, RoundedCornerShape(12.dp))
                else Modifier
            ),
        elevation = CardDefaults.cardElevation(defaultElevation = 2.dp)
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(16.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            // Drag-handle indicator. Visible whenever reorder is possible
            // (not while filtering or running). Press-and-drag here to move
            // the card up or down; long-press anywhere else still shows the
            // existing dropdown menu.
            if (canReorder) {
                Icon(
                    imageVector = Icons.Default.DragHandle,
                    contentDescription = "Drag to reorder",
                    tint = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = dragHandleModifier
                        .alpha(0.6f)
                        .size(28.dp)
                        .padding(end = 4.dp)
                )
                Spacer(modifier = Modifier.width(4.dp))
            }
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = config.name,
                    style = MaterialTheme.typography.titleMedium,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
                Spacer(modifier = Modifier.height(4.dp))
                Text(
                    text = config.destinationAddress,
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
                Spacer(modifier = Modifier.height(4.dp))
                Text(
                    text = when (config.decisionMode) {
                        DecisionMode.CHEAPEST -> "Cheapest"
                        DecisionMode.FASTEST -> "Fastest"
                        DecisionMode.RACE -> "Race"
                    },
                    style = MaterialTheme.typography.labelLarge,
                    color = MaterialTheme.colorScheme.primary
                )
            }
            Spacer(modifier = Modifier.width(8.dp))
            FloatingActionButton(
                onClick = onGo,
                containerColor = if (isRunning)
                    MaterialTheme.colorScheme.surfaceVariant
                else
                    MaterialTheme.colorScheme.primary
            ) {
                Icon(
                    Icons.Default.PlayArrow,
                    contentDescription = "Go",
                    tint = if (isRunning)
                        MaterialTheme.colorScheme.onSurfaceVariant
                    else
                        MaterialTheme.colorScheme.onPrimary
                )
            }
        }
    }
    }
}
