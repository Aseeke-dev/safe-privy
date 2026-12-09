package com.example.ui.viewmodel

import android.app.Application
import android.util.Log
import androidx.compose.ui.graphics.ImageBitmap
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.example.data.AiStreamEvent
import com.example.data.AppInspectorRepository
import com.example.data.PrivacyAiRepository
import com.example.data.ReportStorageRepository
import com.example.model.AppInfo
import com.example.model.PrivacyReport
import com.example.model.StorageStats
import com.example.model.ThemeMode
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

private const val TAG = "SafePrivyViewModel"

sealed interface AiSummaryUiState {
    data object Idle : AiSummaryUiState
    data class Loading(val sourceLabel: String = "Gemini") : AiSummaryUiState
    data class Streaming(val charsReceived: Int) : AiSummaryUiState
    data object Success : AiSummaryUiState
    data class Error(val message: String) : AiSummaryUiState
}

data class SafePrivyUiState(
    val lastScanEpochMs: Long? = null,
    val totalVisibleAppsCount: Int = 0,
    val isScanning: Boolean = false,
    val scannedApps: List<AppInfo> = emptyList(),
    val demoApps: List<AppInfo> = emptyList(),
    val searchQuery: String = "",
    val showSystemApps: Boolean = false,
    val reportsByPackage: Map<String, PrivacyReport> = emptyMap(),
    val selectedApp: AppInfo? = null,
    val selectedReport: PrivacyReport? = null,
    val isInspectingApp: Boolean = false,
    val aiState: AiSummaryUiState = AiSummaryUiState.Idle,
    val aiErrorBanner: String? = null,
    val policyInput: String = "",
    val isAnalyzingPolicy: Boolean = false,
    val policyAnalysisError: String? = null,
    val policyAnalysisNote: String? = null,
    val storageStats: StorageStats = StorageStats(0, 0L),
    val themeMode: ThemeMode = ThemeMode.SYSTEM,
    val directApiKey: String = "",
    val hasDirectApiKey: Boolean = false,
    val appIcons: Map<String, ImageBitmap> = emptyMap(),
    val snackbarMessage: String? = null
) {
    val allCombinedApps: List<AppInfo>
        get() {
            val map = linkedMapOf<String, AppInfo>()
            demoApps.forEach { map[it.packageName] = it }
            scannedApps.forEach { map[it.packageName] = it }
            return map.values.toList()
        }

    val filteredApps: List<AppInfo>
        get() {
            val query = searchQuery.trim().lowercase()
            return allCombinedApps.filter { app ->
                val matchesSystemFilter = showSystemApps || !app.isSystemApp
                val matchesQuery = query.isEmpty() ||
                    app.appName.lowercase().contains(query) ||
                    app.packageName.lowercase().contains(query)
                matchesSystemFilter && matchesQuery
            }
        }
}

class SafePrivyViewModel(application: Application) : AndroidViewModel(application) {

    private val storageRepository = ReportStorageRepository(application.applicationContext)
    private val inspectorRepository = AppInspectorRepository(application.applicationContext)
    private val aiRepository = PrivacyAiRepository { storageRepository.getDirectApiKey() }

    private val _uiState = MutableStateFlow(SafePrivyUiState())
    val uiState: StateFlow<SafePrivyUiState> = _uiState.asStateFlow()

    private var activeAiJob: Job? = null
    private var activePolicyJob: Job? = null

    init {
        loadInitialState()
    }

    private fun loadInitialState() {
        viewModelScope.launch {
            val persisted = storageRepository.loadWorkspaceState()
            val savedKey = storageRepository.getDirectApiKey()
            _uiState.update { state ->
                val visible = if (persisted.visibleAppsCount > 0) {
                    persisted.visibleAppsCount
                } else {
                    persisted.demoApps.count { persisted.showSystemApps || !it.isSystemApp }
                }
                state.copy(
                    lastScanEpochMs = persisted.lastScanEpochMs,
                    totalVisibleAppsCount = visible,
                    demoApps = persisted.demoApps,
                    reportsByPackage = persisted.reports,
                    storageStats = persisted.storageStats,
                    themeMode = persisted.themeMode,
                    showSystemApps = persisted.showSystemApps,
                    directApiKey = savedKey,
                    hasDirectApiKey = savedKey.isNotBlank()
                )
            }
        }
    }

    fun investigateInstalledApps(onComplete: () -> Unit = {}) {
        if (_uiState.value.isScanning) return
        viewModelScope.launch {
            _uiState.update { it.copy(isScanning = true) }
            try {
                val installed = inspectorRepository.scanInstalledApps()
                val now = System.currentTimeMillis()
                val showSys = _uiState.value.showSystemApps
                val combined = (_uiState.value.demoApps + installed)
                    .distinctBy { it.packageName }
                val visibleCount = combined.count { showSys || !it.isSystemApp }

                storageRepository.saveScanMetadata(now, visibleCount)
                val stats = storageRepository.getStorageStats()

                _uiState.update {
                    it.copy(
                        isScanning = false,
                        scannedApps = installed,
                        lastScanEpochMs = now,
                        totalVisibleAppsCount = visibleCount,
                        storageStats = stats
                    )
                }
                onComplete()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.e(TAG, "Failed to scan installed apps", e)
                _uiState.update {
                    it.copy(
                        isScanning = false,
                        snackbarMessage = "Unable to scan installed apps: ${e.localizedMessage ?: "Unknown error"}"
                    )
                }
            }
        }
    }

    fun loadDemoAudit(onComplete: () -> Unit = {}) {
        viewModelScope.launch {
            val (demoApps, demoReports) = inspectorRepository.loadDemoAuditFixtures()
            val now = System.currentTimeMillis()
            val stats = storageRepository.saveDemoBundle(demoApps, demoReports, now)

            _uiState.update { state ->
                val updatedReports = state.reportsByPackage
                    .filterKeys { !it.startsWith("com.demo.") }
                    .toMutableMap()
                    .apply {
                        demoReports.forEach { put(it.packageName, it) }
                    }
                val combined = (demoApps + state.scannedApps).distinctBy { it.packageName }
                val visibleCount = combined.count { state.showSystemApps || !it.isSystemApp }
                storageRepository.saveScanMetadata(now, visibleCount)

                state.copy(
                    demoApps = demoApps,
                    reportsByPackage = updatedReports,
                    lastScanEpochMs = now,
                    totalVisibleAppsCount = visibleCount,
                    storageStats = stats,
                    snackbarMessage = "Loaded ${demoApps.size} showcase demo audits."
                )
            }
            onComplete()
        }
    }

    fun updateSearchQuery(query: String) {
        _uiState.update { it.copy(searchQuery = query) }
    }

    fun updatePolicyInput(input: String) {
        _uiState.update {
            it.copy(
                policyInput = input,
                policyAnalysisError = null
            )
        }
    }

    fun saveDirectApiKey(rawKey: String) {
        val trimmed = rawKey.trim()
        if (trimmed.isEmpty()) {
            _uiState.update { it.copy(snackbarMessage = "Enter a Gemini API key before saving.") }
            return
        }
        storageRepository.saveDirectApiKey(trimmed)
        _uiState.update {
            it.copy(
                directApiKey = trimmed,
                hasDirectApiKey = true,
                snackbarMessage = "Direct Gemini API Key saved locally."
            )
        }
    }

    fun clearDirectApiKey() {
        storageRepository.clearDirectApiKey()
        _uiState.update {
            it.copy(
                directApiKey = "",
                hasDirectApiKey = false,
                snackbarMessage = "Direct Gemini API Key cleared. Using Firebase AI Logic."
            )
        }
    }

    fun setShowSystemApps(show: Boolean) {
        viewModelScope.launch {
            val current = _uiState.value
            val visibleCount = current.allCombinedApps.count { show || !it.isSystemApp }
            storageRepository.savePreferences(current.themeMode, show)
            if (current.lastScanEpochMs != null) {
                storageRepository.saveScanMetadata(current.lastScanEpochMs, visibleCount)
            }
            val stats = storageRepository.getStorageStats()
            _uiState.update {
                it.copy(
                    showSystemApps = show,
                    totalVisibleAppsCount = if (current.allCombinedApps.isNotEmpty()) visibleCount else it.totalVisibleAppsCount,
                    storageStats = stats
                )
            }
        }
    }

    fun setThemeMode(mode: ThemeMode) {
        viewModelScope.launch {
            storageRepository.savePreferences(mode, _uiState.value.showSystemApps)
            _uiState.update { it.copy(themeMode = mode) }
        }
    }

    fun requestAppIcon(packageName: String) {
        if (_uiState.value.appIcons.containsKey(packageName)) return
        val isDemo = _uiState.value.demoApps.any { it.packageName == packageName } &&
            _uiState.value.scannedApps.none { it.packageName == packageName }
        if (isDemo) return

        viewModelScope.launch {
            val icon = inspectorRepository.loadAppIcon(packageName) ?: return@launch
            _uiState.update { state ->
                state.copy(appIcons = state.appIcons + (packageName to icon))
            }
        }
    }

    fun openAppInvestigation(packageName: String) {
        activeAiJob?.cancel()
        activePolicyJob?.cancel()
        val state = _uiState.value
        val app = state.allCombinedApps.firstOrNull { it.packageName == packageName }
            ?: AppInfo(
                packageName = packageName,
                appName = packageName.substringAfterLast('.'),
                versionName = "Unknown",
                isSystemApp = false,
                requestedPermissionCount = 0
            )

        val existingReport = state.reportsByPackage[packageName]
        if (existingReport != null) {
            _uiState.update {
                it.copy(
                    selectedApp = app,
                    selectedReport = existingReport,
                    isInspectingApp = false,
                    aiErrorBanner = null,
                    policyInput = "",
                    isAnalyzingPolicy = false,
                    policyAnalysisError = null,
                    policyAnalysisNote = null,
                    aiState = if (existingReport.isAiGenerated) {
                        AiSummaryUiState.Success
                    } else {
                        AiSummaryUiState.Idle
                    }
                )
            }
            return
        }

        viewModelScope.launch {
            _uiState.update {
                it.copy(
                    selectedApp = app,
                    selectedReport = null,
                    isInspectingApp = true,
                    aiErrorBanner = null,
                    policyInput = "",
                    isAnalyzingPolicy = false,
                    policyAnalysisError = null,
                    policyAnalysisNote = null,
                    aiState = AiSummaryUiState.Idle
                )
            }
            try {
                val report = inspectorRepository.inspectInstalledApp(app)
                val stats = storageRepository.saveReport(report)
                _uiState.update { current ->
                    current.copy(
                        selectedReport = report,
                        isInspectingApp = false,
                        reportsByPackage = current.reportsByPackage + (packageName to report),
                        storageStats = stats
                    )
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.e(TAG, "Failed to inspect app $packageName", e)
                _uiState.update {
                    it.copy(
                        isInspectingApp = false,
                        snackbarMessage = "Failed to inspect $packageName"
                    )
                }
            }
        }
    }

    fun analyzePolicyTextOrUrl() {
        val currentReport = _uiState.value.selectedReport ?: return
        val rawInput = _uiState.value.policyInput.trim()
        if (rawInput.isEmpty()) {
            _uiState.update {
                it.copy(policyAnalysisError = "Enter a privacy policy URL (http/https) or paste policy text first.")
            }
            return
        }

        activePolicyJob?.cancel()
        activePolicyJob = viewModelScope.launch {
            _uiState.update {
                it.copy(
                    isAnalyzingPolicy = true,
                    policyAnalysisError = null,
                    policyAnalysisNote = null
                )
            }

            try {
                val isUrl = rawInput.startsWith("http://", ignoreCase = true) ||
                    rawInput.startsWith("https://", ignoreCase = true)
                val sourceLabel = if (isUrl) rawInput else "Submitted Policy Text"
                val policyText = if (isUrl) {
                    inspectorRepository.fetchPolicyTextFromUrl(rawInput)
                } else {
                    rawInput
                }

                val extraction = aiRepository.extractPolicyDisclosures(
                    appName = currentReport.appName,
                    policyText = policyText,
                    sourceLabel = sourceLabel,
                    localFallbackProvider = {
                        inspectorRepository.extractLocalPolicyDisclosuresFallback(
                            policyText = policyText,
                            sourceLabel = sourceLabel
                        )
                    }
                )

                val preservedManifestDisclosures = currentReport.policyDisclosures.filter {
                    it.id == "pol_backup" || it.id == "pol_cleartext"
                }
                val updatedDisclosures = extraction.items + preservedManifestDisclosures

                val updatedReport = currentReport.copy(
                    generatedAtEpochMs = System.currentTimeMillis(),
                    policyDisclosures = updatedDisclosures
                )
                val stats = storageRepository.saveReport(updatedReport)

                val note = if (extraction.cloudErrorNotice != null) {
                    "Extracted ${extraction.items.size} disclosure(s) via local fallback (${extraction.cloudErrorNotice})."
                } else {
                    "Extracted ${extraction.items.size} policy disclosure(s) and updated AI findings."
                }

                _uiState.update { state ->
                    state.copy(
                        selectedReport = updatedReport,
                        reportsByPackage = state.reportsByPackage +
                            (updatedReport.packageName to updatedReport),
                        storageStats = stats,
                        isAnalyzingPolicy = false,
                        policyAnalysisNote = note
                    )
                }

                generateAiPrivacyReport()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.e(TAG, "Policy URL/text analysis failed", e)
                _uiState.update {
                    it.copy(
                        isAnalyzingPolicy = false,
                        policyAnalysisError = e.localizedMessage ?: "Unable to fetch or analyze policy input."
                    )
                }
            }
        }
    }

    fun generateAiPrivacyReport() {
        val currentReport = _uiState.value.selectedReport ?: return
        activeAiJob?.cancel()
        activeAiJob = viewModelScope.launch {
            _uiState.update { it.copy(aiErrorBanner = null) }
            try {
                aiRepository.generatePrivacySummaryStream(currentReport).collect { event ->
                    when (event) {
                        is AiStreamEvent.Loading -> {
                            _uiState.update {
                                it.copy(aiState = AiSummaryUiState.Loading(event.sourceLabel))
                            }
                        }
                        is AiStreamEvent.Streaming -> {
                            _uiState.update {
                                it.copy(aiState = AiSummaryUiState.Streaming(event.streamedChars))
                            }
                        }
                        is AiStreamEvent.Completed -> {
                            val updatedReport = currentReport.copy(
                                generatedAtEpochMs = System.currentTimeMillis(),
                                aiPlainLanguageSummary = event.summary,
                                aiKeyTakeaways = event.keyTakeaways,
                                aiRecommendedActions = event.recommendedActions,
                                findings = event.findings,
                                isAiGenerated = event.cloudErrorNotice == null
                            )
                            val stats = storageRepository.saveReport(updatedReport)
                            _uiState.update { state ->
                                state.copy(
                                    selectedReport = updatedReport,
                                    reportsByPackage = state.reportsByPackage +
                                        (updatedReport.packageName to updatedReport),
                                    storageStats = stats,
                                    aiState = AiSummaryUiState.Success,
                                    aiErrorBanner = event.cloudErrorNotice
                                )
                            }
                        }
                    }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.e(TAG, "Unexpected error during AI report generation", e)
                val exactError = "${e.javaClass.simpleName}: ${e.localizedMessage ?: e.message ?: "Unknown error"}"
                _uiState.update {
                    it.copy(
                        aiState = AiSummaryUiState.Error(exactError),
                        aiErrorBanner = exactError
                    )
                }
            }
        }
    }

    fun dismissAiErrorBanner() {
        _uiState.update { it.copy(aiErrorBanner = null) }
    }

    fun deleteAllLocalReports() {
        activeAiJob?.cancel()
        activePolicyJob?.cancel()
        viewModelScope.launch {
            val stats = storageRepository.deleteAllLocalReports()
            _uiState.update { state ->
                val remainingVisible = state.scannedApps.count { state.showSystemApps || !it.isSystemApp }
                state.copy(
                    demoApps = emptyList(),
                    reportsByPackage = emptyMap(),
                    selectedReport = null,
                    lastScanEpochMs = null,
                    totalVisibleAppsCount = remainingVisible,
                    storageStats = stats,
                    aiState = AiSummaryUiState.Idle,
                    aiErrorBanner = null,
                    snackbarMessage = "All local privacy reports deleted."
                )
            }
        }
    }

    fun showMessage(message: String) {
        _uiState.update { it.copy(snackbarMessage = message) }
    }

    fun clearSnackbar() {
        _uiState.update { it.copy(snackbarMessage = null) }
    }
}
