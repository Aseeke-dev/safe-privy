package com.example.data

import android.content.Context
import com.example.model.AiFinding
import com.example.model.AppInfo
import com.example.model.EvidenceClass
import com.example.model.EvidenceItem
import com.example.model.PrivacyReport
import com.example.model.RiskSeverity
import com.example.model.StorageStats
import com.example.model.ThemeMode
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.io.File

private const val SECURE_PREFS_NAME = "safe_privy_secure_prefs"
private const val KEY_DIRECT_GEMINI_API_KEY = "direct_gemini_api_key"

data class PersistedWorkspaceState(
    val lastScanEpochMs: Long?,
    val visibleAppsCount: Int,
    val reports: Map<String, PrivacyReport>,
    val demoApps: List<AppInfo>,
    val storageStats: StorageStats,
    val themeMode: ThemeMode,
    val showSystemApps: Boolean,
    val hasDirectApiKey: Boolean
)

class ReportStorageRepository(private val context: Context) {

    private val securePrefs = context.getSharedPreferences(SECURE_PREFS_NAME, Context.MODE_PRIVATE)

    private val reportsDir: File
        get() = File(context.filesDir, "safe_privy_reports").apply {
            if (!exists()) mkdirs()
        }

    private val metadataFile: File
        get() = File(context.filesDir, "safe_privy_metadata.json")

    private val demoAppsFile: File
        get() = File(reportsDir, "_demo_apps.json")

    private val settingsFile: File
        get() = File(context.filesDir, "safe_privy_settings.json")

    fun getDirectApiKey(): String =
        securePrefs.getString(KEY_DIRECT_GEMINI_API_KEY, "").orEmpty().trim()

    fun saveDirectApiKey(apiKey: String) {
        securePrefs.edit().putString(KEY_DIRECT_GEMINI_API_KEY, apiKey.trim()).apply()
    }

    fun clearDirectApiKey() {
        securePrefs.edit().remove(KEY_DIRECT_GEMINI_API_KEY).apply()
    }

    suspend fun loadWorkspaceState(): PersistedWorkspaceState = withContext(Dispatchers.IO) {
        val reports = loadAllReportsInternal()
        val demoApps = loadDemoAppsInternal()
        val (lastScan, visibleCount) = loadScanMetadataInternal()
        val (themeMode, showSystem) = loadSettingsInternal()
        val stats = computeStorageStatsInternal(reports.size)

        PersistedWorkspaceState(
            lastScanEpochMs = lastScan,
            visibleAppsCount = visibleCount,
            reports = reports,
            demoApps = demoApps,
            storageStats = stats,
            themeMode = themeMode,
            showSystemApps = showSystem,
            hasDirectApiKey = getDirectApiKey().isNotBlank()
        )
    }

    suspend fun saveReport(report: PrivacyReport): StorageStats = withContext(Dispatchers.IO) {
        val file = reportFileFor(report.packageName)
        file.writeText(reportToJson(report).toString(2))
        computeStorageStatsInternal(countReportFilesInternal())
    }

    suspend fun saveDemoBundle(
        demoApps: List<AppInfo>,
        demoReports: List<PrivacyReport>,
        scanEpochMs: Long
    ): StorageStats = withContext(Dispatchers.IO) {
        // Remove previous demo report files so replaced fixtures do not linger
        reportsDir.listFiles { file ->
            file.isFile && file.name.startsWith("report_com.demo.") && file.name.endsWith(".json")
        }?.forEach { it.delete() }

        val appsJson = JSONArray()
        demoApps.forEach { appsJson.put(appInfoToJson(it)) }
        demoAppsFile.writeText(appsJson.toString(2))

        demoReports.forEach { report ->
            reportFileFor(report.packageName).writeText(reportToJson(report).toString(2))
        }

        saveScanMetadata(scanEpochMs, demoApps.size)
        computeStorageStatsInternal(countReportFilesInternal())
    }

    suspend fun saveScanMetadata(lastScanEpochMs: Long, visibleAppsCount: Int) =
        withContext(Dispatchers.IO) {
            val json = JSONObject().apply {
                put("lastScanEpochMs", lastScanEpochMs)
                put("visibleAppsCount", visibleAppsCount)
            }
            metadataFile.writeText(json.toString(2))
        }

    suspend fun savePreferences(themeMode: ThemeMode, showSystemApps: Boolean) =
        withContext(Dispatchers.IO) {
            val json = JSONObject().apply {
                put("themeMode", themeMode.name)
                put("showSystemApps", showSystemApps)
            }
            settingsFile.writeText(json.toString(2))
        }

    suspend fun deleteAllLocalReports(): StorageStats = withContext(Dispatchers.IO) {
        reportsDir.listFiles()?.forEach { file ->
            file.delete()
        }
        if (metadataFile.exists()) {
            metadataFile.delete()
        }
        StorageStats(reportCount = 0, totalBytes = 0L)
    }

    suspend fun getStorageStats(): StorageStats = withContext(Dispatchers.IO) {
        computeStorageStatsInternal(countReportFilesInternal())
    }

    private fun reportFileFor(packageName: String): File {
        val sanitized = packageName.replace(Regex("[^A-Za-z0-9._-]"), "_")
        return File(reportsDir, "report_$sanitized.json")
    }

    private fun countReportFilesInternal(): Int {
        return reportsDir.listFiles { file ->
            file.isFile && file.name.startsWith("report_") && file.name.endsWith(".json")
        }?.size ?: 0
    }

    private fun computeStorageStatsInternal(reportCount: Int): StorageStats {
        val reportBytes = reportsDir.listFiles()?.filter { it.isFile }?.sumOf { it.length() } ?: 0L
        val metaBytes = if (metadataFile.exists()) metadataFile.length() else 0L
        return StorageStats(
            reportCount = reportCount,
            totalBytes = reportBytes + metaBytes
        )
    }

    private fun loadAllReportsInternal(): Map<String, PrivacyReport> {
        val result = linkedMapOf<String, PrivacyReport>()
        val files = reportsDir.listFiles { file ->
            file.isFile && file.name.startsWith("report_") && file.name.endsWith(".json")
        } ?: return result

        files.forEach { file ->
            runCatching {
                val json = JSONObject(file.readText())
                val report = jsonToReport(json)
                result[report.packageName] = report
            }
        }
        return result
    }

    private fun loadDemoAppsInternal(): List<AppInfo> {
        if (!demoAppsFile.exists()) return emptyList()
        return runCatching {
            val array = JSONArray(demoAppsFile.readText())
            (0 until array.length()).map { idx -> jsonToAppInfo(array.getJSONObject(idx)) }
        }.getOrDefault(emptyList())
    }

    private fun loadScanMetadataInternal(): Pair<Long?, Int> {
        if (!metadataFile.exists()) return null to 0
        return runCatching {
            val json = JSONObject(metadataFile.readText())
            val ts = if (json.has("lastScanEpochMs") && !json.isNull("lastScanEpochMs")) {
                json.getLong("lastScanEpochMs")
            } else {
                null
            }
            val count = json.optInt("visibleAppsCount", 0)
            ts to count
        }.getOrDefault(null to 0)
    }

    private fun loadSettingsInternal(): Pair<ThemeMode, Boolean> {
        if (!settingsFile.exists()) return ThemeMode.SYSTEM to false
        return runCatching {
            val json = JSONObject(settingsFile.readText())
            val modeName = json.optString("themeMode", ThemeMode.SYSTEM.name)
            val mode = ThemeMode.entries.firstOrNull { it.name == modeName } ?: ThemeMode.SYSTEM
            val showSys = json.optBoolean("showSystemApps", false)
            mode to showSys
        }.getOrDefault(ThemeMode.SYSTEM to false)
    }

    private fun appInfoToJson(app: AppInfo): JSONObject = JSONObject().apply {
        put("packageName", app.packageName)
        put("appName", app.appName)
        put("versionName", app.versionName)
        put("isSystemApp", app.isSystemApp)
        put("requestedPermissionCount", app.requestedPermissionCount)
        put("isDemoEntry", app.isDemoEntry)
        if (app.lastInspectedEpochMs != null) {
            put("lastInspectedEpochMs", app.lastInspectedEpochMs)
        }
    }

    private fun jsonToAppInfo(json: JSONObject): AppInfo = AppInfo(
        packageName = json.getString("packageName"),
        appName = json.getString("appName"),
        versionName = json.optString("versionName", "1.0"),
        isSystemApp = json.optBoolean("isSystemApp", false),
        requestedPermissionCount = json.optInt("requestedPermissionCount", 0),
        isDemoEntry = json.optBoolean("isDemoEntry", false),
        lastInspectedEpochMs = if (json.has("lastInspectedEpochMs") && !json.isNull("lastInspectedEpochMs")) {
            json.getLong("lastInspectedEpochMs")
        } else {
            null
        }
    )

    private fun reportToJson(report: PrivacyReport): JSONObject = JSONObject().apply {
        put("packageName", report.packageName)
        put("appName", report.appName)
        put("generatedAtEpochMs", report.generatedAtEpochMs)
        put("overallSeverity", report.overallSeverity.name)
        put("aiPlainLanguageSummary", report.aiPlainLanguageSummary)
        put("aiKeyTakeaways", JSONArray(report.aiKeyTakeaways))
        put("aiRecommendedActions", JSONArray(report.aiRecommendedActions))
        put("permissions", evidenceListToJson(report.permissions))
        put("embeddedSdks", evidenceListToJson(report.embeddedSdks))
        put("policyDisclosures", evidenceListToJson(report.policyDisclosures))
        put("findings", findingsListToJson(report.findings))
        put("isAiGenerated", report.isAiGenerated)
    }

    private fun jsonToReport(json: JSONObject): PrivacyReport = PrivacyReport(
        packageName = json.getString("packageName"),
        appName = json.getString("appName"),
        generatedAtEpochMs = json.getLong("generatedAtEpochMs"),
        overallSeverity = RiskSeverity.entries.firstOrNull {
            it.name == json.optString("overallSeverity")
        } ?: RiskSeverity.LOW,
        aiPlainLanguageSummary = json.optString("aiPlainLanguageSummary", ""),
        aiKeyTakeaways = jsonArrayToStringList(json.optJSONArray("aiKeyTakeaways")),
        aiRecommendedActions = jsonArrayToStringList(json.optJSONArray("aiRecommendedActions")),
        permissions = jsonToEvidenceList(json.optJSONArray("permissions")),
        embeddedSdks = jsonToEvidenceList(json.optJSONArray("embeddedSdks")),
        policyDisclosures = jsonToEvidenceList(json.optJSONArray("policyDisclosures")),
        findings = jsonToFindingsList(json.optJSONArray("findings")),
        isAiGenerated = json.optBoolean("isAiGenerated", false)
    )

    private fun evidenceListToJson(items: List<EvidenceItem>): JSONArray {
        val array = JSONArray()
        items.forEach { item ->
            array.put(
                JSONObject().apply {
                    put("id", item.id)
                    put("evidenceClass", item.evidenceClass.name)
                    put("title", item.title)
                    put("detail", item.detail)
                    put("severity", item.severity.name)
                    put("sourceIdentifier", item.sourceIdentifier)
                    if (!item.category.isNullOrBlank()) {
                        put("category", item.category)
                    }
                }
            )
        }
        return array
    }

    private fun jsonToEvidenceList(array: JSONArray?): List<EvidenceItem> {
        if (array == null) return emptyList()
        return (0 until array.length()).map { idx ->
            val obj = array.getJSONObject(idx)
            EvidenceItem(
                id = obj.getString("id"),
                evidenceClass = EvidenceClass.entries.firstOrNull {
                    it.name == obj.optString("evidenceClass")
                } ?: EvidenceClass.DECLARED_PERMISSION,
                title = obj.getString("title"),
                detail = obj.optString("detail", ""),
                severity = RiskSeverity.entries.firstOrNull {
                    it.name == obj.optString("severity")
                } ?: RiskSeverity.LOW,
                sourceIdentifier = obj.optString("sourceIdentifier", ""),
                category = obj.optString("category", "").ifBlank { null }
            )
        }
    }

    private fun findingsListToJson(findings: List<AiFinding>): JSONArray {
        val array = JSONArray()
        findings.forEach { finding ->
            array.put(
                JSONObject().apply {
                    put("id", finding.id)
                    put("title", finding.title)
                    put("concernLevel", finding.concernLevel.name)
                    put("explanation", finding.explanation)
                    put("citedEvidenceIds", JSONArray(finding.citedEvidenceIds))
                    put("confidence", finding.confidence)
                    put("limitations", finding.limitations)
                    put("recommendedAction", finding.recommendedAction)
                }
            )
        }
        return array
    }

    private fun jsonToFindingsList(array: JSONArray?): List<AiFinding> {
        if (array == null) return emptyList()
        return (0 until array.length()).map { idx ->
            val obj = array.getJSONObject(idx)
            AiFinding(
                id = obj.optString("id", "finding_$idx"),
                title = obj.optString("title", ""),
                concernLevel = RiskSeverity.entries.firstOrNull {
                    it.name == obj.optString("concernLevel")
                } ?: RiskSeverity.MODERATE,
                explanation = obj.optString("explanation", ""),
                citedEvidenceIds = jsonArrayToStringList(obj.optJSONArray("citedEvidenceIds")),
                confidence = obj.optString("confidence", "Moderate"),
                limitations = obj.optString("limitations", ""),
                recommendedAction = obj.optString("recommendedAction", "")
            )
        }
    }

    private fun jsonArrayToStringList(array: JSONArray?): List<String> {
        if (array == null) return emptyList()
        return (0 until array.length()).map { array.getString(it) }
    }
}
