package com.jayathu.automata

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.core.splashscreen.SplashScreen.Companion.installSplashScreen
import androidx.core.content.ContextCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LifecycleEventEffect
import androidx.lifecycle.viewmodel.compose.viewModel
import androidx.navigation.compose.rememberNavController
import com.jayathu.automata.ui.MainViewModel
import com.jayathu.automata.ui.navigation.AutomataNavGraph
import com.jayathu.automata.ui.theme.AutomataTheme

class MainActivity : ComponentActivity() {

    companion object {
        // Set by the failure notification's "Report" action
        const val EXTRA_OPEN_REPORT = "open_report"
    }

    private val notificationPermissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { /* granted or denied — notifications are non-critical */ }

    // Compose reads this; bumping the counter re-triggers navigation when a
    // new report intent arrives while the activity is already open
    private var openReportSignal by mutableStateOf(0)

    override fun onCreate(savedInstanceState: Bundle?) {
        installSplashScreen()
        super.onCreate(savedInstanceState)
        requestNotificationPermission()
        enableEdgeToEdge()
        consumeReportIntent(intent)
        setContent {
            AutomataTheme {
                val navController = rememberNavController()
                val viewModel: MainViewModel = viewModel()
                // Re-check on every resume, not just first composition. Users
                // return here from system Settings after toggling a permission,
                // and some OEM builds never fire the listener bind signal that
                // would otherwise refresh the dashboard banners.
                LifecycleEventEffect(Lifecycle.Event.ON_RESUME) {
                    viewModel.checkAccessibility()
                    viewModel.checkNotificationAccess()
                    viewModel.checkBatteryOptimization()
                }
                AutomataNavGraph(
                    navController = navController,
                    viewModel = viewModel,
                    openReportSignal = openReportSignal
                )
            }
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        consumeReportIntent(intent)
    }

    private fun consumeReportIntent(intent: Intent?) {
        if (intent?.getBooleanExtra(EXTRA_OPEN_REPORT, false) == true) {
            intent.removeExtra(EXTRA_OPEN_REPORT)
            openReportSignal++
        }
    }

    private fun requestNotificationPermission() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            if (ContextCompat.checkSelfPermission(
                    this,
                    Manifest.permission.POST_NOTIFICATIONS
                ) != PackageManager.PERMISSION_GRANTED
            ) {
                notificationPermissionLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
            }
        }
    }
}
