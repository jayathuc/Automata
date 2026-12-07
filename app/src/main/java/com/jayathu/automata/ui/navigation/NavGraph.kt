package com.jayathu.automata.ui.navigation

import android.content.Context
import android.hardware.Sensor
import android.hardware.SensorManager
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalContext
import androidx.lifecycle.compose.LifecycleResumeEffect
import androidx.navigation.NavHostController
import androidx.navigation.NavType
import androidx.navigation.compose.NavHost
import androidx.navigation.compose.composable
import androidx.navigation.navArgument
import com.jayathu.automata.data.model.TaskConfig
import com.jayathu.automata.data.model.swapped
import com.jayathu.automata.diagnostics.ShakeDetector
import com.jayathu.automata.ui.MainViewModel
import com.jayathu.automata.ui.screens.DashboardScreen
import com.jayathu.automata.ui.screens.MapPickerScreen
import com.jayathu.automata.ui.screens.OnboardingScreen
import com.jayathu.automata.ui.screens.ReportProblemScreen
import com.jayathu.automata.ui.screens.SettingsScreen
import com.jayathu.automata.ui.screens.TaskConfigScreen
import kotlinx.coroutines.launch

object Routes {
    const val ONBOARDING = "onboarding?fromSettings={fromSettings}"
    const val DASHBOARD = "dashboard"
    const val NEW_TASK = "task/new"
    const val EDIT_TASK = "task/edit/{taskId}"
    const val SETTINGS = "settings"
    const val MAP_PICKER = "map_picker/{fieldKey}"
    const val REPORT = "report"

    fun onboarding(fromSettings: Boolean) = "onboarding?fromSettings=$fromSettings"
    fun editTask(taskId: Long) = "task/edit/$taskId"
    fun mapPicker(fieldKey: String) = "map_picker/$fieldKey"
}

@Composable
fun AutomataNavGraph(
    navController: NavHostController,
    viewModel: MainViewModel,
    openReportSignal: Int = 0
) {
    // Show the onboarding guide on first launch only; afterwards go straight
    // to the dashboard. The flag is read once at ViewModel construction.
    val startDestination = if (viewModel.hasSeenOnboarding)
        Routes.DASHBOARD
    else
        Routes.onboarding(fromSettings = false)

    // Bumped by MainActivity when the failure notification's "Report"
    // action is tapped (covers both cold start and already-open cases)
    LaunchedEffect(openReportSignal) {
        if (openReportSignal > 0 && navController.currentDestination?.route != Routes.REPORT) {
            navController.navigate(Routes.REPORT)
        }
    }

    // Opt-in shake gesture: shaking the phone anywhere in the app opens the
    // report screen (Instagram style)
    val shakeToReport by viewModel.shakeToReport.collectAsState()
    ShakeToReportEffect(enabled = shakeToReport) {
        if (navController.currentDestination?.route != Routes.REPORT) {
            navController.navigate(Routes.REPORT)
        }
    }

    NavHost(navController = navController, startDestination = startDestination) {
        composable(
            route = Routes.ONBOARDING,
            arguments = listOf(
                navArgument("fromSettings") {
                    type = NavType.BoolType
                    defaultValue = false
                }
            )
        ) { backStackEntry ->
            val fromSettings = backStackEntry.arguments?.getBoolean("fromSettings") ?: false
            OnboardingScreen(
                finishLabel = if (fromSettings) "Done" else "Get started",
                onSkip = if (fromSettings) null else {
                    {
                        viewModel.markOnboardingSeen()
                        navController.navigate(Routes.DASHBOARD) {
                            popUpTo(startDestination) { inclusive = true }
                        }
                    }
                },
                onFinish = {
                    if (fromSettings) {
                        navController.popBackStack()
                    } else {
                        viewModel.markOnboardingSeen()
                        navController.navigate(Routes.DASHBOARD) {
                            popUpTo(startDestination) { inclusive = true }
                        }
                    }
                }
            )
        }

        composable(Routes.DASHBOARD) { backStackEntry ->
            val taskConfigs by viewModel.taskConfigs.collectAsState()
            val automationState by viewModel.automationState.collectAsState()
            val dumpCountdown by viewModel.dumpCountdown.collectAsState()
            val debugMode by viewModel.debugMode.collectAsState()
            val showRunWarning by viewModel.showRunWarning.collectAsState()
            val batteryBannerDismissed by viewModel.batteryBannerDismissed.collectAsState()
            val highlightTaskId = backStackEntry.savedStateHandle
                .getStateFlow<Long?>("new_task_id", null)
                .collectAsState()
            val coroutineScope = rememberCoroutineScope()

            DashboardScreen(
                taskConfigs = taskConfigs,
                automationState = automationState,
                dumpCountdown = dumpCountdown,
                debugMode = debugMode,
                showRunWarning = showRunWarning,
                highlightTaskId = highlightTaskId.value,
                onHighlightConsumed = {
                    backStackEntry.savedStateHandle.remove<Long?>("new_task_id")
                },
                onDismissRunWarning = { viewModel.setShowRunWarning(false) },
                onAddTask = { navController.navigate(Routes.NEW_TASK) },
                onEditTask = { id -> navController.navigate(Routes.editTask(id)) },
                onGoTask = { config -> viewModel.runAutomation(config) },
                onSaveReversed = { config ->
                    coroutineScope.launch {
                        val reversed = config.swapped().copy(
                            id = 0,
                            name = "${config.name} (Reversed)"
                        )
                        val newId = viewModel.saveTaskConfigAndGetId(reversed)
                        backStackEntry.savedStateHandle["new_task_id"] = newId
                    }
                },
                onReorderTasks = { ordered -> viewModel.reorderTasks(ordered) },
                onAbort = { viewModel.abortAutomation() },
                onClearResult = { viewModel.clearResult() },
                onEnableAccessibility = { viewModel.openAccessibilitySettings() },
                onEnableNotificationAccess = { viewModel.openNotificationAccessSettings() },
                onDumpUi = { viewModel.dumpCurrentUi() },
                onSettingsClick = { navController.navigate(Routes.SETTINGS) },
                onReportProblem = { navController.navigate(Routes.REPORT) },
                batteryBannerDismissed = batteryBannerDismissed,
                onFixReliability = { viewModel.requestDisableBatteryOptimization() },
                onDismissReliability = { viewModel.dismissBatteryBanner() }
            )
        }

        composable(Routes.NEW_TASK) { backStackEntry ->
            val taskConfigs by viewModel.taskConfigs.collectAsState()
            val coroutineScope = rememberCoroutineScope()
            var isSaving by remember { mutableStateOf(false) }
            var pendingDuplicate by remember { mutableStateOf<Pair<TaskConfig, String>?>(null) }

            // Observe map picker results
            val pickedPickup = backStackEntry.savedStateHandle.getStateFlow<String?>("picked_pickup", null)
                .collectAsState()
            val pickedDestination = backStackEntry.savedStateHandle.getStateFlow<String?>("picked_destination", null)
                .collectAsState()

            pendingDuplicate?.let { (config, reason) ->
                AlertDialog(
                    onDismissRequest = { pendingDuplicate = null },
                    title = { Text("Similar task exists") },
                    text = { Text(reason) },
                    confirmButton = {
                        TextButton(onClick = {
                            pendingDuplicate = null
                            isSaving = true
                            coroutineScope.launch {
                                val newId = viewModel.saveTaskConfigAndGetId(config)
                                navController.previousBackStackEntry
                                    ?.savedStateHandle?.set("new_task_id", newId)
                                navController.popBackStack()
                            }
                        }) { Text("Create Anyway") }
                    },
                    dismissButton = {
                        TextButton(onClick = { pendingDuplicate = null }) { Text("Cancel") }
                    }
                )
            }

            TaskConfigScreen(
                existingConfig = null,
                pickedPickup = pickedPickup.value,
                pickedDestination = pickedDestination.value,
                isSaving = isSaving,
                onPickOnMap = { fieldKey -> navController.navigate(Routes.mapPicker(fieldKey)) },
                onSave = { config ->
                    if (isSaving) return@TaskConfigScreen
                    val nameMatch = taskConfigs.any {
                        it.name.equals(config.name, ignoreCase = true)
                    }
                    val routeMatch = taskConfigs.any {
                        it.pickupAddress == config.pickupAddress &&
                            it.destinationAddress == config.destinationAddress
                    }
                    when {
                        nameMatch -> pendingDuplicate = config to
                            "A task named \"${config.name}\" already exists."
                        routeMatch -> pendingDuplicate = config to
                            "A task with the same pickup and destination already exists."
                        else -> {
                            isSaving = true
                            coroutineScope.launch {
                                val newId = viewModel.saveTaskConfigAndGetId(config)
                                navController.previousBackStackEntry
                                    ?.savedStateHandle?.set("new_task_id", newId)
                                navController.popBackStack()
                            }
                        }
                    }
                },
                onDelete = null,
                onBack = { navController.popBackStack() }
            )
        }

        composable(
            route = Routes.EDIT_TASK,
            arguments = listOf(navArgument("taskId") { type = NavType.LongType })
        ) { backStackEntry ->
            val taskId = backStackEntry.arguments?.getLong("taskId") ?: return@composable
            var isSaving by remember { mutableStateOf(false) }
            var showDeleteConfirm by remember { mutableStateOf(false) }

            LaunchedEffect(taskId) {
                viewModel.clearEditingConfig()
                viewModel.loadTaskConfig(taskId)
            }

            val config by viewModel.editingConfig.collectAsState()

            val pickedPickup = backStackEntry.savedStateHandle.getStateFlow<String?>("picked_pickup", null)
                .collectAsState()
            val pickedDestination = backStackEntry.savedStateHandle.getStateFlow<String?>("picked_destination", null)
                .collectAsState()

            config?.let { existingConfig ->
                if (existingConfig.id != taskId) return@let

                if (showDeleteConfirm) {
                    AlertDialog(
                        onDismissRequest = { showDeleteConfirm = false },
                        title = { Text("Delete task?") },
                        text = { Text("This will permanently remove \"${existingConfig.name}\".") },
                        confirmButton = {
                            TextButton(onClick = {
                                showDeleteConfirm = false
                                viewModel.deleteTaskConfig(existingConfig)
                                viewModel.clearEditingConfig()
                                navController.popBackStack()
                            }) { Text("Delete") }
                        },
                        dismissButton = {
                            TextButton(onClick = { showDeleteConfirm = false }) { Text("Cancel") }
                        }
                    )
                }

                TaskConfigScreen(
                    existingConfig = existingConfig,
                    pickedPickup = pickedPickup.value,
                    pickedDestination = pickedDestination.value,
                    isSaving = isSaving,
                    onPickOnMap = { fieldKey -> navController.navigate(Routes.mapPicker(fieldKey)) },
                    onSave = { updated ->
                        if (isSaving) return@TaskConfigScreen
                        isSaving = true
                        viewModel.saveTaskConfig(updated)
                        viewModel.clearEditingConfig()
                        navController.popBackStack()
                    },
                    onDelete = { showDeleteConfirm = true },
                    onBack = {
                        viewModel.clearEditingConfig()
                        navController.popBackStack()
                    }
                )
            }
        }

        composable(
            route = Routes.MAP_PICKER,
            arguments = listOf(navArgument("fieldKey") { type = NavType.StringType })
        ) { backStackEntry ->
            val fieldKey = backStackEntry.arguments?.getString("fieldKey") ?: "destination"
            val mapProvider by viewModel.mapProvider.collectAsState()
            val apiKey by viewModel.googleMapsApiKey.collectAsState()

            MapPickerScreen(
                mapProvider = mapProvider,
                googleMapsApiKey = apiKey,
                onLocationPicked = { plusCode ->
                    navController.previousBackStackEntry
                        ?.savedStateHandle
                        ?.set("picked_$fieldKey", plusCode)
                    navController.popBackStack()
                },
                onBack = { navController.popBackStack() }
            )
        }

        composable(Routes.SETTINGS) {
            val autoEnableLocation by viewModel.autoEnableLocation.collectAsState()
            val debugMode by viewModel.debugMode.collectAsState()
            val autoBypassSomeoneElse by viewModel.autoBypassSomeoneElse.collectAsState()
            val overlayDurationSeconds by viewModel.overlayDurationSeconds.collectAsState()
            val showComparisonOverlay by viewModel.showComparisonOverlay.collectAsState()
            val autoCloseApps by viewModel.autoCloseApps.collectAsState()
            val defaultDecisionMode by viewModel.defaultDecisionMode.collectAsState()
            val notificationSound by viewModel.notificationSound.collectAsState()
            val preferredApp by viewModel.preferredApp.collectAsState()
            val mapProvider by viewModel.mapProvider.collectAsState()
            val googleMapsApiKey by viewModel.googleMapsApiKey.collectAsState()
            val shakeToReportEnabled by viewModel.shakeToReport.collectAsState()
            SettingsScreen(
                autoEnableLocation = autoEnableLocation,
                debugMode = debugMode,
                autoBypassSomeoneElse = autoBypassSomeoneElse,
                overlayDurationSeconds = overlayDurationSeconds,
                showComparisonOverlay = showComparisonOverlay,
                autoCloseApps = autoCloseApps,
                defaultDecisionMode = defaultDecisionMode,
                notificationSound = notificationSound,
                preferredApp = preferredApp,
                mapProvider = mapProvider,
                googleMapsApiKey = googleMapsApiKey,
                shakeToReport = shakeToReportEnabled,
                onAutoEnableLocationChange = { viewModel.setAutoEnableLocation(it) },
                onDebugModeChange = { viewModel.setDebugMode(it) },
                onAutoBypassSomeoneElseChange = { viewModel.setAutoBypassSomeoneElse(it) },
                onOverlayDurationChange = { viewModel.setOverlayDurationSeconds(it) },
                onShowComparisonOverlayChange = { viewModel.setShowComparisonOverlay(it) },
                onAutoCloseAppsChange = { viewModel.setAutoCloseApps(it) },
                onDefaultDecisionModeChange = { viewModel.setDefaultDecisionMode(it) },
                onNotificationSoundChange = { viewModel.setNotificationSound(it) },
                onPreferredAppChange = { viewModel.setPreferredApp(it) },
                onMapProviderChange = { viewModel.setMapProvider(it) },
                onGoogleMapsApiKeyChange = { viewModel.setGoogleMapsApiKey(it) },
                onShakeToReportChange = { viewModel.setShakeToReport(it) },
                onOpenGuide = { navController.navigate(Routes.onboarding(fromSettings = true)) },
                onReportProblem = { navController.navigate(Routes.REPORT) },
                onOpenBatterySettings = { viewModel.openBatteryOptimizationSettings() },
                onBack = { navController.popBackStack() }
            )
        }

        composable(Routes.REPORT) {
            ReportProblemScreen(
                onBack = { navController.popBackStack() }
            )
        }
    }
}

/**
 * Fires [onShake] on a hard shake, but only while [enabled] AND the app is
 * actually on screen (lifecycle RESUMED). Kept at the nav-graph level so it
 * works on any screen.
 *
 * The listener must not outlive the resumed state: a composition stays alive
 * while the activity sits in the background, and automation runs exactly
 * then, with the phone in the user's hand or a moving vehicle. Registering
 * for the composition's lifetime let a shake in PickMe/Uber silently open the
 * report screen, which the user then found when returning to the app.
 */
@Composable
private fun ShakeToReportEffect(enabled: Boolean, onShake: () -> Unit) {
    val context = LocalContext.current
    val currentOnShake by rememberUpdatedState(onShake)
    LifecycleResumeEffect(enabled) {
        val sensorManager = if (enabled) {
            context.getSystemService(Context.SENSOR_SERVICE) as? SensorManager
        } else null
        val accelerometer = sensorManager?.getDefaultSensor(Sensor.TYPE_ACCELEROMETER)
        val detector = ShakeDetector { currentOnShake() }
        if (sensorManager != null && accelerometer != null) {
            sensorManager.registerListener(detector, accelerometer, SensorManager.SENSOR_DELAY_UI)
        }
        onPauseOrDispose { sensorManager?.unregisterListener(detector) }
    }
}
