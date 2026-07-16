package com.jayathu.automata.ui.screens

import android.content.ActivityNotFoundException
import android.content.ClipData
import android.content.Intent
import android.graphics.BitmapFactory
import android.net.Uri
import android.widget.Toast
import androidx.compose.foundation.Image
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.automirrored.filled.Send
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.Checkbox
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.core.content.FileProvider
import com.jayathu.automata.diagnostics.DiagnosticsCollector
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

private const val DEVELOPER_EMAIL = "automata.reports@gmail.com"

/**
 * Lets the user describe a problem and send it to the developer together
 * with diagnostics from the last run. Everything is opt-out per attachment
 * and nothing is sent without the user going through the share sheet.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun ReportProblemScreen(
    onBack: () -> Unit
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()

    var description by rememberSaveable { mutableStateOf("") }
    var includeTrace by rememberSaveable { mutableStateOf(true) }
    var includeLogcat by rememberSaveable { mutableStateOf(true) }
    var includeScreenshot by rememberSaveable { mutableStateOf(true) }
    var includeUiDump by rememberSaveable { mutableStateOf(true) }
    var isBuilding by remember { mutableStateOf(false) }

    // What the last run left behind
    var runSummary by remember { mutableStateOf<String?>(null) }
    var hasTrace by remember { mutableStateOf(false) }
    var hasLogcat by remember { mutableStateOf(false) }
    var hasUiDump by remember { mutableStateOf(false) }
    var screenshotPreview by remember { mutableStateOf<ImageBitmap?>(null) }

    LaunchedEffect(Unit) {
        withContext(Dispatchers.IO) {
            runSummary = DiagnosticsCollector.lastRunSummary(context)
            hasTrace = DiagnosticsCollector.traceFile(context).exists()
            hasLogcat = DiagnosticsCollector.logcatFile(context).exists()
            hasUiDump = DiagnosticsCollector.uiDumpFile(context).exists()
            val shotFile = DiagnosticsCollector.screenshotFile(context)
            if (shotFile.exists()) {
                // Downsample: the preview thumbnail doesn't need full resolution
                val opts = BitmapFactory.Options().apply { inSampleSize = 4 }
                screenshotPreview = BitmapFactory.decodeFile(shotFile.absolutePath, opts)?.asImageBitmap()
            }
        }
    }

    val hasAnyAttachment = hasTrace || hasLogcat || hasUiDump || screenshotPreview != null

    fun send() {
        scope.launch {
            isBuilding = true
            try {
                val attach = hasAnyAttachment &&
                    (includeTrace || includeLogcat || includeScreenshot || includeUiDump)
                val intent = Intent(Intent.ACTION_SEND).apply {
                    // Restrict resolution to email apps only: the selector
                    // makes Android match against mailto: handlers while the
                    // outer ACTION_SEND still carries the zip attachment
                    selector = Intent(Intent.ACTION_SENDTO, Uri.parse("mailto:"))
                    putExtra(Intent.EXTRA_EMAIL, arrayOf(DEVELOPER_EMAIL))
                    putExtra(Intent.EXTRA_SUBJECT, "Automata problem report")
                    putExtra(
                        Intent.EXTRA_TEXT,
                        buildString {
                            appendLine(description.ifBlank { "(no description provided)" })
                            runSummary?.let {
                                appendLine()
                                appendLine("Last run:")
                                appendLine(it)
                            }
                        }
                    )
                    if (attach) {
                        val zip = withContext(Dispatchers.IO) {
                            DiagnosticsCollector.buildReportZip(
                                context,
                                userDescription = description,
                                includeTrace = includeTrace && hasTrace,
                                includeLogcat = includeLogcat && hasLogcat,
                                includeScreenshot = includeScreenshot && screenshotPreview != null,
                                includeUiDump = includeUiDump && hasUiDump
                            )
                        }
                        val uri = FileProvider.getUriForFile(
                            context, "${context.packageName}.fileprovider", zip
                        )
                        putExtra(Intent.EXTRA_STREAM, uri)
                        // ClipData makes the URI grant survive the chooser
                        // when resolution goes through the selector
                        clipData = ClipData.newRawUri("report", uri)
                        addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                    }
                }
                try {
                    context.startActivity(Intent.createChooser(intent, "Send report by email"))
                } catch (_: ActivityNotFoundException) {
                    Toast.makeText(
                        context,
                        "No email app found. Install an email app to send reports.",
                        Toast.LENGTH_LONG
                    ).show()
                }
            } finally {
                isBuilding = false
            }
        }
    }

    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text("Report a Problem") },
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
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(padding)
                .padding(16.dp)
                .verticalScroll(rememberScrollState()),
            verticalArrangement = Arrangement.spacedBy(16.dp)
        ) {
            runSummary?.let { summary ->
                Card(
                    colors = CardDefaults.cardColors(
                        containerColor = MaterialTheme.colorScheme.surfaceVariant
                    )
                ) {
                    Column(modifier = Modifier.padding(12.dp)) {
                        Text(
                            "Last run",
                            style = MaterialTheme.typography.labelLarge,
                            color = MaterialTheme.colorScheme.primary
                        )
                        Spacer(modifier = Modifier.height(4.dp))
                        Text(
                            summary,
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                }
            }

            OutlinedTextField(
                value = description,
                onValueChange = { description = it },
                label = { Text("What went wrong?") },
                placeholder = { Text("e.g., The script stopped on the Uber ride selection screen") },
                modifier = Modifier
                    .fillMaxWidth()
                    .heightIn(min = 120.dp)
            )

            if (hasAnyAttachment) {
                Text("Attach from the last run", style = MaterialTheme.typography.titleMedium)

                if (hasTrace) {
                    AttachmentRow(
                        label = "Step trace",
                        detail = "Which steps ran and where it stopped",
                        checked = includeTrace,
                        onCheckedChange = { includeTrace = it }
                    )
                }
                if (hasLogcat) {
                    AttachmentRow(
                        label = "App log",
                        detail = "Technical log of the run",
                        checked = includeLogcat,
                        onCheckedChange = { includeLogcat = it }
                    )
                }
                if (hasUiDump) {
                    AttachmentRow(
                        label = "Screen structure",
                        detail = "Layout of the screen where it failed",
                        checked = includeUiDump,
                        onCheckedChange = { includeUiDump = it }
                    )
                }
                screenshotPreview?.let { preview ->
                    AttachmentRow(
                        label = "Screenshot at failure",
                        detail = "The app screen at the moment it failed",
                        checked = includeScreenshot,
                        onCheckedChange = { includeScreenshot = it }
                    )
                    if (includeScreenshot) {
                        Image(
                            bitmap = preview,
                            contentDescription = "Failure screenshot preview",
                            contentScale = ContentScale.FillWidth,
                            modifier = Modifier
                                .fillMaxWidth()
                                .clip(RoundedCornerShape(12.dp))
                        )
                    }
                }

                Text(
                    "Attachments can contain pickup and destination addresses and " +
                        "prices from the ride apps. Review before sending; untick " +
                        "anything you would rather keep private.",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            } else {
                Text(
                    "No diagnostics from a previous run were found. Your written " +
                        "description will be sent on its own.",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }

            Button(
                onClick = { send() },
                modifier = Modifier.fillMaxWidth(),
                enabled = !isBuilding && (description.isNotBlank() || hasAnyAttachment)
            ) {
                if (isBuilding) {
                    CircularProgressIndicator(
                        modifier = Modifier.height(20.dp),
                        strokeWidth = 2.dp
                    )
                } else {
                    Icon(
                        Icons.AutoMirrored.Filled.Send,
                        contentDescription = null,
                        modifier = Modifier.padding(end = 8.dp)
                    )
                    Text("Send report")
                }
            }
        }
    }
}

@Composable
private fun AttachmentRow(
    label: String,
    detail: String,
    checked: Boolean,
    onCheckedChange: (Boolean) -> Unit
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clickable { onCheckedChange(!checked) },
        verticalAlignment = Alignment.CenterVertically
    ) {
        Checkbox(checked = checked, onCheckedChange = onCheckedChange)
        Column(modifier = Modifier.padding(start = 4.dp)) {
            Text(label, style = MaterialTheme.typography.bodyMedium)
            Text(
                detail,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
        }
    }
}
