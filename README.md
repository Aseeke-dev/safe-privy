<div align="center">
<img width="1200" height="475" alt="GHBanner" src="https://ai.google.dev/static/site-assets/images/share-ais-513315318.png" />
</div>

# Safe Privy 🛡️

Safe Privy inspects installed Android applications locally on-device—analyzing requested permissions, scanning APK DEX bytecode for embedded tracking SDKs, and reviewing privacy policy disclosures—then uses Gemini to translate technical findings into plain-language explanations and actionable steps.
## Download & Live Demo

Download Android APK (Google Drive): [https://drive.google.com/file/d/1LY7LNsdTj0FMNkV4Xnq7-q4HPifkBXba/view?usp=drive_link]

Installation: Download the .apk file on an Android device (Android 8.0+) and allow "Install from unknown sources" when prompted.

Interactive Browser Preview (Google AI Studio): [https://aistudio.google.com/apps/0816cbe3-722a-4077-ba9b-b96fb4813af8?showAssistant=true&showPreview=true&fullscreenApplet=true]

**✨ Key Features**

Local-First On-Device Inspection: Uses Android PackageManager and ZipFile DEX bytecode scanning (classes.dex / classes2.dex) to detect sensitive permissions and 15+ embedded ad, analytics, and attribution SDKs without uploading raw device data.

Evidence-Linked AI Reports: Powered by Gemini, every finding cites exact local evidence IDs, states confidence levels and inspection limitations, and avoids false claims (never treating a requested permission as proof of runtime data access).

Privacy Policy Contradiction Detection: Paste a privacy policy URL or raw text to compare developer disclosures against detected third-party SDKs.

Actionable Privacy Controls: Jump directly to Android's system app settings to revoke permissions, share plain-text audit reports, or wipe all local JSON scan history in one tap.

**🚀 Quick Start Guide (For Judges & Testers)**

Launch Safe Privy on your Android device or in the browser preview.

Choose an Investigation Mode:

Scan Real Apps: Tap Investigate Installed Apps to inspect applications installed on the device (toggle Include System Apps in Inventory if testing on a clean emulator).

Instant Demo Audit: Tap Load Demo Audit on the Home Dashboard to populate three realistic sample profiles (including a high-risk app with a privacy policy contradiction).

Inspect Evidence & Generate AI Report:

Tap any app to review its AI Privacy Report, Requested Permissions, Embedded SDKs, and Privacy Policy Summary.

Expand View Cited Evidence on any finding card to verify the exact underlying technical signal.

**🔑 Optional: Adding a Gemini API Key Manually (Sideload Fallback)**

Sideloaded APKs outside Google Play / AI Studio's cloud emulator may fail Firebase App Check attestation when calling cloud AI models. If you see an App Check or cloud connection notice when generating an AI report:

Get a free API key from Google AI Studio.

Open Safe Privy → Settings.

Paste your key into Direct Gemini API Key (Fallback) and tap Save Key (the key is stored locally in private SharedPreferences on your device).

Re-open any app and tap Generate / Refresh AI Summary.

(Note: Even without an API key or internet connection, Safe Privy automatically falls back to deterministic local findings so reports remain functional offline.)

**🔒 Privacy & Scope Boundaries**

No Root or HTTPS Decryption: Safe Privy never decrypts HTTPS payloads, inspects private message contents, or reads other apps' sandboxed storage.

Local Storage Only: Scan reports and settings are saved locally in app-internal storage (filesDir) and can be permanently deleted anytime under Settings → Delete All Local Reports.
