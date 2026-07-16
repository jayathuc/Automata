package com.jayathu.automata.ui.screens

import android.annotation.SuppressLint
import android.webkit.JavascriptInterface
import android.webkit.WebView
import androidx.compose.foundation.clickable
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.automirrored.filled.HelpOutline
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.Close
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import com.jayathu.automata.data.model.DecisionMode
import com.jayathu.automata.data.model.MapProvider
import com.jayathu.automata.data.model.RideApp
import kotlinx.coroutines.delay

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun SettingsScreen(
    autoEnableLocation: Boolean,
    debugMode: Boolean,
    autoBypassSomeoneElse: Boolean,
    overlayDurationSeconds: Int,
    showComparisonOverlay: Boolean,
    autoCloseApps: Boolean,
    defaultDecisionMode: DecisionMode,
    notificationSound: Boolean,
    preferredApp: RideApp,
    mapProvider: MapProvider,
    googleMapsApiKey: String,
    shakeToReport: Boolean,
    onAutoEnableLocationChange: (Boolean) -> Unit,
    onDebugModeChange: (Boolean) -> Unit,
    onAutoBypassSomeoneElseChange: (Boolean) -> Unit,
    onOverlayDurationChange: (Int) -> Unit,
    onShowComparisonOverlayChange: (Boolean) -> Unit,
    onAutoCloseAppsChange: (Boolean) -> Unit,
    onDefaultDecisionModeChange: (DecisionMode) -> Unit,
    onNotificationSoundChange: (Boolean) -> Unit,
    onPreferredAppChange: (RideApp) -> Unit,
    onMapProviderChange: (MapProvider) -> Unit,
    onGoogleMapsApiKeyChange: (String) -> Unit,
    onShakeToReportChange: (Boolean) -> Unit,
    onOpenGuide: () -> Unit,
    onReportProblem: () -> Unit,
    onOpenBatterySettings: () -> Unit = {},
    onBack: () -> Unit
) {
    var showOverlayDurationDialog by remember { mutableStateOf(false) }
    var showReliabilityDialog by remember { mutableStateOf(false) }

    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text("Settings") },
                colors = TopAppBarDefaults.topAppBarColors(
                    containerColor = MaterialTheme.colorScheme.primaryContainer,
                    titleContentColor = MaterialTheme.colorScheme.onPrimaryContainer,
                    navigationIconContentColor = MaterialTheme.colorScheme.onPrimaryContainer,
                    actionIconContentColor = MaterialTheme.colorScheme.onPrimaryContainer
                ),
                navigationIcon = {
                    IconButton(onClick = onBack) {
                        Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = "Back")
                    }
                }
            )
        }
    ) { padding ->
        LazyColumn(
            modifier = Modifier
                .fillMaxSize()
                .padding(padding)
                .padding(horizontal = 16.dp),
            verticalArrangement = Arrangement.spacedBy(0.dp)
        ) {
            // --- Automation section ---
            item {
                SectionHeader("Automation")
            }
            item {
                SettingsToggle(
                    title = "Auto-enable location",
                    description = "Automatically turn on location when starting a task",
                    checked = autoEnableLocation,
                    onCheckedChange = onAutoEnableLocationChange
                )
            }
            item {
                SettingsToggle(
                    title = "Auto-bypass \"someone else\" prompt",
                    description = "Automatically tap \"No, it's for me\" when Uber asks if the trip is for someone else",
                    checked = autoBypassSomeoneElse,
                    onCheckedChange = onAutoBypassSomeoneElseChange
                )
            }
            item {
                SettingsToggle(
                    title = "Auto-close apps after booking",
                    description = "Force-close PickMe and Uber after the ride is booked",
                    checked = autoCloseApps,
                    onCheckedChange = onAutoCloseAppsChange
                )
            }
            item {
                DefaultDecisionModeSelector(
                    currentMode = defaultDecisionMode,
                    onModeChange = onDefaultDecisionModeChange
                )
            }
            item {
                PreferredAppSelector(
                    currentApp = preferredApp,
                    onAppChange = onPreferredAppChange
                )
            }

            item { SettingsDivider() }

            // --- Display section ---
            item {
                SectionHeader("Display")
            }
            item {
                SettingsToggle(
                    title = "Show comparison overlay",
                    description = "Show a floating popup with price comparison results",
                    checked = showComparisonOverlay,
                    onCheckedChange = onShowComparisonOverlayChange
                )
            }
            item {
                SettingsClickable(
                    title = "Overlay display duration",
                    description = "${overlayDurationSeconds} seconds",
                    enabled = showComparisonOverlay,
                    onClick = { showOverlayDurationDialog = true }
                )
            }

            item { SettingsDivider() }

            // --- Notifications section ---
            item {
                SectionHeader("Notifications")
            }
            item {
                SettingsToggle(
                    title = "Notification sound",
                    description = "Play a sound when comparison results are ready",
                    checked = notificationSound,
                    onCheckedChange = onNotificationSoundChange
                )
            }

            item { SettingsDivider() }

            // --- Map section ---
            item {
                SectionHeader("Map")
            }
            item {
                MapProviderSelector(
                    currentProvider = mapProvider,
                    onProviderChange = onMapProviderChange
                )
            }
            if (mapProvider == MapProvider.GOOGLE_MAPS) {
                item {
                    GoogleMapsApiKeyInput(
                        apiKey = googleMapsApiKey,
                        onApiKeyChange = onGoogleMapsApiKeyChange
                    )
                }
            }

            item { SettingsDivider() }

            // --- Help section ---
            item {
                SectionHeader("Help")
            }
            item {
                SettingsClickable(
                    title = "How to use Automata",
                    description = "Replay the intro guide",
                    onClick = onOpenGuide
                )
            }
            item {
                SettingsClickable(
                    title = "Keeping Automata running",
                    description = "Fix permissions that turn off on their own",
                    onClick = { showReliabilityDialog = true }
                )
            }
            item {
                SettingsClickable(
                    title = "Report a problem",
                    description = "Send the developer details of a failed run",
                    onClick = onReportProblem
                )
            }
            item {
                SettingsToggle(
                    title = "Shake to report",
                    description = "Shake your phone anywhere in the app to open the report screen",
                    checked = shakeToReport,
                    onCheckedChange = onShakeToReportChange
                )
            }

            item { SettingsDivider() }

            // --- Developer section ---
            item {
                SectionHeader("Developer")
            }
            item {
                SettingsToggle(
                    title = "Debug mode",
                    description = "Show UI inspector and other developer tools",
                    checked = debugMode,
                    onCheckedChange = onDebugModeChange
                )
            }

            // Bottom spacing
            item { Spacer(modifier = Modifier.height(80.dp)) }
        }
    }

    if (showOverlayDurationDialog) {
        OverlayDurationDialog(
            currentSeconds = overlayDurationSeconds,
            onDismiss = { showOverlayDurationDialog = false },
            onSelect = { seconds ->
                onOverlayDurationChange(seconds)
                showOverlayDurationDialog = false
            }
        )
    }

    if (showReliabilityDialog) {
        ReliabilityDialog(
            onOpenBatterySettings = {
                onOpenBatterySettings()
                showReliabilityDialog = false
            },
            onDismiss = { showReliabilityDialog = false }
        )
    }
}

/**
 * Explains why Automata's permissions can turn off on their own on
 * aggressive OEM devices, and the manual settings that stop it. We can request
 * the battery-optimization exemption directly; the auto-start and app-lock
 * settings vary per manufacturer and can only be described.
 */
@Composable
private fun ReliabilityDialog(
    onOpenBatterySettings: () -> Unit,
    onDismiss: () -> Unit
) {
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Keeping Automata running") },
        text = {
            Column(
                verticalArrangement = Arrangement.spacedBy(8.dp),
                modifier = Modifier.verticalScroll(rememberScrollState())
            ) {
                Text(
                    "Some phones (often budget or heavily customized ones) shut down " +
                        "background apps to save battery. When that happens to Automata, " +
                        "Android turns off its accessibility and notification permissions, " +
                        "and you have to enable them again.",
                    style = MaterialTheme.typography.bodyMedium
                )
                Text(
                    "These settings stop it. Names vary by phone brand:",
                    style = MaterialTheme.typography.titleSmall
                )
                Text("1. Battery optimization: set Automata to Not optimized / Unrestricted.")
                Text("2. Auto-start / Autolaunch: allow it for Automata (Xiaomi, Oppo, Vivo, ZTE and similar).")
                Text("3. Recent apps: open the recents screen and lock Automata so it is not cleared.")
                Text(
                    "The button below opens the battery setting directly. The others are in " +
                        "your phone's Settings, usually under Battery or Apps.",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
        },
        confirmButton = {
            TextButton(onClick = onOpenBatterySettings) {
                Text("Open battery settings")
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) {
                Text("Close")
            }
        }
    )
}

@Composable
private fun SectionHeader(title: String) {
    Text(
        text = title,
        style = MaterialTheme.typography.titleMedium,
        color = MaterialTheme.colorScheme.primary,
        modifier = Modifier.padding(top = 20.dp, bottom = 8.dp)
    )
}

@Composable
private fun SettingsDivider() {
    HorizontalDivider(modifier = Modifier.padding(vertical = 4.dp))
}

@Composable
private fun SettingsToggle(
    title: String,
    description: String,
    checked: Boolean,
    onCheckedChange: (Boolean) -> Unit
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clickable { onCheckedChange(!checked) }
            .padding(vertical = 12.dp),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically
    ) {
        Column(modifier = Modifier.weight(1f).padding(end = 16.dp)) {
            Text(title, style = MaterialTheme.typography.bodyLarge)
            Text(
                description,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
        }
        Switch(
            checked = checked,
            onCheckedChange = onCheckedChange
        )
    }
}

@Composable
private fun SettingsClickable(
    title: String,
    description: String,
    enabled: Boolean = true,
    onClick: () -> Unit
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .then(if (enabled) Modifier.clickable(onClick = onClick) else Modifier)
            .padding(vertical = 12.dp),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically
    ) {
        Column(modifier = Modifier.weight(1f)) {
            Text(
                title,
                style = MaterialTheme.typography.bodyLarge,
                color = if (enabled) MaterialTheme.colorScheme.onSurface
                else MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.5f)
            )
            Text(
                description,
                style = MaterialTheme.typography.bodySmall,
                color = if (enabled) MaterialTheme.colorScheme.onSurfaceVariant
                else MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.5f)
            )
        }
    }
}

@Composable
private fun DefaultDecisionModeSelector(
    currentMode: DecisionMode,
    onModeChange: (DecisionMode) -> Unit
) {
    Column(modifier = Modifier.padding(vertical = 12.dp)) {
        Text("Default decision mode", style = MaterialTheme.typography.bodyLarge)
        Text(
            "Pre-selected mode when creating new tasks",
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant
        )
        Spacer(modifier = Modifier.height(8.dp))
        DecisionMode.entries.forEach { mode ->
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .clickable { onModeChange(mode) }
                    .padding(vertical = 4.dp),
                verticalAlignment = Alignment.Top
            ) {
                RadioButton(
                    selected = currentMode == mode,
                    onClick = { onModeChange(mode) }
                )
                Column(modifier = Modifier.padding(start = 8.dp, top = 12.dp)) {
                    Text(
                        text = decisionModeLabel(mode),
                        style = MaterialTheme.typography.bodyMedium
                    )
                    Text(
                        text = decisionModeSubtitle(mode),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
            }
        }
    }
}

internal fun decisionModeLabel(mode: DecisionMode): String = when (mode) {
    DecisionMode.CHEAPEST -> "Cheapest price"
    DecisionMode.FASTEST -> "Shortest ETA"
    DecisionMode.RACE -> "Race"
}

internal fun decisionModeSubtitle(mode: DecisionMode): String = when (mode) {
    DecisionMode.CHEAPEST -> "Compares fares across apps and books the lower one."
    DecisionMode.FASTEST -> "Compares predicted wait times and books the faster one."
    DecisionMode.RACE -> "Books both apps. First driver match wins; the other is auto-cancelled."
}

@Composable
private fun PreferredAppSelector(
    currentApp: RideApp,
    onAppChange: (RideApp) -> Unit
) {
    Column(modifier = Modifier.padding(vertical = 12.dp)) {
        Text("Preferred app", style = MaterialTheme.typography.bodyLarge)
        Text(
            "Used as tiebreaker when both price and ETA are the same",
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant
        )
        Spacer(modifier = Modifier.height(8.dp))
        RideApp.entries.forEach { app ->
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .clickable { onAppChange(app) }
                    .padding(vertical = 4.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                RadioButton(
                    selected = currentApp == app,
                    onClick = { onAppChange(app) }
                )
                Text(
                    text = app.displayName,
                    style = MaterialTheme.typography.bodyMedium,
                    modifier = Modifier.padding(start = 8.dp)
                )
            }
        }
    }
}

@Composable
private fun MapProviderSelector(
    currentProvider: MapProvider,
    onProviderChange: (MapProvider) -> Unit
) {
    Column(modifier = Modifier.padding(vertical = 12.dp)) {
        Text("Map provider", style = MaterialTheme.typography.bodyLarge)
        Text(
            "Used for picking locations on the map",
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant
        )
        Spacer(modifier = Modifier.height(8.dp))
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .clickable { onProviderChange(MapProvider.OPENSTREETMAP) }
                .padding(vertical = 4.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            RadioButton(
                selected = currentProvider == MapProvider.OPENSTREETMAP,
                onClick = { onProviderChange(MapProvider.OPENSTREETMAP) }
            )
            Column(modifier = Modifier.padding(start = 8.dp)) {
                Text("OpenStreetMap", style = MaterialTheme.typography.bodyMedium)
                Text(
                    "No API key required",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
        }
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .clickable { onProviderChange(MapProvider.GOOGLE_MAPS) }
                .padding(vertical = 4.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            RadioButton(
                selected = currentProvider == MapProvider.GOOGLE_MAPS,
                onClick = { onProviderChange(MapProvider.GOOGLE_MAPS) }
            )
            Column(modifier = Modifier.padding(start = 8.dp)) {
                Text("Google Maps", style = MaterialTheme.typography.bodyMedium)
                Text(
                    "Requires your own API key",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
        }
    }
}

@Composable
private fun GoogleMapsApiKeyInput(
    apiKey: String,
    onApiKeyChange: (String) -> Unit
) {
    var showHelpDialog by remember { mutableStateOf(false) }
    var showTestDialog by remember { mutableStateOf(false) }
    // Edits stay local until Save. Keying on the stored value resets the
    // draft (and hides the Save button) once the save lands.
    var draft by remember(apiKey) { mutableStateOf(apiKey) }
    var justSaved by remember { mutableStateOf(false) }
    val isDirty = draft.trim() != apiKey

    Column(modifier = Modifier.padding(vertical = 8.dp)) {
        OutlinedTextField(
            value = draft,
            onValueChange = {
                draft = it
                justSaved = false
            },
            label = { Text("Google Maps API Key") },
            placeholder = { Text("Paste your API key here") },
            modifier = Modifier.fillMaxWidth(),
            singleLine = true,
            supportingText = when {
                isDirty -> ({ Text("Not saved yet") })
                justSaved -> ({ Text("Key saved") })
                else -> null
            },
            trailingIcon = {
                IconButton(onClick = { showHelpDialog = true }) {
                    Icon(
                        Icons.AutoMirrored.Filled.HelpOutline,
                        contentDescription = "How to get an API key"
                    )
                }
            }
        )
        Row(
            modifier = Modifier.padding(top = 8.dp),
            horizontalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            if (isDirty) {
                Button(onClick = {
                    onApiKeyChange(draft.trim())
                    justSaved = true
                }) {
                    Text("Save")
                }
            }
            OutlinedButton(
                onClick = { showTestDialog = true },
                enabled = draft.isNotBlank()
            ) {
                Text("Test key")
            }
        }
    }

    if (showTestDialog) {
        ApiKeyTestDialog(
            apiKey = draft.trim(),
            onDismiss = { showTestDialog = false }
        )
    }

    if (showHelpDialog) {
        AlertDialog(
            onDismissRequest = { showHelpDialog = false },
            title = { Text("How to get a Google Maps API key") },
            text = {
                Column(
                    verticalArrangement = Arrangement.spacedBy(6.dp),
                    modifier = Modifier.verticalScroll(rememberScrollState())
                ) {
                    Text(
                        "Create a project & API key",
                        style = MaterialTheme.typography.titleSmall
                    )
                    Text("1. Go to console.cloud.google.com")
                    Text("2. Create a new project (or select an existing one)")
                    Text("3. Go to Billing and link a billing account (required, but you get \$200/month free credit)")
                    Text("4. Go to APIs & Services > Credentials")
                    Text("5. Click + Create Credentials > API Key")
                    Text("6. Copy the key and paste it here")

                    Spacer(modifier = Modifier.height(4.dp))
                    Text(
                        "Enable required APIs",
                        style = MaterialTheme.typography.titleSmall
                    )
                    Text("7. Go to APIs & Services > Library")
                    Text("8. Search and enable: Maps JavaScript API")
                    Text("9. Search and enable: Places API")
                    Text(
                        "Both are needed: Maps JavaScript API renders the map, Places API powers location search.",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )

                    Spacer(modifier = Modifier.height(4.dp))
                    Text(
                        "Configure API key restrictions",
                        style = MaterialTheme.typography.titleSmall
                    )
                    Text("10. Go to APIs & Services > Credentials and click your API key")
                    Text("11. Under Application restrictions, select Don't restrict key (recommended for this app)")
                    Text("12. Under API restrictions, select Restrict key and check only Maps JavaScript API and Places API")
                    Text(
                        "Do NOT set Application restrictions to \"Android apps\". The map runs inside a WebView, which won't match Android app restrictions.",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.error
                    )

                    Spacer(modifier = Modifier.height(4.dp))
                    Text(
                        "Free tier: \$200/month credit covers ~28,000 map loads and ~70,000 place searches. Changes to key restrictions may take up to 5 minutes to take effect.",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
            },
            confirmButton = {
                TextButton(onClick = { showHelpDialog = false }) {
                    Text("Got it")
                }
            }
        )
    }
}

private enum class KeyTestStatus { PENDING, OK, FAILED }

/**
 * Loads a tiny live map with the given key and reports whether the two APIs
 * the app needs actually work: Maps JavaScript API (map tiles render) and
 * Places API (one autocomplete query succeeds). Uses the same WebView + JS
 * setup as the real map picker, so a passing test means the picker will work.
 */
@SuppressLint("SetJavaScriptEnabled")
@Composable
private fun ApiKeyTestDialog(
    apiKey: String,
    onDismiss: () -> Unit
) {
    var mapStatus by remember { mutableStateOf(KeyTestStatus.PENDING) }
    var placesStatus by remember { mutableStateOf(KeyTestStatus.PENDING) }
    var failureHint by remember { mutableStateOf<String?>(null) }

    // Never spin forever: whatever has not reported in 20s is a failure.
    LaunchedEffect(Unit) {
        delay(20_000)
        if (mapStatus == KeyTestStatus.PENDING) {
            mapStatus = KeyTestStatus.FAILED
            if (failureHint == null) {
                failureHint = "Timed out. Check your internet connection and the key."
            }
        }
        if (placesStatus == KeyTestStatus.PENDING) {
            placesStatus = KeyTestStatus.FAILED
        }
    }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Testing API key") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                AndroidView(
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(150.dp)
                        .clip(RoundedCornerShape(12.dp)),
                    factory = { ctx ->
                        WebView(ctx).apply {
                            settings.javaScriptEnabled = true
                            settings.domStorageEnabled = true
                            settings.mixedContentMode = android.webkit.WebSettings.MIXED_CONTENT_NEVER_ALLOW
                            settings.allowContentAccess = false
                            settings.allowFileAccess = false
                            settings.allowFileAccessFromFileURLs = false
                            settings.allowUniversalAccessFromFileURLs = false

                            addJavascriptInterface(object {
                                @JavascriptInterface
                                fun onMapOk() {
                                    mapStatus = KeyTestStatus.OK
                                }

                                @JavascriptInterface
                                fun onAuthFail() {
                                    mapStatus = KeyTestStatus.FAILED
                                    placesStatus = KeyTestStatus.FAILED
                                    failureHint = "Google rejected this key. Check the key and make sure " +
                                        "Maps JavaScript API is enabled. New keys and restriction " +
                                        "changes can take a few minutes to activate."
                                }

                                @JavascriptInterface
                                fun onPlacesResult(status: String, ok: Boolean) {
                                    placesStatus = if (ok) KeyTestStatus.OK else KeyTestStatus.FAILED
                                    if (!ok && failureHint == null) {
                                        failureHint = if (status == "REQUEST_DENIED") {
                                            "Places API is not enabled for this key. Enable it in Google Cloud Console."
                                        } else {
                                            "Search test failed: $status"
                                        }
                                    }
                                }

                                @JavascriptInterface
                                fun onScriptError() {
                                    mapStatus = KeyTestStatus.FAILED
                                    placesStatus = KeyTestStatus.FAILED
                                    if (failureHint == null) {
                                        failureHint = "Could not load Google Maps. Check your internet connection."
                                    }
                                }
                            }, "Android")

                            webChromeClient = object : android.webkit.WebChromeClient() {
                                override fun onConsoleMessage(msg: android.webkit.ConsoleMessage?): Boolean {
                                    android.util.Log.d("ApiKeyTest", "JS: ${msg?.message()} [${msg?.sourceId()}:${msg?.lineNumber()}]")
                                    return true
                                }
                            }
                            webViewClient = object : android.webkit.WebViewClient() {
                                override fun onReceivedError(
                                    view: WebView?,
                                    request: android.webkit.WebResourceRequest?,
                                    error: android.webkit.WebResourceError?
                                ) {
                                    android.util.Log.e("ApiKeyTest", "WebView error: ${error?.description} (${error?.errorCode}), url=${request?.url}")
                                }
                            }

                            loadDataWithBaseURL(
                                "https://maps.googleapis.com",
                                buildKeyTestHtml(apiKey),
                                "text/html", "UTF-8", null
                            )
                        }
                    },
                    onRelease = { it.destroy() }
                )

                KeyTestStatusRow("Map (Maps JavaScript API)", mapStatus)
                KeyTestStatusRow("Search (Places API)", placesStatus)

                if (mapStatus == KeyTestStatus.OK && placesStatus == KeyTestStatus.OK) {
                    Text(
                        "Key works. You are good to go.",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.primary
                    )
                }
                failureHint?.let {
                    Text(
                        it,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.error
                    )
                }
            }
        },
        confirmButton = {
            TextButton(onClick = onDismiss) {
                Text("Done")
            }
        }
    )
}

@Composable
private fun KeyTestStatusRow(label: String, status: KeyTestStatus) {
    Row(
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp)
    ) {
        when (status) {
            KeyTestStatus.PENDING -> CircularProgressIndicator(
                modifier = Modifier.size(16.dp),
                strokeWidth = 2.dp
            )
            KeyTestStatus.OK -> Icon(
                Icons.Default.Check,
                contentDescription = "Working",
                modifier = Modifier.size(18.dp),
                tint = MaterialTheme.colorScheme.primary
            )
            KeyTestStatus.FAILED -> Icon(
                Icons.Default.Close,
                contentDescription = "Failed",
                modifier = Modifier.size(18.dp),
                tint = MaterialTheme.colorScheme.error
            )
        }
        Text(label, style = MaterialTheme.typography.bodyMedium)
    }
}

private fun buildKeyTestHtml(apiKey: String): String {
    // API keys are alphanumeric plus _ and -; strip anything else before
    // interpolating into HTML.
    val safeKey = apiKey.filter { it.isLetterOrDigit() || it == '_' || it == '-' }
    return """
<!DOCTYPE html>
<html>
<head>
<meta name="viewport" content="width=device-width, initial-scale=1.0">
<style>html, body { width: 100%; height: 100%; margin: 0; padding: 0; }</style>
</head>
<body>
<div id="map"></div>
<script>
  // Google calls this global when the key is invalid or unauthorized
  window.gm_authFailure = function() { Android.onAuthFail(); };
  var mapReported = false;

  function initTest() {
    // Places does not need a rendered map; test it right away so the two
    // status rows are independent signals.
    testPlaces();
    buildMapWhenSized(0);
  }

  // The WebView loads this page before the dialog lays it out, so the
  // viewport can be 0x0 at first. Constructing the map into a 0-height div
  // renders nothing and tilesloaded never fires (the white-square bug).
  // Poll until the viewport has a real size, then size the div in explicit
  // pixels, same as the main picker page does.
  function buildMapWhenSized(attempt) {
    var w = window.innerWidth, h = window.innerHeight;
    if ((w < 10 || h < 10) && attempt < 100) {
      setTimeout(function() { buildMapWhenSized(attempt + 1); }, 100);
      return;
    }
    try {
      var mapDiv = document.getElementById('map');
      mapDiv.style.width = w + 'px';
      mapDiv.style.height = h + 'px';
      var map = new google.maps.Map(mapDiv, {
        center: { lat: 6.9271, lng: 79.8612 },
        zoom: 12,
        disableDefaultUI: true,
        gestureHandling: 'none'
      });
      var mapOk = function() {
        if (mapReported) return;
        mapReported = true;
        Android.onMapOk();
      };
      // idle fires more reliably than tilesloaded in small WebViews;
      // accept whichever comes first
      google.maps.event.addListenerOnce(map, 'tilesloaded', mapOk);
      google.maps.event.addListenerOnce(map, 'idle', mapOk);
    } catch (e) {
      console.log('KEYTEST map error: ' + e.message);
      Android.onScriptError();
    }
  }

  function testPlaces() {
    try {
      var svc = new google.maps.places.AutocompleteService();
      svc.getPlacePredictions({ input: 'Colombo' }, function(predictions, status) {
        Android.onPlacesResult(String(status), status === 'OK' || status === 'ZERO_RESULTS');
      });
    } catch (e) {
      console.log('KEYTEST places error: ' + e.message);
      Android.onPlacesResult('EXCEPTION', false);
    }
  }
</script>
<script src="https://maps.googleapis.com/maps/api/js?key=$safeKey&libraries=places&callback=initTest"
        onerror="Android.onScriptError()"></script>
</body>
</html>
""".trimIndent()
}

@Composable
private fun OverlayDurationDialog(
    currentSeconds: Int,
    onDismiss: () -> Unit,
    onSelect: (Int) -> Unit
) {
    val options = listOf(5, 8, 12, 15)

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Overlay Duration") },
        text = {
            Column {
                options.forEach { seconds ->
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clickable { onSelect(seconds) }
                            .padding(vertical = 8.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        RadioButton(
                            selected = currentSeconds == seconds,
                            onClick = { onSelect(seconds) }
                        )
                        Text(
                            text = "$seconds seconds",
                            style = MaterialTheme.typography.bodyLarge,
                            modifier = Modifier.padding(start = 12.dp)
                        )
                    }
                }
            }
        },
        confirmButton = {
            TextButton(onClick = onDismiss) {
                Text("Cancel")
            }
        }
    )
}
