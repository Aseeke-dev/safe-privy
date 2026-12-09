package com.example.data

import android.content.Context
import android.content.pm.ApplicationInfo
import android.content.pm.PackageInfo
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.drawable.BitmapDrawable
import android.os.Build
import android.util.Log
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import com.example.model.AiFinding
import com.example.model.AppInfo
import com.example.model.EvidenceClass
import com.example.model.EvidenceItem
import com.example.model.PrivacyReport
import com.example.model.RiskSeverity
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.InputStream
import java.net.HttpURLConnection
import java.net.URL
import java.nio.charset.StandardCharsets
import java.util.zip.ZipFile
import kotlin.math.abs

private const val TAG = "AppInspectorRepo"
private const val MAX_DEX_READ_BYTES = 8 * 1024 * 1024 // 8 MB cap per DEX entry
private const val POLICY_FETCH_TIMEOUT_MS = 10_000
private const val MAX_POLICY_HTML_BYTES = 512 * 1024
private const val MAX_REDIRECT_HOPS = 5
private const val BROWSER_USER_AGENT =
    "Mozilla/5.0 (Linux; Android 14; Pixel 8) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/124.0.0.0 Mobile Safari/537.36"

class AppInspectorRepository(private val context: Context) {

    private val packageManager: PackageManager = context.packageManager

    suspend fun scanInstalledApps(): List<AppInfo> = withContext(Dispatchers.IO) {
        val packages = getInstalledPackagesCompat(PackageManager.GET_PERMISSIONS)
        val now = System.currentTimeMillis()

        packages.mapNotNull { pkgInfo ->
            val appInfo = pkgInfo.applicationInfo ?: return@mapNotNull null
            val isSystem = (appInfo.flags and ApplicationInfo.FLAG_SYSTEM) != 0 ||
                (appInfo.flags and ApplicationInfo.FLAG_UPDATED_SYSTEM_APP) != 0
            val label = runCatching {
                packageManager.getApplicationLabel(appInfo).toString()
            }.getOrDefault(pkgInfo.packageName)
            val permCount = pkgInfo.requestedPermissions?.size ?: 0

            AppInfo(
                packageName = pkgInfo.packageName,
                appName = label.ifBlank { pkgInfo.packageName },
                versionName = pkgInfo.versionName ?: "Unknown",
                isSystemApp = isSystem,
                requestedPermissionCount = permCount,
                isDemoEntry = false,
                lastInspectedEpochMs = now
            )
        }.sortedWith(
            compareBy<AppInfo> { it.isSystemApp }
                .thenByDescending { it.requestedPermissionCount }
                .thenBy { it.appName.lowercase() }
        )
    }

    suspend fun inspectInstalledApp(app: AppInfo): PrivacyReport = withContext(Dispatchers.IO) {
        val flags = PackageManager.GET_PERMISSIONS or
            PackageManager.GET_SERVICES or
            PackageManager.GET_RECEIVERS or
            PackageManager.GET_PROVIDERS or
            PackageManager.GET_META_DATA

        val pkgInfo = getPackageInfoCompat(app.packageName, flags)
        val permissions = extractPermissionEvidence(pkgInfo)
        val dexSdks = scanApkDexForSdks(pkgInfo?.applicationInfo?.sourceDir)
        val manifestSdks = extractManifestSdkEvidence(pkgInfo)
        val sdks = mergeSdkEvidence(dexSdks, manifestSdks)
        val disclosures = extractLocalPolicyDisclosures(pkgInfo)

        val allItems = permissions + sdks + disclosures
        val overallSeverity = when {
            allItems.count { it.severity == RiskSeverity.HIGH } >= 2 ||
                (permissions.any { it.severity == RiskSeverity.HIGH } &&
                    sdks.any { it.severity == RiskSeverity.HIGH }) ->
                RiskSeverity.HIGH
            allItems.any { it.severity == RiskSeverity.HIGH || it.severity == RiskSeverity.MODERATE } ->
                RiskSeverity.MODERATE
            else -> RiskSeverity.LOW
        }

        val initialSummary = buildLocalBaselineSummary(
            appName = app.appName,
            permissions = permissions,
            sdks = sdks,
            disclosures = disclosures,
            overallSeverity = overallSeverity
        )

        PrivacyReport(
            packageName = app.packageName,
            appName = app.appName,
            generatedAtEpochMs = System.currentTimeMillis(),
            overallSeverity = overallSeverity,
            aiPlainLanguageSummary = initialSummary,
            aiKeyTakeaways = buildLocalBaselineTakeaways(permissions, sdks, disclosures),
            aiRecommendedActions = buildLocalBaselineActions(permissions, sdks),
            permissions = permissions,
            embeddedSdks = sdks,
            policyDisclosures = disclosures,
            findings = buildLocalBaselineFindings(permissions, sdks, disclosures),
            isAiGenerated = false
        )
    }

    suspend fun fetchPolicyTextFromUrl(urlString: String): String = withContext(Dispatchers.IO) {
        var currentUrl = URL(urlString.trim())
        var hops = 0

        while (hops < MAX_REDIRECT_HOPS) {
            val connection = (currentUrl.openConnection() as HttpURLConnection).apply {
                requestMethod = "GET"
                connectTimeout = POLICY_FETCH_TIMEOUT_MS
                readTimeout = POLICY_FETCH_TIMEOUT_MS
                instanceFollowRedirects = true
                setRequestProperty("User-Agent", BROWSER_USER_AGENT)
                setRequestProperty(
                    "Accept",
                    "text/html,application/xhtml+xml,text/plain;q=0.9,*/*;q=0.8"
                )
                setRequestProperty("Accept-Language", "en-US,en;q=0.9")
            }

            try {
                val status = connection.responseCode
                if (status in listOf(301, 302, 303, 307, 308)) {
                    val location = connection.getHeaderField("Location")
                    if (location.isNullOrBlank()) {
                        throw IllegalStateException("HTTP $status redirect missing Location header.")
                    }
                    currentUrl = URL(currentUrl, location)
                    hops++
                    continue
                }

                if (status != HttpURLConnection.HTTP_OK) {
                    val statusMsg = connection.responseMessage?.takeIf { it.isNotBlank() } ?: "Error"
                    throw IllegalStateException(
                        "Failed to fetch policy URL: HTTP $status ($statusMsg)."
                    )
                }

                val rawHtml = connection.inputStream.use { input ->
                    readCappedBytes(input, MAX_POLICY_HTML_BYTES).toString(StandardCharsets.UTF_8)
                }
                val cleaned = cleanHtmlToReadableText(rawHtml)
                if (cleaned.isBlank()) {
                    throw IllegalStateException("No readable policy text was found at $currentUrl.")
                }
                return@withContext cleaned
            } finally {
                connection.disconnect()
            }
        }

        throw IllegalStateException("Too many HTTP redirects while fetching policy URL.")
    }

    fun extractLocalPolicyDisclosuresFallback(
        policyText: String,
        sourceLabel: String
    ): List<EvidenceItem> {
        val normalized = policyText.replace(Regex("\\s+"), " ").trim()
        if (normalized.isEmpty()) return emptyList()

        val sentences = normalized
            .split(Regex("(?<=[.!?])\\s+"))
            .map { it.trim() }
            .filter { it.length >= 20 }

        val rules = listOf(
            Triple(
                "No Personal Data Collection / No Third-Party Sharing Claim",
                listOf(
                    "do not collect",
                    "never collect",
                    "do not sell",
                    "never sell",
                    "do not share",
                    "not share",
                    "no third-party",
                    "stored locally"
                ),
                RiskSeverity.LOW
            ),
            Triple(
                "Third-Party Advertising & Tracking Disclosure",
                listOf("advertis", "ad partner", "admob", "targeted ads", "cross-context", "tracking"),
                RiskSeverity.HIGH
            ),
            Triple(
                "Analytics & Telemetry Disclosure",
                listOf("analytics", "telemetry", "usage data", "crash report", "diagnostics", "measurement"),
                RiskSeverity.MODERATE
            ),
            Triple(
                "Location & Media Collection Disclosure",
                listOf("location", "gps", "geolocation", "coarse location", "microphone", "camera", "photos"),
                RiskSeverity.MODERATE
            ),
            Triple(
                "Data Retention & Deletion Policy",
                listOf("retain", "retention", "delete", "deletion", "erase", "opt out"),
                RiskSeverity.LOW
            )
        )

        val results = mutableListOf<EvidenceItem>()
        rules.forEachIndexed { index, (title, keywords, severity) ->
            val match = sentences.firstOrNull { sentence ->
                val lower = sentence.lowercase()
                keywords.any { kw -> kw in lower }
            }
            if (match != null) {
                results.add(
                    EvidenceItem(
                        id = "pol_local_${index}_${abs(match.hashCode())}",
                        evidenceClass = EvidenceClass.POLICY_DISCLOSURE,
                        title = title,
                        detail = match.take(280),
                        severity = severity,
                        sourceIdentifier = sourceLabel
                    )
                )
            }
        }

        if (results.isEmpty()) {
            results.add(
                EvidenceItem(
                    id = "pol_local_summary_${abs(normalized.hashCode())}",
                    evidenceClass = EvidenceClass.POLICY_DISCLOSURE,
                    title = "Submitted Policy Excerpt",
                    detail = normalized.take(320),
                    severity = RiskSeverity.LOW,
                    sourceIdentifier = sourceLabel
                )
            )
        }
        return results
    }

    suspend fun loadAppIcon(packageName: String): ImageBitmap? = withContext(Dispatchers.IO) {
        runCatching {
            val drawable = packageManager.getApplicationIcon(packageName)
            val targetSize = 96
            val bitmap = if (drawable is BitmapDrawable && drawable.bitmap != null) {
                Bitmap.createScaledBitmap(drawable.bitmap, targetSize, targetSize, true)
            } else {
                Bitmap.createBitmap(targetSize, targetSize, Bitmap.Config.ARGB_8888).also { bmp ->
                    val canvas = Canvas(bmp)
                    drawable.setBounds(0, 0, targetSize, targetSize)
                    drawable.draw(canvas)
                }
            }
            bitmap.asImageBitmap()
        }.getOrNull()
    }

    fun loadDemoAuditFixtures(): Pair<List<AppInfo>, List<PrivacyReport>> {
        val now = System.currentTimeMillis()

        // 1. BrightFlash Torch & Editor (High Concern — Contradiction Demo)
        val brightFlashApp = AppInfo(
            packageName = "com.demo.brightflash.editor",
            appName = "BrightFlash Torch & Editor",
            versionName = "3.4.1",
            isSystemApp = false,
            requestedPermissionCount = 7,
            isDemoEntry = true,
            lastInspectedEpochMs = now
        )
        val brightFlashPerms = listOf(
            EvidenceItem(
                id = "perm_bf_location",
                evidenceClass = EvidenceClass.DECLARED_PERMISSION,
                title = "Precise Location (GPS)",
                detail = "Grants the capability to read exact GPS coordinates if authorized by the user; static inspection cannot verify runtime access.",
                severity = RiskSeverity.HIGH,
                sourceIdentifier = "android.permission.ACCESS_FINE_LOCATION"
            ),
            EvidenceItem(
                id = "perm_bf_contacts",
                evidenceClass = EvidenceClass.DECLARED_PERMISSION,
                title = "Contacts Access",
                detail = "Grants the capability to read names, numbers, and emails in your address book when granted; does not indicate contacts were actively read.",
                severity = RiskSeverity.HIGH,
                sourceIdentifier = "android.permission.READ_CONTACTS"
            ),
            EvidenceItem(
                id = "perm_bf_camera",
                evidenceClass = EvidenceClass.DECLARED_PERMISSION,
                title = "Camera Hardware",
                detail = "Grants the capability to access the camera flash and photo capture hardware while authorized.",
                severity = RiskSeverity.MODERATE,
                sourceIdentifier = "android.permission.CAMERA"
            )
        )
        val brightFlashSdks = listOf(
            EvidenceItem(
                id = "sdk_bf_fb_ads",
                evidenceClass = EvidenceClass.STATIC_SDK,
                title = "Meta Audience Network",
                detail = "Detected com.facebook.ads advertising monetization package signature in classes.dex.",
                severity = RiskSeverity.HIGH,
                sourceIdentifier = "DEX classes.dex: com.facebook.ads",
                category = "Advertising"
            ),
            EvidenceItem(
                id = "sdk_bf_appsflyer",
                evidenceClass = EvidenceClass.STATIC_SDK,
                title = "AppsFlyer Attribution",
                detail = "Detected com.appsflyer attribution package signature in classes.dex.",
                severity = RiskSeverity.HIGH,
                sourceIdentifier = "DEX classes.dex: com.appsflyer",
                category = "Attribution"
            ),
            EvidenceItem(
                id = "sdk_bf_applovin",
                evidenceClass = EvidenceClass.STATIC_SDK,
                title = "AppLovin",
                detail = "Detected com.applovin ad mediation package signature in classes2.dex.",
                severity = RiskSeverity.HIGH,
                sourceIdentifier = "DEX classes2.dex: com.applovin",
                category = "Advertising"
            )
        )
        val brightFlashPolicy = listOf(
            EvidenceItem(
                id = "pol_bf_no_share",
                evidenceClass = EvidenceClass.POLICY_DISCLOSURE,
                title = "Policy Claims No Personal Data Collection or Sharing",
                detail = "We do not collect personal data or share information with third parties.",
                severity = RiskSeverity.LOW,
                sourceIdentifier = "demo_brightflash_policy"
            )
        )
        val brightFlashFindings = listOf(
            AiFinding(
                id = "find_bf_contradiction",
                title = "Contradiction: 'No Sharing' Policy vs. Ad & Attribution SDKs",
                concernLevel = RiskSeverity.HIGH,
                explanation = "BrightFlash's policy states it does not collect personal data or share information with third parties, yet static DEX inspection detected Meta Audience Network, AppsFlyer Attribution, and AppLovin advertising SDKs.",
                citedEvidenceIds = listOf("pol_bf_no_share", "sdk_bf_fb_ads", "sdk_bf_appsflyer", "sdk_bf_applovin"),
                confidence = "High (Static DEX + Policy Claim)",
                limitations = "Static inspection proves these SDKs are compiled into the APK, but cannot inspect encrypted HTTPS payloads to confirm whether data is transmitted at runtime.",
                recommendedAction = "Keep unnecessary permissions denied and consider an offline flashlight utility without ad SDKs."
            ),
            AiFinding(
                id = "find_bf_over_privileged",
                title = "Sensitive Location & Contacts Capabilities for a Torch/Editor",
                concernLevel = RiskSeverity.HIGH,
                explanation = "Declares ACCESS_FINE_LOCATION and READ_CONTACTS capabilities alongside CAMERA. While static analysis cannot confirm runtime access, location and contacts are not core to flashlight operation.",
                citedEvidenceIds = listOf("perm_bf_location", "perm_bf_contacts", "perm_bf_camera"),
                confidence = "High (Manifest Declarations)",
                limitations = "Declared permissions indicate capability only; runtime permission usage is not recorded.",
                recommendedAction = "Open Android App Settings to deny Contacts and Precise Location while allowing Camera only while using the app."
            )
        )
        val brightFlashReport = PrivacyReport(
            packageName = brightFlashApp.packageName,
            appName = brightFlashApp.appName,
            generatedAtEpochMs = now,
            overallSeverity = RiskSeverity.HIGH,
            aiPlainLanguageSummary = "BrightFlash Torch & Editor declares high-sensitivity Location and Contacts capabilities alongside three advertising/attribution SDKs (Meta Audience Network, AppsFlyer, AppLovin), directly contradicting its policy claim of no third-party data sharing.",
            aiKeyTakeaways = listOf(
                "Policy claims no personal data collection or third-party sharing, contradicting 3 detected ad/attribution SDKs.",
                "Requests Precise Location and Contacts permissions beyond core flashlight functionality.",
                "Encrypted network payloads cannot be inspected locally."
            ),
            aiRecommendedActions = listOf(
                "Open App Settings and deny Location and Contacts permissions.",
                "Set Camera permission to 'Ask every time' or 'While using the app'."
            ),
            permissions = brightFlashPerms,
            embeddedSdks = brightFlashSdks,
            policyDisclosures = brightFlashPolicy,
            findings = brightFlashFindings,
            isAiGenerated = true
        )

        // 2. ShopQuick Deals (Moderate Concern — Aligned Ad-Supported Disclosure)
        val shopQuickApp = AppInfo(
            packageName = "com.demo.shopquick.deals",
            appName = "ShopQuick Deals",
            versionName = "5.2.0",
            isSystemApp = false,
            requestedPermissionCount = 5,
            isDemoEntry = true,
            lastInspectedEpochMs = now
        )
        val shopQuickPerms = listOf(
            EvidenceItem(
                id = "perm_sq_location",
                evidenceClass = EvidenceClass.DECLARED_PERMISSION,
                title = "Precise Location (GPS)",
                detail = "Grants capability to query exact GPS location for nearby store offers if permitted by the user.",
                severity = RiskSeverity.HIGH,
                sourceIdentifier = "android.permission.ACCESS_FINE_LOCATION"
            ),
            EvidenceItem(
                id = "perm_sq_media",
                evidenceClass = EvidenceClass.DECLARED_PERMISSION,
                title = "Shared Media Images Access",
                detail = "Grants capability to read user-selected or shared photos for receipt/coupon uploads when granted.",
                severity = RiskSeverity.MODERATE,
                sourceIdentifier = "android.permission.READ_MEDIA_IMAGES"
            )
        )
        val shopQuickSdks = listOf(
            EvidenceItem(
                id = "sdk_sq_admob",
                evidenceClass = EvidenceClass.STATIC_SDK,
                title = "Google AdMob",
                detail = "Detected com.google.android.gms.ads advertising SDK signature in classes.dex.",
                severity = RiskSeverity.MODERATE,
                sourceIdentifier = "DEX classes.dex: com.google.android.gms.ads",
                category = "Advertising"
            ),
            EvidenceItem(
                id = "sdk_sq_mixpanel",
                evidenceClass = EvidenceClass.STATIC_SDK,
                title = "Mixpanel Analytics",
                detail = "Detected com.mixpanel product analytics SDK signature in classes.dex.",
                severity = RiskSeverity.MODERATE,
                sourceIdentifier = "DEX classes.dex: com.mixpanel",
                category = "Analytics"
            )
        )
        val shopQuickPolicy = listOf(
            EvidenceItem(
                id = "pol_sq_ad_supported",
                evidenceClass = EvidenceClass.POLICY_DISCLOSURE,
                title = "Ad-Supported & Analytics Disclosure",
                detail = "Discloses collecting location for nearby deals and using Google AdMob and Mixpanel analytics to support free offers.",
                severity = RiskSeverity.MODERATE,
                sourceIdentifier = "demo_shopquick_policy"
            )
        )
        val shopQuickFindings = listOf(
            AiFinding(
                id = "find_sq_aligned",
                title = "Ad-Supported SDKs Match Policy Disclosures",
                concernLevel = RiskSeverity.MODERATE,
                explanation = "Google AdMob and Mixpanel Analytics detected in DEX bytecode align with ShopQuick's stated ad-supported and analytics policy disclosure.",
                citedEvidenceIds = listOf("sdk_sq_admob", "sdk_sq_mixpanel", "pol_sq_ad_supported"),
                confidence = "High (Static DEX + Policy)",
                limitations = "Static analysis cannot observe encrypted ad-network requests or verify opt-out enforcement at runtime.",
                recommendedAction = "Disable personalized ads in Android Privacy Settings if you prefer non-targeted offers."
            ),
            AiFinding(
                id = "find_sq_permissions",
                title = "Precise Location & Media Capabilities",
                concernLevel = RiskSeverity.MODERATE,
                explanation = "Declares ACCESS_FINE_LOCATION and READ_MEDIA_IMAGES capabilities for store proximity and receipt scans; declaration does not prove continuous access.",
                citedEvidenceIds = listOf("perm_sq_location", "perm_sq_media"),
                confidence = "High (Manifest Declarations)",
                limitations = "Runtime permission access frequency is not captured.",
                recommendedAction = "Use 'Approximate' location or 'Allow limited access' for photos in Android App Settings."
            )
        )
        val shopQuickReport = PrivacyReport(
            packageName = shopQuickApp.packageName,
            appName = shopQuickApp.appName,
            generatedAtEpochMs = now,
            overallSeverity = RiskSeverity.MODERATE,
            aiPlainLanguageSummary = "ShopQuick Deals uses Google AdMob and Mixpanel Analytics consistently with its ad-supported policy disclosure, while declaring Precise Location and Media Images capabilities for local deals.",
            aiKeyTakeaways = listOf(
                "Detected Google AdMob and Mixpanel Analytics align with the submitted policy.",
                "Requests Precise Location and Media Images capabilities.",
                "Encrypted HTTPS payloads are not inspected."
            ),
            aiRecommendedActions = listOf(
                "Switch Location to Approximate or 'Ask every time' in App Settings.",
                "Use Android's selected-photos access if prompted for media."
            ),
            permissions = shopQuickPerms,
            embeddedSdks = shopQuickSdks,
            policyDisclosures = shopQuickPolicy,
            findings = shopQuickFindings,
            isAiGenerated = true
        )

        // 3. NotePad Offline (Low Concern — Minimal & Local-Only)
        val notePadApp = AppInfo(
            packageName = "com.demo.notepad.offline",
            appName = "NotePad Offline",
            versionName = "2.1.0",
            isSystemApp = false,
            requestedPermissionCount = 2,
            isDemoEntry = true,
            lastInspectedEpochMs = now
        )
        val notePadPerms = listOf(
            EvidenceItem(
                id = "perm_np_biometric",
                evidenceClass = EvidenceClass.DECLARED_PERMISSION,
                title = "Biometric Authentication",
                detail = "Grants capability to lock private notes locally via Android BiometricPrompt.",
                severity = RiskSeverity.LOW,
                sourceIdentifier = "android.permission.USE_BIOMETRIC"
            ),
            EvidenceItem(
                id = "perm_np_vibrate",
                evidenceClass = EvidenceClass.DECLARED_PERMISSION,
                title = "Haptic Feedback",
                detail = "Grants capability to trigger subtle touch feedback; involves no personal data.",
                severity = RiskSeverity.LOW,
                sourceIdentifier = "android.permission.VIBRATE"
            )
        )
        val notePadSdks = emptyList<EvidenceItem>()
        val notePadPolicy = listOf(
            EvidenceItem(
                id = "pol_np_local",
                evidenceClass = EvidenceClass.POLICY_DISCLOSURE,
                title = "Local-Only Storage & Zero Network Policy",
                detail = "All notes stay stored locally on your device with no network transmission or third-party analytics.",
                severity = RiskSeverity.LOW,
                sourceIdentifier = "demo_notepad_policy"
            )
        )
        val notePadFindings = listOf(
            AiFinding(
                id = "find_np_clean",
                title = "Minimal Permissions & Zero Trackers Verified",
                concernLevel = RiskSeverity.LOW,
                explanation = "NotePad Offline declares only minimal local permissions (USE_BIOMETRIC and VIBRATE) and contains zero advertising, attribution, or analytics SDKs—consistent with its local-only policy.",
                citedEvidenceIds = listOf("perm_np_biometric", "perm_np_vibrate", "pol_np_local"),
                confidence = "High (Manifest + DEX + Policy)",
                limitations = "Inspection applies only to the analyzed build version; encrypted traffic is not applicable without network capability.",
                recommendedAction = "No permission changes needed."
            )
        )
        val notePadReport = PrivacyReport(
            packageName = notePadApp.packageName,
            appName = notePadApp.appName,
            generatedAtEpochMs = now,
            overallSeverity = RiskSeverity.LOW,
            aiPlainLanguageSummary = "NotePad Offline requests only minimal non-sensitive permissions and contains zero third-party advertising or tracking SDKs, matching its local-only storage disclosure.",
            aiKeyTakeaways = listOf(
                "Zero advertising, attribution, or analytics SDKs found in DEX scan.",
                "Only local Biometric and Vibrate capabilities declared.",
                "Fully consistent with local-only privacy disclosure."
            ),
            aiRecommendedActions = listOf(
                "No privacy action required."
            ),
            permissions = notePadPerms,
            embeddedSdks = notePadSdks,
            policyDisclosures = notePadPolicy,
            findings = notePadFindings,
            isAiGenerated = true
        )

        return listOf(brightFlashApp, shopQuickApp, notePadApp) to
            listOf(brightFlashReport, shopQuickReport, notePadReport)
    }

    private fun scanApkDexForSdks(sourceDir: String?): List<EvidenceItem> {
        if (sourceDir.isNullOrBlank()) return emptyList()
        val found = mutableListOf<EvidenceItem>()
        val seenNames = mutableSetOf<String>()

        try {
            ZipFile(sourceDir).use { zip ->
                val dexEntries = listOf("classes.dex", "classes2.dex")
                for (entryName in dexEntries) {
                    try {
                        val entry = zip.getEntry(entryName) ?: continue
                        val bytes = zip.getInputStream(entry).use { input ->
                            readCappedBytes(input, MAX_DEX_READ_BYTES)
                        }
                        SDK_SIGNATURES.forEach { sig ->
                            if (sig.sdkName !in seenNames && matchesAnySignature(bytes, sig.prefixes)) {
                                seenNames.add(sig.sdkName)
                                found.add(
                                    EvidenceItem(
                                        id = "sdk_dex_${abs(sig.sdkName.hashCode())}",
                                        evidenceClass = EvidenceClass.STATIC_SDK,
                                        title = sig.sdkName,
                                        detail = "${sig.description} Detected statically in $entryName bytecode (capped 8 MB scan).",
                                        severity = sig.severity,
                                        sourceIdentifier = "DEX $entryName: ${sig.prefixes.first()}",
                                        category = sig.category
                                    )
                                )
                            }
                        }
                    } catch (e: SecurityException) {
                        Log.w(TAG, "Protected DEX entry $entryName in $sourceDir", e)
                    } catch (e: IOException) {
                        Log.w(TAG, "I/O error reading DEX entry $entryName in $sourceDir", e)
                    }
                }
            }
        } catch (e: SecurityException) {
            Log.w(TAG, "Access denied reading protected APK at $sourceDir", e)
        } catch (e: IOException) {
            Log.w(TAG, "Unable to open APK ZipFile at $sourceDir", e)
        } catch (e: Exception) {
            Log.w(TAG, "Unexpected error scanning DEX at $sourceDir", e)
        }

        return found
    }

    private fun extractManifestSdkEvidence(pkgInfo: PackageInfo?): List<EvidenceItem> {
        if (pkgInfo == null) return emptyList()
        val componentNames = buildList {
            pkgInfo.services?.forEach { add(it.name) }
            pkgInfo.receivers?.forEach { add(it.name) }
            pkgInfo.providers?.forEach { add(it.name) }
            pkgInfo.applicationInfo?.metaData?.keySet()?.forEach { add(it) }
        }

        val matched = mutableListOf<EvidenceItem>()
        val seenSdks = mutableSetOf<String>()

        SDK_SIGNATURES.forEach { sig ->
            val hit = componentNames.firstOrNull { name ->
                sig.prefixes.any { prefix -> name.contains(prefix, ignoreCase = true) }
            }
            if (hit != null && seenSdks.add(sig.sdkName)) {
                matched.add(
                    EvidenceItem(
                        id = "sdk_manifest_${abs(sig.sdkName.hashCode())}",
                        evidenceClass = EvidenceClass.STATIC_SDK,
                        title = sig.sdkName,
                        detail = "${sig.description} Declared in manifest components.",
                        severity = sig.severity,
                        sourceIdentifier = hit,
                        category = sig.category
                    )
                )
            }
        }
        return matched
    }

    private fun mergeSdkEvidence(
        dexSdks: List<EvidenceItem>,
        manifestSdks: List<EvidenceItem>
    ): List<EvidenceItem> {
        val byTitle = linkedMapOf<String, EvidenceItem>()
        dexSdks.forEach { byTitle[it.title] = it }
        manifestSdks.forEach { item ->
            if (!byTitle.containsKey(item.title)) {
                byTitle[item.title] = item
            }
        }
        return byTitle.values.sortedByDescending { it.severity.ordinal }
    }

    private fun extractPermissionEvidence(pkgInfo: PackageInfo?): List<EvidenceItem> {
        val perms = pkgInfo?.requestedPermissions ?: return emptyList()
        return perms.distinct().mapIndexed { index, perm ->
            val descriptor = describePermission(perm)
            EvidenceItem(
                id = "perm_${index}_${abs(perm.hashCode())}",
                evidenceClass = EvidenceClass.DECLARED_PERMISSION,
                title = descriptor.title,
                detail = descriptor.detail,
                severity = descriptor.severity,
                sourceIdentifier = perm
            )
        }.sortedByDescending { it.severity.ordinal }
    }

    private fun extractLocalPolicyDisclosures(pkgInfo: PackageInfo?): List<EvidenceItem> {
        if (pkgInfo == null) return emptyList()
        val appInfo = pkgInfo.applicationInfo
        val items = mutableListOf<EvidenceItem>()

        val allowsBackup = appInfo != null && (appInfo.flags and ApplicationInfo.FLAG_ALLOW_BACKUP) != 0
        items.add(
            EvidenceItem(
                id = "pol_backup",
                evidenceClass = EvidenceClass.POLICY_DISCLOSURE,
                title = if (allowsBackup) "Android Backup Enabled" else "Android Backup Disabled",
                detail = if (allowsBackup) {
                    "Manifest declares allowBackup=true; local app files may be included in Android backup unless excluded."
                } else {
                    "Manifest declares allowBackup=false, excluding app storage from standard backups."
                },
                severity = if (allowsBackup) RiskSeverity.MODERATE else RiskSeverity.LOW,
                sourceIdentifier = "android:allowBackup=$allowsBackup"
            )
        )

        val usesCleartext = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M && appInfo != null) {
            (appInfo.flags and ApplicationInfo.FLAG_USES_CLEARTEXT_TRAFFIC) != 0
        } else {
            false
        }
        items.add(
            EvidenceItem(
                id = "pol_cleartext",
                evidenceClass = EvidenceClass.POLICY_DISCLOSURE,
                title = if (usesCleartext) "Cleartext HTTP Permitted" else "Encrypted Transport Enforced",
                detail = if (usesCleartext) {
                    "Manifest allows unencrypted HTTP transport; encrypted traffic contents remain invisible."
                } else {
                    "Defaults to HTTPS/TLS transport; encrypted traffic contents cannot be viewed."
                },
                severity = if (usesCleartext) RiskSeverity.HIGH else RiskSeverity.LOW,
                sourceIdentifier = "android:usesCleartextTraffic=$usesCleartext"
            )
        )

        items.add(
            EvidenceItem(
                id = "pol_external_missing",
                evidenceClass = EvidenceClass.POLICY_DISCLOSURE,
                title = "External Privacy Policy Not Yet Analyzed",
                detail = "No external developer privacy policy text or URL has been submitted for this app yet.",
                severity = RiskSeverity.LOW,
                sourceIdentifier = "policy_not_supplied"
            )
        )

        return items
    }

    private fun buildLocalBaselineSummary(
        appName: String,
        permissions: List<EvidenceItem>,
        sdks: List<EvidenceItem>,
        disclosures: List<EvidenceItem>,
        overallSeverity: RiskSeverity
    ): String {
        val highCount = (permissions + sdks + disclosures).count { it.severity == RiskSeverity.HIGH }
        return buildString {
            append("$appName declares ${permissions.size} permission(s) and ${sdks.size} statically detected SDK signature(s). ")
            when (overallSeverity) {
                RiskSeverity.HIGH -> append("Static inspection found $highCount high-sensitivity signal(s) worth reviewing.")
                RiskSeverity.MODERATE -> append("Static inspection found moderate privacy capabilities.")
                RiskSeverity.LOW -> append("Only low-sensitivity permissions or baseline signals were observed.")
            }
            append(" Generate the AI Report or submit a privacy policy URL for contradiction analysis.")
        }
    }

    private fun buildLocalBaselineTakeaways(
        permissions: List<EvidenceItem>,
        sdks: List<EvidenceItem>,
        disclosures: List<EvidenceItem>
    ): List<String> {
        val list = mutableListOf<String>()
        val highPerms = permissions.filter { it.severity == RiskSeverity.HIGH }
        if (highPerms.isNotEmpty()) {
            list.add("Declared high-sensitivity capabilities: ${highPerms.joinToString { it.title }}.")
        }
        if (sdks.isNotEmpty()) {
            list.add("DEX & manifest scan found SDKs: ${sdks.joinToString { "${it.title} (${it.category ?: "SDK"})" }}.")
        } else {
            list.add("No known ad or analytics SDK signatures detected in scanned DEX/manifest components.")
        }
        disclosures.firstOrNull()?.let { list.add(it.detail) }
        return list
    }

    private fun buildLocalBaselineActions(
        permissions: List<EvidenceItem>,
        sdks: List<EvidenceItem>
    ): List<String> {
        val actions = mutableListOf<String>()
        if (permissions.any { it.severity == RiskSeverity.HIGH }) {
            actions.add("Review sensitive permissions in Android App Settings and restrict unused access.")
        }
        if (sdks.any { it.category == "Advertising" || it.category == "Attribution" }) {
            actions.add("Paste the app's Privacy Policy URL in the Policy Summary tab to check for tracker contradictions.")
        }
        if (actions.isEmpty()) {
            actions.add("Run AI Report for an evidence-linked assessment.")
        }
        return actions
    }

    private fun buildLocalBaselineFindings(
        permissions: List<EvidenceItem>,
        sdks: List<EvidenceItem>,
        disclosures: List<EvidenceItem>
    ): List<AiFinding> {
        val findings = mutableListOf<AiFinding>()
        val highPerms = permissions.filter { it.severity == RiskSeverity.HIGH }
        if (highPerms.isNotEmpty()) {
            findings.add(
                AiFinding(
                    id = "baseline_perms",
                    title = "High-Sensitivity Declared Capabilities",
                    concernLevel = RiskSeverity.HIGH,
                    explanation = "Manifest declares ${highPerms.joinToString { it.title }}. These permissions grant access capabilities if approved, though static inspection does not prove runtime usage.",
                    citedEvidenceIds = highPerms.take(4).map { it.id },
                    confidence = "High (Manifest)",
                    limitations = "Static inspection only; runtime permission usage and encrypted network payloads cannot be observed.",
                    recommendedAction = "Open App Settings to inspect or revoke unneeded permissions."
                )
            )
        }
        if (sdks.isNotEmpty()) {
            val topSeverity = sdks.maxByOrNull { it.severity.ordinal }?.severity ?: RiskSeverity.MODERATE
            findings.add(
                AiFinding(
                    id = "baseline_sdks",
                    title = "Embedded Third-Party SDK Signatures Found",
                    concernLevel = topSeverity,
                    explanation = "DEX/manifest inspection detected ${sdks.joinToString { "${it.title} (${it.category ?: "SDK"})" }}.",
                    citedEvidenceIds = sdks.take(4).map { it.id },
                    confidence = "Moderate-High (Static DEX Scan)",
                    limitations = "Presence in DEX bytecode does not confirm whether an SDK is initialized or actively transmitting data at runtime." +
                        if (disclosures.any { it.id == "pol_external_missing" }) " External privacy policy has not been analyzed yet." else "",
                    recommendedAction = "Submit the app's privacy policy URL in the Policy Summary tab and run AI Analysis."
                )
            )
        }
        return findings
    }

    private fun readCappedBytes(input: InputStream, maxBytes: Int): ByteArray {
        val buffer = ByteArray(16 * 1024)
        val out = ByteArrayOutputStream()
        var total = 0
        while (total < maxBytes) {
            val toRead = minOf(buffer.size, maxBytes - total)
            val read = input.read(buffer, 0, toRead)
            if (read <= 0) break
            out.write(buffer, 0, read)
            total += read
        }
        return out.toByteArray()
    }

    private fun matchesAnySignature(haystack: ByteArray, prefixes: List<String>): Boolean {
        for (prefix in prefixes) {
            val dottedBytes = prefix.toByteArray(StandardCharsets.US_ASCII)
            if (containsBytes(haystack, dottedBytes)) return true
            val slashBytes = prefix.replace('.', '/').toByteArray(StandardCharsets.US_ASCII)
            if (containsBytes(haystack, slashBytes)) return true
        }
        return false
    }

    private fun containsBytes(haystack: ByteArray, needle: ByteArray): Boolean {
        if (needle.isEmpty() || haystack.size < needle.size) return false
        val first = needle[0]
        val limit = haystack.size - needle.size
        var i = 0
        while (i <= limit) {
            if (haystack[i] == first) {
                var match = true
                var j = 1
                while (j < needle.size) {
                    if (haystack[i + j] != needle[j]) {
                        match = false
                        break
                    }
                    j++
                }
                if (match) return true
            }
            i++
        }
        return false
    }

    private fun cleanHtmlToReadableText(html: String): String {
        val withoutBlocks = html
            .replace(Regex("(?is)<script[^>]*>.*?</script>"), " ")
            .replace(Regex("(?is)<style[^>]*>.*?</style>"), " ")
            .replace(Regex("(?is)<noscript[^>]*>.*?</noscript>"), " ")
            .replace(Regex("(?is)<!--.*?-->"), " ")
        val withoutTags = withoutBlocks.replace(Regex("<[^>]+>"), " ")
        return withoutTags
            .replace("&nbsp;", " ")
            .replace("&amp;", "&")
            .replace("&quot;", "\"")
            .replace("&#39;", "'")
            .replace("&lt;", "<")
            .replace("&gt;", ">")
            .replace(Regex("\\s+"), " ")
            .trim()
    }

    @Suppress("DEPRECATION")
    private fun getInstalledPackagesCompat(flags: Int): List<PackageInfo> {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            packageManager.getInstalledPackages(PackageManager.PackageInfoFlags.of(flags.toLong()))
        } else {
            packageManager.getInstalledPackages(flags)
        }
    }

    @Suppress("DEPRECATION")
    private fun getPackageInfoCompat(packageName: String, flags: Int): PackageInfo? {
        return runCatching {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                packageManager.getPackageInfo(
                    packageName,
                    PackageManager.PackageInfoFlags.of(flags.toLong())
                )
            } else {
                packageManager.getPackageInfo(packageName, flags)
            }
        }.getOrNull()
    }

    private data class PermissionDescriptor(
        val title: String,
        val detail: String,
        val severity: RiskSeverity
    )

    private fun describePermission(permission: String): PermissionDescriptor {
        val shortName = permission.substringAfterLast('.')
        return when (permission) {
            "android.permission.ACCESS_BACKGROUND_LOCATION" -> PermissionDescriptor(
                "Background Location Access",
                "Grants the capability to read device location even when the app is not open on screen. Declaring this permission does not by itself prove location was accessed.",
                RiskSeverity.HIGH
            )
            "android.permission.ACCESS_FINE_LOCATION" -> PermissionDescriptor(
                "Precise Location (GPS)",
                "Grants the capability to obtain exact GPS coordinates when authorized by the user; static inspection cannot verify runtime access.",
                RiskSeverity.HIGH
            )
            "android.permission.ACCESS_COARSE_LOCATION" -> PermissionDescriptor(
                "Approximate Location",
                "Grants the capability to estimate city or neighborhood location if permitted.",
                RiskSeverity.MODERATE
            )
            "android.permission.READ_CONTACTS", "android.permission.WRITE_CONTACTS" -> PermissionDescriptor(
                "Contacts Access",
                "Grants the capability to read or update entries in your address book when granted; does not indicate whether contacts were read.",
                RiskSeverity.HIGH
            )
            "android.permission.RECORD_AUDIO" -> PermissionDescriptor(
                "Microphone Recording",
                "Grants the capability to capture audio from the device microphone while authorized.",
                RiskSeverity.HIGH
            )
            "android.permission.CAMERA" -> PermissionDescriptor(
                "Camera Hardware",
                "Grants the capability to access device cameras for photos or video if granted by the user.",
                RiskSeverity.MODERATE
            )
            "android.permission.READ_SMS", "android.permission.RECEIVE_SMS", "android.permission.SEND_SMS" -> PermissionDescriptor(
                "SMS Messages Access",
                "Grants the capability to read, receive, or send SMS text messages if permitted.",
                RiskSeverity.HIGH
            )
            "android.permission.READ_CALL_LOG", "android.permission.READ_PHONE_STATE" -> PermissionDescriptor(
                "Call Log & Phone State",
                "Grants the capability to read call history or telephony identifiers when authorized.",
                RiskSeverity.HIGH
            )
            "android.permission.READ_EXTERNAL_STORAGE", "android.permission.WRITE_EXTERNAL_STORAGE" -> PermissionDescriptor(
                "Shared Storage Access",
                "Grants the capability to read files from shared device storage if authorized.",
                RiskSeverity.MODERATE
            )
            "android.permission.READ_MEDIA_IMAGES", "android.permission.READ_MEDIA_VIDEO" -> PermissionDescriptor(
                "Shared Media Images Access",
                "Grants the capability to read photos or media files stored on the device when granted.",
                RiskSeverity.MODERATE
            )
            "android.permission.SYSTEM_ALERT_WINDOW" -> PermissionDescriptor(
                "Display Over Other Apps",
                "Grants the capability to draw floating overlays above other active applications.",
                RiskSeverity.HIGH
            )
            "android.permission.PACKAGE_USAGE_STATS" -> PermissionDescriptor(
                "App Usage Access",
                "Grants the capability to view statistics on which apps are opened and for how long if enabled in Special App Access.",
                RiskSeverity.HIGH
            )
            "android.permission.QUERY_ALL_PACKAGES" -> PermissionDescriptor(
                "Query Installed Apps",
                "Grants the capability to list installed applications visible on the device.",
                RiskSeverity.MODERATE
            )
            "android.permission.POST_NOTIFICATIONS" -> PermissionDescriptor(
                "Post Notifications",
                "Grants the capability to display alerts in the notification shade.",
                RiskSeverity.LOW
            )
            "android.permission.INTERNET" -> PermissionDescriptor(
                "Internet Access",
                "Grants the capability to open network sockets and communicate over the internet.",
                RiskSeverity.LOW
            )
            "android.permission.ACCESS_NETWORK_STATE", "android.permission.ACCESS_WIFI_STATE" -> PermissionDescriptor(
                "Network & Wi-Fi State",
                "Grants the capability to check active Wi-Fi or cellular connectivity state.",
                RiskSeverity.LOW
            )
            "android.permission.USE_BIOMETRIC", "android.permission.USE_FINGERPRINT" -> PermissionDescriptor(
                "Biometric Authentication",
                "Grants the capability to prompt hardware biometric authentication locally.",
                RiskSeverity.LOW
            )
            else -> PermissionDescriptor(
                title = shortName.replace('_', ' ').lowercase()
                    .replaceFirstChar { it.uppercase() },
                detail = "Grants declared capability for $permission when permitted by Android.",
                severity = RiskSeverity.LOW
            )
        }
    }

    private data class SdkSignature(
        val sdkName: String,
        val prefixes: List<String>,
        val category: String,
        val description: String,
        val severity: RiskSeverity
    )

    companion object {
        private val SDK_SIGNATURES = listOf(
            SdkSignature(
                sdkName = "Meta Audience Network",
                prefixes = listOf("com.facebook.ads"),
                category = "Advertising",
                description = "Advertising monetization and audience targeting SDK.",
                severity = RiskSeverity.HIGH
            ),
            SdkSignature(
                sdkName = "Google AdMob",
                prefixes = listOf("com.google.android.gms.ads"),
                category = "Advertising",
                description = "Mobile ad serving and monetization SDK.",
                severity = RiskSeverity.MODERATE
            ),
            SdkSignature(
                sdkName = "AppsFlyer Attribution",
                prefixes = listOf("com.appsflyer"),
                category = "Attribution",
                description = "Mobile install attribution and campaign analytics SDK.",
                severity = RiskSeverity.HIGH
            ),
            SdkSignature(
                sdkName = "Adjust Analytics",
                prefixes = listOf("com.adjust.sdk"),
                category = "Attribution",
                description = "Mobile attribution and marketing measurement SDK.",
                severity = RiskSeverity.HIGH
            ),
            SdkSignature(
                sdkName = "Branch Deep Linking",
                prefixes = listOf("io.branch"),
                category = "Attribution",
                description = "Cross-channel deep linking and referral attribution SDK.",
                severity = RiskSeverity.MODERATE
            ),
            SdkSignature(
                sdkName = "Mixpanel Analytics",
                prefixes = listOf("com.mixpanel"),
                category = "Analytics",
                description = "Product analytics and user event tracking SDK.",
                severity = RiskSeverity.MODERATE
            ),
            SdkSignature(
                sdkName = "Amplitude",
                prefixes = listOf("com.amplitude"),
                category = "Analytics",
                description = "Behavioral product analytics SDK.",
                severity = RiskSeverity.MODERATE
            ),
            SdkSignature(
                sdkName = "OneSignal Push/Tracking",
                prefixes = listOf("com.onesignal"),
                category = "Analytics",
                description = "Push notification and audience segmentation SDK.",
                severity = RiskSeverity.MODERATE
            ),
            SdkSignature(
                sdkName = "Braze",
                prefixes = listOf("com.braze", "com.appboy"),
                category = "Analytics",
                description = "Customer engagement and lifecycle messaging SDK.",
                severity = RiskSeverity.MODERATE
            ),
            SdkSignature(
                sdkName = "Sentry Crash Reporting",
                prefixes = listOf("io.sentry"),
                category = "Crash Reporting",
                description = "Application error monitoring and crash trace reporting SDK.",
                severity = RiskSeverity.LOW
            ),
            SdkSignature(
                sdkName = "Firebase Crashlytics",
                prefixes = listOf("com.google.firebase.crashlytics"),
                category = "Crash Reporting",
                description = "Crash diagnostics and stability reporting SDK.",
                severity = RiskSeverity.LOW
            ),
            SdkSignature(
                sdkName = "Flurry Analytics",
                prefixes = listOf("com.flurry"),
                category = "Analytics",
                description = "Mobile session analytics and monetization measurement SDK.",
                severity = RiskSeverity.MODERATE
            ),
            SdkSignature(
                sdkName = "Unity Ads",
                prefixes = listOf("com.unity3d.ads"),
                category = "Advertising",
                description = "In-app video and interstitial advertising network SDK.",
                severity = RiskSeverity.HIGH
            ),
            SdkSignature(
                sdkName = "AppLovin",
                prefixes = listOf("com.applovin"),
                category = "Advertising",
                description = "Mobile ad mediation and programmatic ad network SDK.",
                severity = RiskSeverity.HIGH
            ),
            SdkSignature(
                sdkName = "ironSource",
                prefixes = listOf("com.ironsource"),
                category = "Advertising",
                description = "Ad mediation and mobile monetization SDK.",
                severity = RiskSeverity.HIGH
            ),
            SdkSignature(
                sdkName = "Firebase Analytics",
                prefixes = listOf("com.google.firebase.analytics", "com.google.android.gms.measurement"),
                category = "Analytics",
                description = "App usage measurement and event telemetry SDK.",
                severity = RiskSeverity.MODERATE
            )
        )
    }
}
