package com.example.data

import android.util.Log
import com.example.model.AiFinding
import com.example.model.EvidenceClass
import com.example.model.EvidenceItem
import com.example.model.PrivacyReport
import com.example.model.RiskSeverity
import com.google.firebase.Firebase
import com.google.firebase.ai.GenerativeModel
import com.google.firebase.ai.ai
import com.google.firebase.ai.type.QuotaExceededException
import com.google.firebase.ai.type.RequestTimeoutException
import com.google.firebase.ai.type.Schema
import com.google.firebase.ai.type.ServerException
import com.google.firebase.ai.type.ThinkingLevel
import com.google.firebase.ai.type.content
import com.google.firebase.ai.type.generationConfig
import com.google.firebase.ai.type.thinkingConfig
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import org.json.JSONArray
import org.json.JSONObject
import java.io.OutputStreamWriter
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder
import java.nio.charset.StandardCharsets
import kotlin.math.abs

private const val TAG = "PrivacyAiRepository"
private const val PRIMARY_TIMEOUT_MS = 25_000L
private const val FALLBACK_TIMEOUT_MS = 35_000L
private const val DIRECT_API_CONNECT_TIMEOUT_MS = 15_000
private const val DIRECT_API_READ_TIMEOUT_MS = 30_000
private const val MAX_POLICY_CHARS_FOR_AI = 16_000
private const val DIRECT_GEMINI_MODEL = "gemini-3.5-flash-lite"

private val TRANSIENT_HTTP_STATUS_REGEX = Regex("\\b(?:429|503|504)\\b")
private val NON_TRANSIENT_HTTP_STATUS_REGEX = Regex("\\b(?:400|401|403)\\b")
private val TRANSIENT_SERVER_ERROR_PHRASES = listOf(
    "unavailable",
    "overloaded",
    "high demand",
    "resource exhausted",
    "resource_exhausted",
    "quota",
    "rate limit",
    "too many requests",
    "deadline exceeded"
)

sealed interface AiStreamEvent {
    data class Loading(val sourceLabel: String) : AiStreamEvent
    data class Streaming(val streamedChars: Int) : AiStreamEvent
    data class Completed(
        val summary: String,
        val keyTakeaways: List<String>,
        val recommendedActions: List<String>,
        val findings: List<AiFinding>,
        val cloudErrorNotice: String? = null
    ) : AiStreamEvent
}

data class PolicyExtractionResult(
    val items: List<EvidenceItem>,
    val cloudErrorNotice: String? = null
)

class PrivacyAiRepository(
    private val directApiKeyProvider: () -> String
) {

    private val findingSchema = Schema.obj(
        properties = mapOf(
            "title" to Schema.string(description = "Short, clear finding headline"),
            "concernLevel" to Schema.enumeration(
                values = listOf("LOW", "MODERATE", "HIGH"),
                description = "Severity of this finding"
            ),
            "explanation" to Schema.string(
                description = "Calm, evidence-led explanation of what the cited evidence means, flagging any policy-vs-SDK contradiction and avoiding claims of runtime permission usage unless directly observed."
            ),
            "citedEvidenceIds" to Schema.array(
                items = Schema.string(),
                description = "Exact EvidenceItem.id strings from the supplied evidence list supporting this finding."
            ),
            "confidence" to Schema.string(
                description = "Confidence level and source basis (e.g., High - Static DEX + Policy Text)"
            ),
            "limitations" to Schema.string(
                description = "Explicit statement of missing evidence such as absence of runtime network capture or missing privacy policy."
            ),
            "recommendedAction" to Schema.string(
                description = "Practical next step for the user, such as revoking a permission in App Settings."
            )
        )
    )

    private val reportSchema = Schema.obj(
        properties = mapOf(
            "plainLanguageSummary" to Schema.string(
                description = "2-3 sentence plain-language summary grounded strictly in supplied evidence."
            ),
            "keyTakeaways" to Schema.array(
                items = Schema.string(),
                description = "3 concise factual takeaways."
            ),
            "recommendedActions" to Schema.array(
                items = Schema.string(),
                description = "2-3 actionable user steps."
            ),
            "findings" to Schema.array(
                items = findingSchema,
                description = "2 to 5 structured evidence-linked privacy findings."
            )
        )
    )

    private val policyDisclosuresSchema = Schema.obj(
        properties = mapOf(
            "disclosures" to Schema.array(
                items = Schema.obj(
                    properties = mapOf(
                        "title" to Schema.string(description = "Short disclosure category title"),
                        "detail" to Schema.string(description = "Faithful plain-English summary of the policy clause"),
                        "severity" to Schema.enumeration(listOf("LOW", "MODERATE", "HIGH")),
                        "sourceExcerpt" to Schema.string(description = "Short verbatim snippet from the policy text")
                    )
                ),
                description = "2 to 6 extracted privacy policy disclosures."
            )
        )
    )

    private val systemPromptText =
        "You are Safe Privy, an evidence-led mobile privacy assistant. " +
            "STRICT RULES: " +
            "1) Every AiFinding MUST cite exact EvidenceItem.id strings from the supplied evidence list in citedEvidenceIds. " +
            "2) NEVER state that a requested permission was actively used at runtime unless observed runtime evidence proves it; state only what capability the declaration grants. " +
            "3) Explicitly flag any contradiction between POLICY_DISCLOSURE claims (for example claiming no third-party data sharing, no ads, or no tracking) and detected STATIC_SDK advertising, attribution, or analytics trackers. " +
            "4) Explicitly state missing evidence (such as absence of runtime network traffic capture or missing external privacy policy) in limitations. " +
            "Remember: encrypted traffic contents cannot be viewed."

    private val systemPrompt = content {
        text(systemPromptText)
    }

    private fun reportGenerationConfig(level: ThinkingLevel) = generationConfig {
        responseMimeType = "application/json"
        responseSchema = reportSchema
        maxOutputTokens = 8192
        thinkingConfig = thinkingConfig {
            thinkingLevel = level
        }
    }

    private fun policyExtractionConfig(level: ThinkingLevel) = generationConfig {
        responseMimeType = "application/json"
        responseSchema = policyDisclosuresSchema
        maxOutputTokens = 4096
        thinkingConfig = thinkingConfig {
            thinkingLevel = level
        }
    }

    // Primary: gemini-3.5-flash-lite (MINIMAL thinking), Fallback: gemini-4-hydrogen (LOW thinking)
    private val primaryReportModel by lazy {
        Firebase.ai.generativeModel(
            modelName = "gemini-3.5-flash-lite",
            generationConfig = reportGenerationConfig(ThinkingLevel.MINIMAL),
            systemInstruction = systemPrompt
        )
    }

    private val fallbackReportModel by lazy {
        Firebase.ai.generativeModel(
            modelName = "gemini-4-hydrogen",
            generationConfig = reportGenerationConfig(ThinkingLevel.LOW),
            systemInstruction = systemPrompt
        )
    }

    private val primaryPolicyModel by lazy {
        Firebase.ai.generativeModel(
            modelName = "gemini-3.5-flash-lite",
            generationConfig = policyExtractionConfig(ThinkingLevel.MINIMAL)
        )
    }

    private val fallbackPolicyModel by lazy {
        Firebase.ai.generativeModel(
            modelName = "gemini-4-hydrogen",
            generationConfig = policyExtractionConfig(ThinkingLevel.LOW)
        )
    }

    private fun isTransientAiFailure(e: Exception): Boolean {
        if (e is RequestTimeoutException || e is QuotaExceededException) {
            return true
        }
        if (e is ServerException) {
            val message = e.message.orEmpty().lowercase()
            if ("app check" in message || NON_TRANSIENT_HTTP_STATUS_REGEX.containsMatchIn(message)) {
                return false
            }
            return TRANSIENT_HTTP_STATUS_REGEX.containsMatchIn(message) ||
                TRANSIENT_SERVER_ERROR_PHRASES.any { phrase -> phrase in message }
        }
        return false
    }

    private suspend fun <T> runFirebaseWithFallback(
        primary: GenerativeModel,
        fallback: GenerativeModel,
        block: suspend (GenerativeModel) -> T
    ): T {
        try {
            return withTimeout(PRIMARY_TIMEOUT_MS) { block(primary) }
        } catch (e: TimeoutCancellationException) {
            currentCoroutineContext().ensureActive()
            Log.w(TAG, "Primary Firebase AI model timed out after ${PRIMARY_TIMEOUT_MS}ms; falling back", e)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            if (!isTransientAiFailure(e)) {
                throw e
            }
            Log.w(TAG, "Primary Firebase AI model hit transient error; falling back", e)
        }
        return withTimeout(FALLBACK_TIMEOUT_MS) { block(fallback) }
    }

    suspend fun extractPolicyDisclosures(
        appName: String,
        policyText: String,
        sourceLabel: String,
        localFallbackProvider: () -> List<EvidenceItem>
    ): PolicyExtractionResult {
        val clipped = policyText.trim().take(MAX_POLICY_CHARS_FOR_AI)
        val prompt = """
            Extract the key privacy policy disclosures for "$appName" from the policy text below.
            Capture claims about third-party data sharing, advertising/tracking SDKs, analytics, location/sensor collection, and data deletion/retention.
            Return JSON: {"disclosures": [{"title": string, "detail": string, "severity": "LOW"|"MODERATE"|"HIGH", "sourceExcerpt": string}]}.
            Be factual and quote short verbatim phrases in sourceExcerpt.

            POLICY TEXT:
            $clipped
        """.trimIndent()

        val errors = mutableListOf<String>()
        val apiKey = directApiKeyProvider().trim()

        // Tier 1: Direct Gemini REST API if key saved in Settings
        if (apiKey.isNotEmpty()) {
            try {
                val rawJson = callDirectGeminiRest(
                    apiKey = apiKey,
                    prompt = prompt,
                    systemInstruction = null,
                    responseSchemaJson = buildPolicyRestSchemaJson()
                )
                return PolicyExtractionResult(
                    items = parsePolicyDisclosuresJson(rawJson, sourceLabel),
                    cloudErrorNotice = null
                )
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.w(TAG, "Direct Gemini REST policy extraction failed", e)
                errors.add("Direct API: ${e.javaClass.simpleName}: ${e.localizedMessage ?: e.message}")
            }
        }

        // Tier 2: Firebase AI Logic
        try {
            val rawJson = runFirebaseWithFallback(primaryPolicyModel, fallbackPolicyModel) { model ->
                val buffer = StringBuilder()
                model.generateContentStream(prompt).collect { chunk ->
                    buffer.append(chunk.text.orEmpty())
                }
                buffer.toString()
            }
            return PolicyExtractionResult(
                items = parsePolicyDisclosuresJson(rawJson, sourceLabel),
                cloudErrorNotice = if (errors.isNotEmpty()) errors.joinToString(" | ") else null
            )
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.e(TAG, "Firebase AI policy extraction failed", e)
            errors.add("Firebase AI: ${e.javaClass.simpleName}: ${e.localizedMessage ?: e.message}")
        }

        // Tier 3: Deterministic local policy clause parser fallback
        return PolicyExtractionResult(
            items = localFallbackProvider(),
            cloudErrorNotice = errors.joinToString("\n")
        )
    }

    fun generatePrivacySummaryStream(report: PrivacyReport): Flow<AiStreamEvent> = flow {
        val validEvidence = report.permissions + report.embeddedSdks + report.policyDisclosures
        val validIds = validEvidence.map { it.id }.toSet()
        val prompt = buildPromptFromReport(report)
        val errors = mutableListOf<String>()

        val apiKey = directApiKeyProvider().trim()

        // Tier 1: Direct Gemini REST API (physical device App Check bypass when user saved API key)
        if (apiKey.isNotEmpty()) {
            emit(AiStreamEvent.Loading("Direct Gemini API ($DIRECT_GEMINI_MODEL)"))
            try {
                val rawJson = callDirectGeminiRest(
                    apiKey = apiKey,
                    prompt = prompt,
                    systemInstruction = systemPromptText,
                    responseSchemaJson = buildReportRestSchemaJson()
                )
                val completed = parseReportJson(rawJson, validIds, cloudErrorNotice = null)
                emit(completed)
                return@flow
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.w(TAG, "Direct Gemini REST report failed; trying Firebase AI Logic", e)
                errors.add("Direct Gemini API: ${e.javaClass.simpleName}: ${e.localizedMessage ?: e.message}")
            }
        }

        // Tier 2: Firebase AI Logic (gemini-3.5-flash-lite -> gemini-4-hydrogen)
        emit(AiStreamEvent.Loading("Firebase AI Logic"))
        try {
            val rawJson = runFirebaseWithFallback(primaryReportModel, fallbackReportModel) { model ->
                val buffer = StringBuilder()
                model.generateContentStream(prompt).collect { chunk ->
                    val delta = chunk.text
                    if (!delta.isNullOrEmpty()) {
                        buffer.append(delta)
                        emit(AiStreamEvent.Streaming(buffer.length))
                    }
                }
                buffer.toString()
            }
            val notice = if (errors.isNotEmpty()) errors.joinToString("\n") else null
            val completed = parseReportJson(rawJson, validIds, cloudErrorNotice = notice)
            emit(completed)
            return@flow
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.e(TAG, "Firebase AI Logic report generation failed", e)
            errors.add("Firebase AI: ${e.javaClass.simpleName}: ${e.localizedMessage ?: e.message}")
        }

        // Tier 3: Deterministic offline/error fallback so report never stays blank
        val fallback = buildDeterministicFallbackReport(
            report = report,
            cloudErrorNotice = errors.joinToString("\n")
        )
        emit(fallback)
    }

    private suspend fun callDirectGeminiRest(
        apiKey: String,
        prompt: String,
        systemInstruction: String?,
        responseSchemaJson: JSONObject
    ): String = withContext(Dispatchers.IO) {
        val encodedKey = URLEncoder.encode(apiKey, StandardCharsets.UTF_8.name())
        val endpoint =
            "https://generativelanguage.googleapis.com/v1beta/models/$DIRECT_GEMINI_MODEL:generateContent?key=$encodedKey"

        val requestBody = JSONObject().apply {
            if (!systemInstruction.isNullOrBlank()) {
                put(
                    "systemInstruction",
                    JSONObject().put(
                        "parts",
                        JSONArray().put(JSONObject().put("text", systemInstruction))
                    )
                )
            }
            put(
                "contents",
                JSONArray().put(
                    JSONObject().apply {
                        put("role", "user")
                        put("parts", JSONArray().put(JSONObject().put("text", prompt)))
                    }
                )
            )
            put(
                "generationConfig",
                JSONObject().apply {
                    put("responseMimeType", "application/json")
                    put("responseSchema", responseSchemaJson)
                    put("maxOutputTokens", 8192)
                }
            )
        }

        val connection = (URL(endpoint).openConnection() as HttpURLConnection).apply {
            requestMethod = "POST"
            connectTimeout = DIRECT_API_CONNECT_TIMEOUT_MS
            readTimeout = DIRECT_API_READ_TIMEOUT_MS
            doOutput = true
            setRequestProperty("Content-Type", "application/json; charset=UTF-8")
        }

        try {
            OutputStreamWriter(connection.outputStream, StandardCharsets.UTF_8).use { writer ->
                writer.write(requestBody.toString())
            }

            val status = connection.responseCode
            val stream = if (status in 200..299) connection.inputStream else connection.errorStream
            val bodyText = stream?.bufferedReader(StandardCharsets.UTF_8)?.use { it.readText() }.orEmpty()

            if (status !in 200..299) {
                val parsedErr = runCatching {
                    JSONObject(bodyText).optJSONObject("error")?.optString("message")
                }.getOrNull()
                val detail = parsedErr?.takeIf { it.isNotBlank() } ?: bodyText.take(240)
                throw IllegalStateException("HTTP $status: $detail")
            }

            val responseJson = JSONObject(bodyText)
            val candidates = responseJson.optJSONArray("candidates")
                ?: throw IllegalStateException("Direct Gemini response missing candidates.")
            if (candidates.length() == 0) {
                throw IllegalStateException("Direct Gemini returned zero candidates.")
            }
            val parts = candidates.getJSONObject(0)
                .getJSONObject("content")
                .getJSONArray("parts")
            val text = buildString {
                for (i in 0 until parts.length()) {
                    append(parts.getJSONObject(i).optString("text", ""))
                }
            }
            if (text.isBlank()) {
                throw IllegalStateException("Direct Gemini returned an empty text payload.")
            }
            text
        } finally {
            connection.disconnect()
        }
    }

    private fun stripMarkdownCodeFences(raw: String): String {
        val trimmed = raw.trim()
        if (!trimmed.startsWith("```")) return trimmed
        val firstNewline = trimmed.indexOf('\n')
        val withoutOpening = if (firstNewline != -1) {
            trimmed.substring(firstNewline + 1)
        } else {
            trimmed.removePrefix("```json").removePrefix("```")
        }
        return withoutOpening.trim().removeSuffix("```").trim()
    }

    private fun parsePolicyDisclosuresJson(
        rawText: String,
        sourceLabel: String
    ): List<EvidenceItem> {
        val cleaned = stripMarkdownCodeFences(rawText)
        if (cleaned.isBlank()) {
            throw IllegalStateException("Gemini returned empty policy disclosures.")
        }
        val parsed = JSONObject(cleaned)
        val disclosures = parsed.getJSONArray("disclosures")
        return (0 until disclosures.length()).map { idx ->
            val obj = disclosures.getJSONObject(idx)
            val title = obj.getString("title").trim()
            val detail = obj.getString("detail").trim()
            val severity = RiskSeverity.entries.firstOrNull {
                it.name == obj.optString("severity", "LOW")
            } ?: RiskSeverity.LOW
            val excerpt = obj.optString("sourceExcerpt", "").trim()
            val source = if (excerpt.isNotEmpty()) "$sourceLabel · \"$excerpt\"" else sourceLabel

            EvidenceItem(
                id = "pol_ai_${idx}_${abs((title + detail).hashCode())}",
                evidenceClass = EvidenceClass.POLICY_DISCLOSURE,
                title = title,
                detail = detail,
                severity = severity,
                sourceIdentifier = source
            )
        }
    }

    private fun parseReportJson(
        rawText: String,
        validIds: Set<String>,
        cloudErrorNotice: String?
    ): AiStreamEvent.Completed {
        val cleaned = stripMarkdownCodeFences(rawText)
        if (cleaned.isBlank()) {
            throw IllegalStateException("Gemini returned an empty privacy summary.")
        }

        val parsed = JSONObject(cleaned)
        val summary = parsed.getString("plainLanguageSummary").trim()
        val takeawaysArray = parsed.getJSONArray("keyTakeaways")
        val takeaways = (0 until takeawaysArray.length())
            .map { takeawaysArray.getString(it).trim() }
            .filter { it.isNotEmpty() }
        val actionsArray = parsed.getJSONArray("recommendedActions")
        val actions = (0 until actionsArray.length())
            .map { actionsArray.getString(it).trim() }
            .filter { it.isNotEmpty() }

        val findingsArray = parsed.optJSONArray("findings")
        val parsedFindings = if (findingsArray != null) {
            (0 until findingsArray.length()).map { idx ->
                val obj = findingsArray.getJSONObject(idx)
                val rawCited = obj.optJSONArray("citedEvidenceIds")
                val citedIds = if (rawCited != null) {
                    (0 until rawCited.length())
                        .map { rawCited.getString(it).trim() }
                        .filter { it in validIds }
                        .distinct()
                } else {
                    emptyList()
                }
                val title = obj.getString("title").trim()
                val concernLevel = RiskSeverity.entries.firstOrNull {
                    it.name == obj.optString("concernLevel")
                } ?: RiskSeverity.MODERATE

                AiFinding(
                    id = "finding_${idx}_${abs(title.hashCode())}",
                    title = title,
                    concernLevel = concernLevel,
                    explanation = obj.getString("explanation").trim(),
                    citedEvidenceIds = citedIds,
                    confidence = obj.optString("confidence", "Moderate (Static Evidence)").trim(),
                    limitations = obj.optString(
                        "limitations",
                        "Static inspection only; encrypted runtime traffic contents cannot be viewed."
                    ).trim(),
                    recommendedAction = obj.optString("recommendedAction", "").trim()
                )
            }
        } else {
            emptyList()
        }

        return AiStreamEvent.Completed(
            summary = summary,
            keyTakeaways = takeaways,
            recommendedActions = actions,
            findings = parsedFindings,
            cloudErrorNotice = cloudErrorNotice
        )
    }

    private fun buildDeterministicFallbackReport(
        report: PrivacyReport,
        cloudErrorNotice: String
    ): AiStreamEvent.Completed {
        val findings = mutableListOf<AiFinding>()

        val trackerSdks = report.embeddedSdks.filter {
            it.category in setOf("Advertising", "Attribution", "Analytics")
        }
        val noShareClaims = report.policyDisclosures.filter { item ->
            val combined = "${item.title} ${item.detail}".lowercase()
            "do not collect" in combined ||
                "never collect" in combined ||
                "do not share" in combined ||
                "not share" in combined ||
                "no third-party" in combined ||
                "no data shared" in combined ||
                "stored locally" in combined
        }

        if (noShareClaims.isNotEmpty() && trackerSdks.isNotEmpty()) {
            findings.add(
                AiFinding(
                    id = "fallback_contradiction",
                    title = "Potential Contradiction: 'No Sharing' Policy vs. Embedded Trackers",
                    concernLevel = RiskSeverity.HIGH,
                    explanation = "${report.appName}'s policy states it does not collect or share personal data with third parties, yet static DEX/manifest scanning detected ${trackerSdks.joinToString { it.title }}.",
                    citedEvidenceIds = (noShareClaims.map { it.id } + trackerSdks.map { it.id }).distinct(),
                    confidence = "High (Deterministic Policy vs. Static SDK Match)",
                    limitations = "Cloud AI summary unavailable (using local rule analysis). Static detection proves embedded SDK code, not active runtime transmission or encrypted HTTPS contents.",
                    recommendedAction = "Review app permissions in Android Settings and disable optional analytics or ad personalization."
                )
            )
        }

        val sensitivePerms = report.permissions.filter {
            it.severity == RiskSeverity.HIGH || it.severity == RiskSeverity.MODERATE
        }
        if (sensitivePerms.isNotEmpty()) {
            val highest = sensitivePerms.maxByOrNull { it.severity.ordinal }?.severity ?: RiskSeverity.MODERATE
            findings.add(
                AiFinding(
                    id = "fallback_permissions",
                    title = "Declared Sensitive Permission Capabilities (${sensitivePerms.size})",
                    concernLevel = highest,
                    explanation = "${report.appName} declares ${sensitivePerms.take(4).joinToString { it.title }}. These manifest entries grant access capabilities if authorized, without proving runtime usage.",
                    citedEvidenceIds = sensitivePerms.take(6).map { it.id },
                    confidence = "High (PackageManager Manifest)",
                    limitations = "Requested permissions indicate capability only; runtime permission calls and encrypted traffic are not observed.",
                    recommendedAction = "Open Android App Settings to restrict Location, Camera, Contacts, or Media permissions."
                )
            )
        }

        if (report.embeddedSdks.isNotEmpty() && noShareClaims.isEmpty()) {
            val highestSdk = report.embeddedSdks.maxByOrNull { it.severity.ordinal }?.severity ?: RiskSeverity.MODERATE
            findings.add(
                AiFinding(
                    id = "fallback_sdks",
                    title = "Embedded Third-Party SDK Signatures (${report.embeddedSdks.size})",
                    concernLevel = highestSdk,
                    explanation = "Static APK inspection detected ${report.embeddedSdks.joinToString { "${it.title} (${it.category ?: "SDK"})" }}.",
                    citedEvidenceIds = report.embeddedSdks.map { it.id },
                    confidence = "Moderate-High (Static DEX / Manifest Scan)",
                    limitations = "Static bytecode presence does not verify runtime initialization or encrypted HTTPS payloads." +
                        if (report.policyDisclosures.any { it.id == "pol_external_missing" }) " External privacy policy was not provided." else "",
                    recommendedAction = "Analyze the app's privacy policy URL in the Policy Summary tab to verify disclosures."
                )
            )
        }

        if (findings.isEmpty()) {
            val cited = (report.permissions + report.policyDisclosures).take(4).map { it.id }
            findings.add(
                AiFinding(
                    id = "fallback_minimal",
                    title = "Minimal Permissions & No Trackers Detected",
                    concernLevel = RiskSeverity.LOW,
                    explanation = "${report.appName} declares only low-sensitivity permissions and zero recognized advertising, attribution, or analytics SDKs.",
                    citedEvidenceIds = cited,
                    confidence = "High (Static Manifest & DEX Scan)",
                    limitations = "Encrypted HTTPS traffic and runtime behaviors outside static declarations are not inspected.",
                    recommendedAction = "No immediate permission changes needed."
                )
            )
        }

        val summary = buildString {
            append("Offline fallback analysis for ${report.appName}: inspected ${report.permissions.size} permission(s), ")
            append("${report.embeddedSdks.size} static SDK signature(s), and ${report.policyDisclosures.size} disclosure record(s). ")
            if (noShareClaims.isNotEmpty() && trackerSdks.isNotEmpty()) {
                append("Flagged a potential contradiction between a 'no sharing' policy claim and embedded advertising/analytics SDKs.")
            } else {
                append("Overall static concern is rated ${report.overallSeverity.label}.")
            }
        }

        val takeaways = findings.map { "${it.title}: ${it.explanation.take(140)}" }
        val actions = findings.map { it.recommendedAction }.filter { it.isNotBlank() }.distinct()

        return AiStreamEvent.Completed(
            summary = summary,
            keyTakeaways = takeaways,
            recommendedActions = actions.ifEmpty { listOf("Open App Settings to review granted permissions.") },
            findings = findings,
            cloudErrorNotice = cloudErrorNotice
        )
    }

    private fun buildReportRestSchemaJson(): JSONObject = JSONObject().apply {
        put("type", "OBJECT")
        put(
            "properties",
            JSONObject().apply {
                put("plainLanguageSummary", JSONObject().put("type", "STRING"))
                put(
                    "keyTakeaways",
                    JSONObject().apply {
                        put("type", "ARRAY")
                        put("items", JSONObject().put("type", "STRING"))
                    }
                )
                put(
                    "recommendedActions",
                    JSONObject().apply {
                        put("type", "ARRAY")
                        put("items", JSONObject().put("type", "STRING"))
                    }
                )
                put(
                    "findings",
                    JSONObject().apply {
                        put("type", "ARRAY")
                        put(
                            "items",
                            JSONObject().apply {
                                put("type", "OBJECT")
                                put(
                                    "properties",
                                    JSONObject().apply {
                                        put("title", JSONObject().put("type", "STRING"))
                                        put(
                                            "concernLevel",
                                            JSONObject().apply {
                                                put("type", "STRING")
                                                put("enum", JSONArray(listOf("LOW", "MODERATE", "HIGH")))
                                            }
                                        )
                                        put("explanation", JSONObject().put("type", "STRING"))
                                        put(
                                            "citedEvidenceIds",
                                            JSONObject().apply {
                                                put("type", "ARRAY")
                                                put("items", JSONObject().put("type", "STRING"))
                                            }
                                        )
                                        put("confidence", JSONObject().put("type", "STRING"))
                                        put("limitations", JSONObject().put("type", "STRING"))
                                        put("recommendedAction", JSONObject().put("type", "STRING"))
                                    }
                                )
                                put(
                                    "required",
                                    JSONArray(
                                        listOf(
                                            "title",
                                            "concernLevel",
                                            "explanation",
                                            "citedEvidenceIds",
                                            "confidence",
                                            "limitations",
                                            "recommendedAction"
                                        )
                                    )
                                )
                            }
                        )
                    }
                )
            }
        )
        put(
            "required",
            JSONArray(listOf("plainLanguageSummary", "keyTakeaways", "recommendedActions", "findings"))
        )
    }

    private fun buildPolicyRestSchemaJson(): JSONObject = JSONObject().apply {
        put("type", "OBJECT")
        put(
            "properties",
            JSONObject().apply {
                put(
                    "disclosures",
                    JSONObject().apply {
                        put("type", "ARRAY")
                        put(
                            "items",
                            JSONObject().apply {
                                put("type", "OBJECT")
                                put(
                                    "properties",
                                    JSONObject().apply {
                                        put("title", JSONObject().put("type", "STRING"))
                                        put("detail", JSONObject().put("type", "STRING"))
                                        put(
                                            "severity",
                                            JSONObject().apply {
                                                put("type", "STRING")
                                                put("enum", JSONArray(listOf("LOW", "MODERATE", "HIGH")))
                                            }
                                        )
                                        put("sourceExcerpt", JSONObject().put("type", "STRING"))
                                    }
                                )
                                put(
                                    "required",
                                    JSONArray(listOf("title", "detail", "severity", "sourceExcerpt"))
                                )
                            }
                        )
                    }
                )
            }
        )
        put("required", JSONArray(listOf("disclosures")))
    }

    private fun buildPromptFromReport(report: PrivacyReport): String = buildString {
        appendLine("Analyze this Android app's locally inspected static privacy evidence.")
        appendLine("App Name: ${report.appName}")
        appendLine("Package Name: ${report.packageName}")
        appendLine("Baseline Risk Severity: ${report.overallSeverity.label}")
        appendLine()
        appendLine("EVIDENCE LIST (cite these exact IDs in citedEvidenceIds):")
        appendLine("--- DECLARED_PERMISSION ---")
        if (report.permissions.isEmpty()) {
            appendLine("(None declared)")
        } else {
            report.permissions.take(25).forEach {
                appendLine("- [ID: ${it.id}] [${it.severity.label}] ${it.title} (${it.sourceIdentifier}): ${it.detail}")
            }
        }
        appendLine()
        appendLine("--- STATIC_SDK ---")
        if (report.embeddedSdks.isEmpty()) {
            appendLine("(No known third-party tracking/ad/analytics SDKs detected in DEX or manifest)")
        } else {
            report.embeddedSdks.forEach {
                appendLine("- [ID: ${it.id}] [${it.severity.label}] [${it.category ?: "SDK"}] ${it.title} (${it.sourceIdentifier}): ${it.detail}")
            }
        }
        appendLine()
        appendLine("--- POLICY_DISCLOSURE ---")
        if (report.policyDisclosures.isEmpty()) {
            appendLine("(No external policy disclosures supplied)")
        } else {
            report.policyDisclosures.forEach {
                appendLine("- [ID: ${it.id}] [${it.severity.label}] ${it.title} (${it.sourceIdentifier}): ${it.detail}")
            }
        }
        appendLine()
        appendLine("REQUIREMENTS:")
        appendLine("1. Cite ONLY exact ID strings shown above in [ID: ...] inside each finding's citedEvidenceIds.")
        appendLine("2. Never claim a requested permission was actively used at runtime unless observed evidence proves it.")
        appendLine("3. Check for contradictions between POLICY_DISCLOSURE claims (e.g., claiming no third-party sharing or no data collection) and any detected STATIC_SDK Advertising/Attribution/Analytics trackers, and create a HIGH concern finding if found.")
        appendLine("4. Explicitly note missing evidence (no runtime network capture, or missing external privacy policy if pol_external_missing is present) in limitations.")
    }
}
