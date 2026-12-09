package com.example.model

enum class EvidenceClass(val label: String) {
    DECLARED_PERMISSION("Declared Permission"),
    STATIC_SDK("Static SDK"),
    POLICY_DISCLOSURE("Policy Disclosure")
}

enum class RiskSeverity(val label: String) {
    LOW("Low Risk"),
    MODERATE("Moderate Risk"),
    HIGH("High Risk")
}

enum class ThemeMode(val label: String) {
    SYSTEM("System Default"),
    LIGHT("Light"),
    DARK("Dark")
}

data class EvidenceItem(
    val id: String,
    val evidenceClass: EvidenceClass,
    val title: String,
    val detail: String,
    val severity: RiskSeverity,
    val sourceIdentifier: String,
    val category: String? = null
)

data class AiFinding(
    val id: String,
    val title: String,
    val concernLevel: RiskSeverity,
    val explanation: String,
    val citedEvidenceIds: List<String>,
    val confidence: String,
    val limitations: String,
    val recommendedAction: String
)

data class AppInfo(
    val packageName: String,
    val appName: String,
    val versionName: String,
    val isSystemApp: Boolean,
    val requestedPermissionCount: Int,
    val isDemoEntry: Boolean = false,
    val lastInspectedEpochMs: Long? = null
)

data class PrivacyReport(
    val packageName: String,
    val appName: String,
    val generatedAtEpochMs: Long,
    val overallSeverity: RiskSeverity,
    val aiPlainLanguageSummary: String,
    val aiKeyTakeaways: List<String>,
    val aiRecommendedActions: List<String>,
    val permissions: List<EvidenceItem>,
    val embeddedSdks: List<EvidenceItem>,
    val policyDisclosures: List<EvidenceItem>,
    val findings: List<AiFinding> = emptyList(),
    val isAiGenerated: Boolean = false
) {
    fun findEvidenceByIds(ids: List<String>): List<EvidenceItem> {
        if (ids.isEmpty()) return emptyList()
        val allById = (permissions + embeddedSdks + policyDisclosures).associateBy { it.id }
        return ids.mapNotNull { allById[it] }
    }
}

data class StorageStats(
    val reportCount: Int,
    val totalBytes: Long
)
