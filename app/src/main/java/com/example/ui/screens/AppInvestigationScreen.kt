package com.example.ui.screens

import android.content.ActivityNotFoundException
import android.content.Intent
import android.net.Uri
import android.provider.Settings
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.AutoAwesome
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.ErrorOutline
import androidx.compose.material.icons.filled.ExpandLess
import androidx.compose.material.icons.filled.ExpandMore
import androidx.compose.material.icons.filled.Extension
import androidx.compose.material.icons.filled.Info
import androidx.compose.material.icons.filled.Lightbulb
import androidx.compose.material.icons.filled.OpenInNew
import androidx.compose.material.icons.filled.Policy
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.Security
import androidx.compose.material.icons.filled.Share
import androidx.compose.material.icons.filled.Shield
import androidx.compose.material.icons.filled.Verified
import androidx.compose.material3.AssistChip
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.PrimaryScrollableTabRow
import androidx.compose.material3.Surface
import androidx.compose.material3.Tab
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.example.model.AiFinding
import com.example.model.AppInfo
import com.example.model.EvidenceItem
import com.example.model.PrivacyReport
import com.example.ui.components.AppIconAvatar
import com.example.ui.components.EvidenceItemCard
import com.example.ui.components.SeverityBadge
import com.example.ui.components.formatScanTimestamp
import com.example.ui.viewmodel.AiSummaryUiState
import com.example.ui.viewmodel.SafePrivyUiState

private const val SAMPLE_NO_DATA_SHARED_POLICY =
    "We do not collect personal data or share information with third parties. All app features operate locally without selling or transferring user identifiers."

private const val SAMPLE_AD_SUPPORTED_POLICY =
    "We collect coarse location, device identifiers, and usage analytics to personalize content and serve advertisements through third-party ad partners such as Google AdMob and Mixpanel."

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun AppInvestigationScreen(
    uiState: SafePrivyUiState,
    onBack: () -> Unit,
    onGenerateAiSummary: () -> Unit,
    onDismissAiError: () -> Unit,
    onPolicyInputChange: (String) -> Unit,
    onAnalyzePolicy: () -> Unit,
    onRequestAppIcon: (String) -> Unit,
    onShowMessage: (String) -> Unit,
    modifier: Modifier = Modifier
) {
    val app = uiState.selectedApp
    val report = uiState.selectedReport
    var selectedTab by rememberSaveable { mutableIntStateOf(0) }
    val context = LocalContext.current

    LaunchedEffect(app?.packageName) {
        app?.packageName?.let { onRequestAppIcon(it) }
    }

    fun openAndroidAppSettings(packageName: String) {
        if (app?.isDemoEntry == true) {
            onShowMessage("Demo package ($packageName) is simulated and not installed on this device.")
            return
        }
        val intent = Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS).apply {
            data = Uri.fromParts("package", packageName, null)
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        try {
            context.startActivity(intent)
        } catch (_: ActivityNotFoundException) {
            onShowMessage("Android App Settings screen is unavailable for $packageName.")
        }
    }

    fun sharePrivacyReport(currentApp: AppInfo?, currentReport: PrivacyReport) {
        val formattedText = formatShareableReportText(currentApp, currentReport)
        val sendIntent = Intent(Intent.ACTION_SEND).apply {
            type = "text/plain"
            putExtra(
                Intent.EXTRA_SUBJECT,
                "Safe Privy Report: ${currentReport.appName} (${currentReport.overallSeverity.label})"
            )
            putExtra(Intent.EXTRA_TEXT, formattedText)
        }
        val chooser = Intent.createChooser(sendIntent, "Share Safe Privy Report")
        try {
            context.startActivity(chooser)
        } catch (_: ActivityNotFoundException) {
            onShowMessage("No share target available on this device.")
        }
    }

    val tabs = listOf(
        "AI Report",
        "Permissions (${report?.permissions?.size ?: 0})",
        "Embedded SDKs (${report?.embeddedSdks?.size ?: 0})",
        "Policy Summary (${report?.policyDisclosures?.size ?: 0})"
    )

    Column(modifier = modifier.fillMaxSize()) {
        TopAppBar(
            title = {
                Text(
                    text = app?.appName ?: "App Investigation",
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
            },
            navigationIcon = {
                IconButton(
                    onClick = onBack,
                    modifier = Modifier.testTag("investigation_back_button")
                ) {
                    Icon(
                        imageVector = Icons.AutoMirrored.Filled.ArrowBack,
                        contentDescription = "Back to inventory"
                    )
                }
            },
            actions = {
                report?.let { currentReport ->
                    SeverityBadge(
                        severity = currentReport.overallSeverity,
                        modifier = Modifier.padding(end = 4.dp)
                    )
                    IconButton(
                        onClick = { sharePrivacyReport(app, currentReport) },
                        modifier = Modifier.testTag("share_report_button")
                    ) {
                        Icon(
                            imageVector = Icons.Filled.Share,
                            contentDescription = "Share privacy report"
                        )
                    }
                }
            },
            colors = TopAppBarDefaults.topAppBarColors(
                containerColor = MaterialTheme.colorScheme.surface
            )
        )

        Box(
            modifier = Modifier.fillMaxSize(),
            contentAlignment = Alignment.TopCenter
        ) {
            Column(
                modifier = Modifier
                    .fillMaxSize()
                    .widthIn(max = 680.dp)
            ) {
                if (app != null) {
                    Surface(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 16.dp, vertical = 8.dp),
                        shape = MaterialTheme.shapes.medium,
                        color = MaterialTheme.colorScheme.surfaceContainerLow,
                        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant)
                    ) {
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(14.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(12.dp)
                        ) {
                            AppIconAvatar(
                                appName = app.appName,
                                iconBitmap = uiState.appIcons[app.packageName],
                                isDemoEntry = app.isDemoEntry,
                                size = 48.dp
                            )
                            Column(modifier = Modifier.weight(1f)) {
                                Text(
                                    text = app.packageName,
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis
                                )
                                Text(
                                    text = "Version ${app.versionName} · Inspected ${formatScanTimestamp(report?.generatedAtEpochMs)}",
                                    style = MaterialTheme.typography.labelSmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant
                                )
                            }
                        }
                    }
                }

                PrimaryScrollableTabRow(
                    selectedTabIndex = selectedTab,
                    edgePadding = 16.dp,
                    modifier = Modifier.testTag("investigation_tabs")
                ) {
                    tabs.forEachIndexed { index, title ->
                        Tab(
                            selected = selectedTab == index,
                            onClick = { selectedTab = index },
                            text = {
                                Text(
                                    text = title,
                                    style = MaterialTheme.typography.labelLarge
                                )
                            },
                            modifier = Modifier.testTag("investigation_tab_$index")
                        )
                    }
                }

                if (uiState.isInspectingApp || report == null) {
                    Box(
                        modifier = Modifier.fillMaxSize(),
                        contentAlignment = Alignment.Center
                    ) {
                        Column(
                            horizontalAlignment = Alignment.CenterHorizontally,
                            verticalArrangement = Arrangement.spacedBy(12.dp)
                        ) {
                            CircularProgressIndicator()
                            Text(
                                text = "Scanning manifest & APK DEX trackers locally...",
                                style = MaterialTheme.typography.bodyMedium,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }
                    }
                } else {
                    when (selectedTab) {
                        0 -> AiPrivacyReportTab(
                            report = report,
                            aiState = uiState.aiState,
                            aiErrorBanner = uiState.aiErrorBanner,
                            onGenerateAiSummary = onGenerateAiSummary,
                            onDismissAiError = onDismissAiError,
                            onOpenAppSettings = { openAndroidAppSettings(report.packageName) }
                        )
                        1 -> EvidenceListTab(
                            items = report.permissions,
                            emptyTitle = "No Permissions Declared",
                            emptyDetail = "This package requests zero Android permissions in its manifest.",
                            emptyIcon = Icons.Filled.Security
                        )
                        2 -> EvidenceListTab(
                            items = report.embeddedSdks,
                            emptyTitle = "No Static SDK Signatures Detected",
                            emptyDetail = "No recognized advertising, attribution, analytics, or crash-reporting SDK signatures were found in DEX bytecode or manifest components.",
                            emptyIcon = Icons.Filled.Extension
                        )
                        else -> PolicySummaryTab(
                            report = report,
                            policyInput = uiState.policyInput,
                            isAnalyzingPolicy = uiState.isAnalyzingPolicy,
                            policyAnalysisError = uiState.policyAnalysisError,
                            policyAnalysisNote = uiState.policyAnalysisNote,
                            onPolicyInputChange = onPolicyInputChange,
                            onAnalyzePolicy = onAnalyzePolicy
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun AiPrivacyReportTab(
    report: PrivacyReport,
    aiState: AiSummaryUiState,
    aiErrorBanner: String?,
    onGenerateAiSummary: () -> Unit,
    onDismissAiError: () -> Unit,
    onOpenAppSettings: () -> Unit
) {
    val isBusy = aiState is AiSummaryUiState.Loading || aiState is AiSummaryUiState.Streaming

    LazyColumn(
        modifier = Modifier.fillMaxSize(),
        contentPadding = PaddingValues(16.dp),
        verticalArrangement = Arrangement.spacedBy(14.dp)
    ) {
        item {
            InspectionScopeLimitationsCard()
        }

        item {
            Button(
                onClick = onGenerateAiSummary,
                enabled = !isBusy,
                modifier = Modifier
                    .fillMaxWidth()
                    .height(50.dp)
                    .testTag("generate_ai_report_button"),
                shape = MaterialTheme.shapes.medium
            ) {
                if (isBusy) {
                    CircularProgressIndicator(
                        modifier = Modifier.size(18.dp),
                        strokeWidth = 2.dp,
                        color = MaterialTheme.colorScheme.onPrimary
                    )
                    Spacer(modifier = Modifier.width(10.dp))
                    val label = when (aiState) {
                        is AiSummaryUiState.Streaming -> "Streaming Gemini Findings (${aiState.charsReceived} chars)..."
                        is AiSummaryUiState.Loading -> "Analyzing via ${aiState.sourceLabel}..."
                        else -> "Analyzing Evidence..."
                    }
                    Text(text = label, style = MaterialTheme.typography.labelLarge)
                } else {
                    Icon(
                        imageVector = if (report.isAiGenerated) Icons.Filled.Refresh else Icons.Filled.AutoAwesome,
                        contentDescription = null,
                        modifier = Modifier.size(18.dp)
                    )
                    Spacer(modifier = Modifier.width(8.dp))
                    Text(
                        text = if (report.isAiGenerated) {
                            "Refresh Evidence-Linked AI Report"
                        } else {
                            "Generate Evidence-Linked AI Report"
                        },
                        style = MaterialTheme.typography.labelLarge
                    )
                }
            }
        }

        if (isBusy) {
            item {
                LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
            }
        }

        if (aiErrorBanner != null) {
            item {
                Surface(
                    modifier = Modifier
                        .fillMaxWidth()
                        .testTag("ai_error_banner"),
                    shape = MaterialTheme.shapes.medium,
                    color = MaterialTheme.colorScheme.errorContainer,
                    contentColor = MaterialTheme.colorScheme.onErrorContainer
                ) {
                    Row(
                        modifier = Modifier.padding(14.dp),
                        verticalAlignment = Alignment.Top,
                        horizontalArrangement = Arrangement.spacedBy(10.dp)
                    ) {
                        Icon(
                            imageVector = Icons.Filled.ErrorOutline,
                            contentDescription = "AI fallback notice",
                            modifier = Modifier.size(20.dp)
                        )
                        Column(
                            modifier = Modifier.weight(1f),
                            verticalArrangement = Arrangement.spacedBy(4.dp)
                        ) {
                            Text(
                                text = "Cloud AI Unavailable — Using Local Evidence Fallback",
                                style = MaterialTheme.typography.titleSmall
                            )
                            Text(
                                text = aiErrorBanner,
                                style = MaterialTheme.typography.bodySmall
                            )
                        }
                        IconButton(
                            onClick = onDismissAiError,
                            modifier = Modifier.testTag("dismiss_ai_error_button")
                        ) {
                            Icon(
                                imageVector = Icons.Filled.Close,
                                contentDescription = "Dismiss error banner"
                            )
                        }
                    }
                }
            }
        }

        item {
            Card(
                modifier = Modifier.fillMaxWidth(),
                shape = MaterialTheme.shapes.medium,
                colors = CardDefaults.cardColors(
                    containerColor = MaterialTheme.colorScheme.surfaceContainerLow
                ),
                border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant)
            ) {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(16.dp),
                    verticalArrangement = Arrangement.spacedBy(10.dp)
                ) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Text(
                            text = "Plain-Language Summary",
                            style = MaterialTheme.typography.titleMedium,
                            color = MaterialTheme.colorScheme.onSurface
                        )
                        Surface(
                            shape = RoundedCornerShape(999.dp),
                            color = if (report.isAiGenerated) {
                                MaterialTheme.colorScheme.primaryContainer
                            } else {
                                MaterialTheme.colorScheme.surfaceContainerHigh
                            }
                        ) {
                            Text(
                                text = if (report.isAiGenerated) "Gemini AI" else "Local Evidence",
                                style = MaterialTheme.typography.labelSmall,
                                fontWeight = FontWeight.SemiBold,
                                color = if (report.isAiGenerated) {
                                    MaterialTheme.colorScheme.onPrimaryContainer
                                } else {
                                    MaterialTheme.colorScheme.onSurfaceVariant
                                },
                                modifier = Modifier.padding(horizontal = 10.dp, vertical = 4.dp)
                            )
                        }
                    }

                    Text(
                        text = report.aiPlainLanguageSummary,
                        style = MaterialTheme.typography.bodyLarge,
                        color = MaterialTheme.colorScheme.onSurface
                    )
                }
            }
        }

        if (report.findings.isNotEmpty()) {
            item {
                Text(
                    text = "Evidence-Linked Findings (${report.findings.size})",
                    style = MaterialTheme.typography.titleLarge,
                    color = MaterialTheme.colorScheme.onBackground
                )
            }

            items(report.findings, key = { it.id }) { finding ->
                val citedItems = remember(finding.citedEvidenceIds, report) {
                    report.findEvidenceByIds(finding.citedEvidenceIds)
                }
                AiFindingCard(
                    finding = finding,
                    citedEvidence = citedItems,
                    onOpenAppSettings = onOpenAppSettings
                )
            }
        }

        if (report.aiKeyTakeaways.isNotEmpty()) {
            item {
                BulletSectionCard(
                    title = "Key Privacy Takeaways",
                    icon = Icons.Filled.Lightbulb,
                    bullets = report.aiKeyTakeaways
                )
            }
        }

        if (report.aiRecommendedActions.isNotEmpty()) {
            item {
                BulletSectionCard(
                    title = "Recommended Actions",
                    icon = Icons.Filled.CheckCircle,
                    bullets = report.aiRecommendedActions
                )
            }
        }
    }
}

@Composable
private fun InspectionScopeLimitationsCard() {
    var expanded by rememberSaveable { mutableStateOf(false) }

    Card(
        modifier = Modifier
            .fillMaxWidth()
            .clip(MaterialTheme.shapes.medium)
            .clickable { expanded = !expanded }
            .testTag("scope_limitations_card"),
        shape = MaterialTheme.shapes.medium,
        colors = CardDefaults.cardColors(
            containerColor = MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.35f)
        ),
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.primary.copy(alpha = 0.25f))
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(14.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    modifier = Modifier.weight(1f)
                ) {
                    Icon(
                        imageVector = Icons.Filled.Shield,
                        contentDescription = null,
                        tint = MaterialTheme.colorScheme.primary,
                        modifier = Modifier.size(18.dp)
                    )
                    Text(
                        text = "Inspection Scope & Limitations",
                        style = MaterialTheme.typography.titleSmall,
                        color = MaterialTheme.colorScheme.onSurface
                    )
                }
                Icon(
                    imageVector = if (expanded) Icons.Filled.ExpandLess else Icons.Filled.ExpandMore,
                    contentDescription = if (expanded) "Collapse scope details" else "Expand scope details",
                    tint = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }

            AnimatedVisibility(visible = expanded) {
                Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    Text(
                        text = "• Requested permissions show declared capability only, not proven runtime access.",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                    Text(
                        text = "• Static SDKs show embedded libraries inside the APK, not guaranteed active data transmission.",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                    Text(
                        text = "• Encrypted HTTPS network payloads are never intercepted or inspected.",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
            }
        }
    }
}

@Composable
private fun AiFindingCard(
    finding: AiFinding,
    citedEvidence: List<EvidenceItem>,
    onOpenAppSettings: () -> Unit
) {
    var expanded by rememberSaveable(finding.id) { mutableStateOf(false) }

    Card(
        modifier = Modifier
            .fillMaxWidth()
            .testTag("ai_finding_card_${finding.id}"),
        shape = MaterialTheme.shapes.medium,
        colors = CardDefaults.cardColors(
            containerColor = MaterialTheme.colorScheme.surfaceContainerLow
        ),
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant)
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.Top
            ) {
                Text(
                    text = finding.title,
                    style = MaterialTheme.typography.titleMedium,
                    color = MaterialTheme.colorScheme.onSurface,
                    modifier = Modifier.weight(1f)
                )
                Spacer(modifier = Modifier.width(8.dp))
                SeverityBadge(severity = finding.concernLevel)
            }

            Text(
                text = finding.explanation,
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurface
            )

            Surface(
                shape = RoundedCornerShape(8.dp),
                color = MaterialTheme.colorScheme.surfaceContainer
            ) {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(12.dp),
                    verticalArrangement = Arrangement.spacedBy(6.dp)
                ) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(6.dp)
                    ) {
                        Icon(
                            imageVector = Icons.Filled.Verified,
                            contentDescription = null,
                            tint = MaterialTheme.colorScheme.primary,
                            modifier = Modifier.size(15.dp)
                        )
                        Text(
                            text = "Confidence: ${finding.confidence}",
                            style = MaterialTheme.typography.labelMedium,
                            color = MaterialTheme.colorScheme.onSurface
                        )
                    }
                    Row(
                        verticalAlignment = Alignment.Top,
                        horizontalArrangement = Arrangement.spacedBy(6.dp)
                    ) {
                        Icon(
                            imageVector = Icons.Filled.Info,
                            contentDescription = null,
                            tint = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier
                                .padding(top = 2.dp)
                                .size(15.dp)
                        )
                        Text(
                            text = "Limitations: ${finding.limitations}",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                }
            }

            if (finding.recommendedAction.isNotBlank()) {
                Text(
                    text = "Next Step: ${finding.recommendedAction}",
                    style = MaterialTheme.typography.bodySmall,
                    fontWeight = FontWeight.Medium,
                    color = MaterialTheme.colorScheme.primary
                )
            }

            HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                TextButton(
                    onClick = { expanded = !expanded },
                    modifier = Modifier.testTag("toggle_cited_evidence_${finding.id}")
                ) {
                    Text("View Cited Evidence (${citedEvidence.size})")
                    Spacer(modifier = Modifier.width(4.dp))
                    Icon(
                        imageVector = if (expanded) Icons.Filled.ExpandLess else Icons.Filled.ExpandMore,
                        contentDescription = if (expanded) "Collapse cited evidence" else "Expand cited evidence"
                    )
                }

                OutlinedButton(
                    onClick = onOpenAppSettings,
                    modifier = Modifier
                        .height(48.dp)
                        .testTag("open_app_settings_${finding.id}"),
                    shape = MaterialTheme.shapes.small
                ) {
                    Icon(
                        imageVector = Icons.Filled.OpenInNew,
                        contentDescription = null,
                        modifier = Modifier.size(16.dp)
                    )
                    Spacer(modifier = Modifier.width(6.dp))
                    Text(
                        text = "Open App Settings",
                        style = MaterialTheme.typography.labelMedium
                    )
                }
            }

            AnimatedVisibility(visible = expanded) {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(top = 4.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    if (citedEvidence.isEmpty()) {
                        Text(
                            text = "No matching cited evidence records attached.",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    } else {
                        citedEvidence.forEach { evidence ->
                            EvidenceItemCard(item = evidence)
                        }
                    }
                }
            }
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun PolicySummaryTab(
    report: PrivacyReport,
    policyInput: String,
    isAnalyzingPolicy: Boolean,
    policyAnalysisError: String?,
    policyAnalysisNote: String?,
    onPolicyInputChange: (String) -> Unit,
    onAnalyzePolicy: () -> Unit
) {
    LazyColumn(
        modifier = Modifier.fillMaxSize(),
        contentPadding = PaddingValues(16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        item {
            Card(
                modifier = Modifier.fillMaxWidth(),
                shape = MaterialTheme.shapes.medium,
                colors = CardDefaults.cardColors(
                    containerColor = MaterialTheme.colorScheme.surfaceContainerLow
                ),
                border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant)
            ) {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(16.dp),
                    verticalArrangement = Arrangement.spacedBy(10.dp)
                ) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        Icon(
                            imageVector = Icons.Filled.Policy,
                            contentDescription = null,
                            tint = MaterialTheme.colorScheme.primary
                        )
                        Text(
                            text = "Interactive Privacy Policy Analyzer",
                            style = MaterialTheme.typography.titleMedium,
                            color = MaterialTheme.colorScheme.onSurface
                        )
                    }
                    Text(
                        text = "Paste an https:// policy URL, raw policy text, or tap a sample claim below to cross-check against detected DEX trackers.",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )

                    FlowRow(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        verticalArrangement = Arrangement.spacedBy(6.dp)
                    ) {
                        AssistChip(
                            onClick = { onPolicyInputChange(SAMPLE_NO_DATA_SHARED_POLICY) },
                            enabled = !isAnalyzingPolicy,
                            label = { Text("Sample: 'No Data Shared' Claim") },
                            modifier = Modifier.testTag("chip_sample_no_data_shared")
                        )
                        AssistChip(
                            onClick = { onPolicyInputChange(SAMPLE_AD_SUPPORTED_POLICY) },
                            enabled = !isAnalyzingPolicy,
                            label = { Text("Sample: Standard Ad-Supported Policy") },
                            modifier = Modifier.testTag("chip_sample_ad_supported")
                        )
                    }

                    OutlinedTextField(
                        value = policyInput,
                        onValueChange = onPolicyInputChange,
                        modifier = Modifier
                            .fillMaxWidth()
                            .testTag("policy_input_field"),
                        label = { Text("Policy URL or Raw Text") },
                        placeholder = { Text("https://example.com/privacy or paste policy clauses...") },
                        minLines = 3,
                        maxLines = 6,
                        enabled = !isAnalyzingPolicy,
                        shape = MaterialTheme.shapes.medium
                    )

                    Button(
                        onClick = onAnalyzePolicy,
                        enabled = !isAnalyzingPolicy && policyInput.isNotBlank(),
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(50.dp)
                            .testTag("analyze_policy_button"),
                        shape = MaterialTheme.shapes.medium
                    ) {
                        if (isAnalyzingPolicy) {
                            CircularProgressIndicator(
                                modifier = Modifier.size(18.dp),
                                strokeWidth = 2.dp,
                                color = MaterialTheme.colorScheme.onPrimary
                            )
                            Spacer(modifier = Modifier.width(10.dp))
                            Text("Fetching & Extracting Disclosures...")
                        } else {
                            Icon(
                                imageVector = Icons.Filled.AutoAwesome,
                                contentDescription = null,
                                modifier = Modifier.size(18.dp)
                            )
                            Spacer(modifier = Modifier.width(8.dp))
                            Text("Analyze Policy Text / URL")
                        }
                    }

                    if (policyAnalysisError != null) {
                        Surface(
                            shape = MaterialTheme.shapes.small,
                            color = MaterialTheme.colorScheme.errorContainer,
                            contentColor = MaterialTheme.colorScheme.onErrorContainer
                        ) {
                            Text(
                                text = policyAnalysisError,
                                style = MaterialTheme.typography.bodySmall,
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .padding(10.dp)
                            )
                        }
                    } else if (policyAnalysisNote != null) {
                        Surface(
                            shape = MaterialTheme.shapes.small,
                            color = MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.6f),
                            contentColor = MaterialTheme.colorScheme.onPrimaryContainer
                        ) {
                            Text(
                                text = policyAnalysisNote,
                                style = MaterialTheme.typography.bodySmall,
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .padding(10.dp)
                            )
                        }
                    }
                }
            }
        }

        if (report.policyDisclosures.isEmpty()) {
            item {
                Text(
                    text = "No policy disclosures extracted yet.",
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
        } else {
            items(report.policyDisclosures, key = { it.id }) { item ->
                EvidenceItemCard(item = item)
            }
        }
    }
}

@Composable
private fun BulletSectionCard(
    title: String,
    icon: ImageVector,
    bullets: List<String>
) {
    Card(
        modifier = Modifier.fillMaxWidth(),
        shape = MaterialTheme.shapes.medium,
        colors = CardDefaults.cardColors(
            containerColor = MaterialTheme.colorScheme.surfaceContainerLow
        ),
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant)
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                Icon(
                    imageVector = icon,
                    contentDescription = null,
                    tint = MaterialTheme.colorScheme.primary,
                    modifier = Modifier.size(18.dp)
                )
                Text(
                    text = title,
                    style = MaterialTheme.typography.titleMedium,
                    color = MaterialTheme.colorScheme.onSurface
                )
            }

            bullets.forEach { bullet ->
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    Text(
                        text = "•",
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.primary,
                        fontWeight = FontWeight.Bold
                    )
                    Text(
                        text = bullet,
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.weight(1f)
                    )
                }
            }
        }
    }
}

@Composable
private fun EvidenceListTab(
    items: List<EvidenceItem>,
    emptyTitle: String,
    emptyDetail: String,
    emptyIcon: ImageVector
) {
    if (items.isEmpty()) {
        Box(
            modifier = Modifier
                .fillMaxSize()
                .padding(28.dp),
            contentAlignment = Alignment.Center
        ) {
            Column(
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                Icon(
                    imageVector = emptyIcon,
                    contentDescription = null,
                    tint = MaterialTheme.colorScheme.primary,
                    modifier = Modifier.size(36.dp)
                )
                Text(
                    text = emptyTitle,
                    style = MaterialTheme.typography.titleMedium,
                    color = MaterialTheme.colorScheme.onSurface
                )
                Text(
                    text = emptyDetail,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
        }
    } else {
        LazyColumn(
            modifier = Modifier.fillMaxSize(),
            contentPadding = PaddingValues(16.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            items(items, key = { it.id }) { item ->
                EvidenceItemCard(item = item)
            }
        }
    }
}

private fun formatShareableReportText(app: AppInfo?, report: PrivacyReport): String = buildString {
    appendLine("Safe Privy — Evidence-Led Privacy Report")
    appendLine("=========================================")
    appendLine("App Name: ${report.appName}")
    appendLine("Package: ${report.packageName}")
    if (app != null) {
        appendLine("Version: ${app.versionName}")
    }
    appendLine("Overall Concern Level: ${report.overallSeverity.label}")
    appendLine("Inspected: ${formatScanTimestamp(report.generatedAtEpochMs)}")
    appendLine()
    appendLine("Summary:")
    appendLine(report.aiPlainLanguageSummary)
    appendLine()
    if (report.findings.isNotEmpty()) {
        appendLine("Findings (${report.findings.size}):")
        report.findings.forEachIndexed { idx, f ->
            appendLine("${idx + 1}. [${f.concernLevel.label}] ${f.title}")
            appendLine("   ${f.explanation}")
            appendLine("   Confidence: ${f.confidence}")
            appendLine("   Limitations: ${f.limitations}")
            if (f.recommendedAction.isNotBlank()) {
                appendLine("   Recommended Action: ${f.recommendedAction}")
            }
            appendLine()
        }
    }
    if (report.aiRecommendedActions.isNotEmpty()) {
        appendLine("Recommended Actions:")
        report.aiRecommendedActions.forEach { action ->
            appendLine("- $action")
        }
        appendLine()
    }
    appendLine("Notice: All inspection ran locally on-device. Encrypted traffic contents cannot be viewed.")
}
