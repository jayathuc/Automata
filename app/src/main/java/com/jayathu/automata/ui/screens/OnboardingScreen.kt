package com.jayathu.automata.ui.screens

import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.animateDpAsState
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
import androidx.compose.foundation.pager.HorizontalPager
import androidx.compose.foundation.pager.rememberPagerState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.background
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.DirectionsBike
import androidx.compose.material.icons.filled.Bolt
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.Security
import androidx.compose.material.icons.filled.WarningAmber
import androidx.compose.material3.Button
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.launch

private data class OnboardingPage(
    val icon: ImageVector,
    val title: String,
    val body: String
)

private val onboardingPages = listOf(
    OnboardingPage(
        icon = Icons.AutoMirrored.Filled.DirectionsBike,
        title = "Welcome to Automata",
        body = "Automata books PickMe and Uber for you and picks the best ride, " +
            "so you don't have to open both apps and compare fares yourself."
    ),
    OnboardingPage(
        icon = Icons.Default.Bolt,
        title = "Three ways to ride",
        body = "Cheapest books the app with the lower fare.\n\n" +
            "Fastest books the app with the shorter pickup ETA.\n\n" +
            "Race books BOTH apps, keeps whichever confirms a driver first, " +
            "and automatically cancels the other."
    ),
    OnboardingPage(
        icon = Icons.Default.Security,
        title = "Two permissions, and why",
        body = "Accessibility lets Automata read the ride screens and tap the " +
            "buttons for you. Nothing is sent anywhere; it all stays on your phone.\n\n" +
            "Notification access is only used in Race mode, so Automata can tell " +
            "which app got you a driver first.\n\n" +
            "Toggle greyed out with a \"Restricted setting\" message? Android " +
            "blocks these for sideloaded apps at first. Open Settings > Apps > " +
            "Automata, tap the three-dot menu, and choose Allow restricted settings."
    ),
    OnboardingPage(
        icon = Icons.Default.PlayArrow,
        title = "Running a task",
        body = "Create a task with your pickup, destination and a mode, then tap the " +
            "▶ button.\n\n" +
            "While it runs, don't touch the screen. Automata is driving. " +
            "Need to stop? Use the floating stop button that appears on top."
    ),
    OnboardingPage(
        icon = Icons.Default.WarningAmber,
        title = "Good to know",
        body = "Automata is a personal-use tool. It isn't affiliated with Uber or " +
            "PickMe and may conflict with their terms of service.\n\n" +
            "Automated taps place REAL bookings. Keep an eye on your first few " +
            "runs until you trust it."
    )
)

/**
 * First-launch (and re-openable) onboarding guide. A swipeable pager that
 * explains what Automata does, the three modes, the permissions it needs and
 * why, how to run a task, and the dos/don'ts.
 *
 * @param onFinish called when the user finishes/dismisses the guide. On first
 *   launch this persists the seen-flag and navigates to the dashboard; when
 *   opened from Settings it simply pops back.
 * @param finishLabel text for the final-page button ("Get started" on first
 *   launch, "Done" when re-opened from Settings).
 * @param onSkip optional — shows a "Skip" text button in the top-right. Null
 *   hides it (used when re-opened from Settings, where there's a back arrow).
 */
@Composable
fun OnboardingScreen(
    onFinish: () -> Unit,
    finishLabel: String = "Get started",
    onSkip: (() -> Unit)? = null
) {
    val pagerState = rememberPagerState(pageCount = { onboardingPages.size })
    val scope = rememberCoroutineScope()
    val isLastPage = pagerState.currentPage == onboardingPages.lastIndex

    Scaffold { padding ->
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(padding)
        ) {
            // Skip (top-right) — only on first launch.
            if (onSkip != null) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.End
                ) {
                    TextButton(onClick = onSkip) {
                        Text("Skip")
                    }
                }
            } else {
                Spacer(modifier = Modifier.height(16.dp))
            }

            HorizontalPager(
                state = pagerState,
                modifier = Modifier
                    .weight(1f)
                    .fillMaxWidth()
            ) { pageIndex ->
                OnboardingPageContent(page = onboardingPages[pageIndex])
            }

            // Page indicator dots.
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(vertical = 16.dp),
                horizontalArrangement = Arrangement.Center,
                verticalAlignment = Alignment.CenterVertically
            ) {
                repeat(onboardingPages.size) { index ->
                    val selected = index == pagerState.currentPage
                    val dotWidth by animateDpAsState(
                        targetValue = if (selected) 24.dp else 8.dp,
                        label = "dotWidth"
                    )
                    val dotColor by animateColorAsState(
                        targetValue = if (selected)
                            MaterialTheme.colorScheme.primary
                        else
                            MaterialTheme.colorScheme.surfaceVariant,
                        label = "dotColor"
                    )
                    Box(
                        modifier = Modifier
                            .padding(horizontal = 4.dp)
                            .height(8.dp)
                            .width(dotWidth)
                            .background(dotColor, CircleShape)
                    )
                }
            }

            // Navigation buttons.
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 24.dp)
                    .padding(bottom = 24.dp),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                TextButton(
                    onClick = {
                        scope.launch {
                            pagerState.animateScrollToPage(pagerState.currentPage - 1)
                        }
                    },
                    enabled = pagerState.currentPage > 0
                ) {
                    Text("Back")
                }

                Button(
                    onClick = {
                        if (isLastPage) {
                            onFinish()
                        } else {
                            scope.launch {
                                pagerState.animateScrollToPage(pagerState.currentPage + 1)
                            }
                        }
                    }
                ) {
                    Text(if (isLastPage) finishLabel else "Next")
                }
            }
        }
    }
}

@Composable
private fun OnboardingPageContent(page: OnboardingPage) {
    Column(
        modifier = Modifier
            .fillMaxSize()
            .padding(horizontal = 32.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.Center
    ) {
        Box(
            modifier = Modifier
                .size(120.dp)
                .background(
                    MaterialTheme.colorScheme.primaryContainer,
                    RoundedCornerShape(28.dp)
                ),
            contentAlignment = Alignment.Center
        ) {
            Icon(
                imageVector = page.icon,
                contentDescription = null,
                modifier = Modifier.size(56.dp),
                tint = MaterialTheme.colorScheme.onPrimaryContainer
            )
        }
        Spacer(modifier = Modifier.height(40.dp))
        Text(
            text = page.title,
            style = MaterialTheme.typography.headlineSmall,
            color = MaterialTheme.colorScheme.onSurface,
            textAlign = TextAlign.Center
        )
        Spacer(modifier = Modifier.height(16.dp))
        Text(
            text = page.body,
            style = MaterialTheme.typography.bodyLarge,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            textAlign = TextAlign.Center
        )
    }
}
