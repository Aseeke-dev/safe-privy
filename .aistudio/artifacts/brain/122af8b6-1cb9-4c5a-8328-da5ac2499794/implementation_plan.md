# Safe Privy — Physical-Device AI Resilience & Phase 3 Demo Polish

This update hardens Gemini execution on sideloaded physical devices with a 3-tier AI pipeline (Direct Gemini API Key fallback, Firebase AI Logic, and deterministic local findings with transparent error banners), resolves protected-APK and HTTP redirect edge cases, and adds final Phase 3 demo capabilities.

## User Review & Critical Decisions

> [!IMPORTANT]
> **Confirmed Decisions from Clarification**:
> - **Supported Model Pairing**: Uses `gemini-3.5-flash-lite` as primary and `gemini-4-hydrogen` as fallback (replacing deprecated `gemini-2.5-flash`).
> - **Inspection Scope & Limitations Banner**: Starts collapsed by default at the top of the AI Privacy Report tab with a tap-to-expand toggle.
> - **Demo Audit Fixtures**: Replaces prior demo apps cleanly with the 3 showcase apps (*BrightFlash Torch & Editor*, *ShopQuick Deals*, and *NotePad Offline*).
> - **Direct API Key Management**: Stored locally in private `SharedPreferences` with explicit **Save** and **Clear** actions in Settings (never hardcoded in source code).

---

## 1. Overview & Core Concept

- **3-Tier Physical-Device AI Resilience**: Sideloaded APKs on physical Android devices often fail Firebase App Check attestation. Users can now optionally paste a personal Gemini API key in Settings; when absent or if cloud calls fail, Safe Privy cascades cleanly to Firebase AI Logic and finally to a deterministic local finding generator—always surfacing any underlying exception in a dismissible error banner.
- **Hackathon Demo Polish**: Adds realistic contradiction-ready demo apps, an expandable scope/limitations explainer, one-tap sample policy chips, and plain-text report sharing via Android's system share sheet.

---

## 2. User Experience & Visual Design

### Key User Flows

1. **Settings — Direct Gemini API Key (Fallback)**:
   - A new card in `SettingsScreen` provides a password-masked text field (`Direct Gemini API Key (Fallback)`) with a show/hide eye toggle, **Save Key** button, and **Clear Key** button.
   - Displays live status (`Direct Key Saved` vs `Using Firebase AI Logic`) persisted in private `SharedPreferences`.
2. **AI Privacy Report Tab — Scope Banner, Resilient Execution & Error Transparency**:
   - **Collapsible Scope & Limitations Card** (collapsed by default) sits at the top of the tab, clarifying that declared permissions represent capability (not proven runtime access), static SDKs reflect embedded code (not guaranteed transmission), and encrypted HTTPS payloads are never inspected.
   - **Dismissible Exception Banner** appears whenever cloud AI encounters an error (e.g., App Check 403, invalid API key, or offline timeout), showing the exact exception message alongside deterministic fallback `AiFinding` cards so the report is never blank.
   - **Share Report Icon Button** in the top app bar exports app metadata, overall concern level, findings (including confidence & limitations), and recommended actions via `Intent.ACTION_SEND`.
3. **Privacy Policy Summary Tab — Quick-Fill Policy Chips**:
   - Two action/suggestion chips sit directly above the policy text field:
     - **"Sample: 'No Data Shared' Claim"**
     - **"Sample: Standard Ad-Supported Policy"**
   - Tapping either chip populates the input box immediately for rapid contradiction or alignment testing.
4. **Demo Audit Fixtures**:
   - **Load Demo Audit** clears previous demo fixtures and loads *BrightFlash Torch & Editor* (High Concern contradiction demo), *ShopQuick Deals* (Moderate Concern ad-supported demo), and *NotePad Offline* (Low Concern offline-only demo).

---

## 3. Key Product Decisions & Trade-Offs

- **Decision 1: 3-Tier Cascade (`Direct REST` -> `Firebase.ai` -> `Deterministic Findings`)**
  - *Chosen Approach*: When a Direct Gemini API Key is present in `SharedPreferences`, `PrivacyAiRepository` calls `generativelanguage.googleapis.com/v1beta/models/gemini-3.5-flash-lite:generateContent` via `HttpURLConnection` on `Dispatchers.IO`; otherwise (or on failure) it invokes `Firebase.ai` (`gemini-3.5-flash-lite` -> `gemini-4-hydrogen`), stripping any markdown code fences before JSON parsing. If both cloud paths fail, deterministic findings are synthesized from the app's real `EvidenceItem`s and paired with a dismissible error banner showing the exact exception.
  - *Why*: Guarantees reliable live demos on sideloaded phones while preserving transparent error visibility and offline usability.
  - *Alternatives Considered*: Failing with an empty screen on App Check 403 (blocks sideloaded physical-device testing).

- **Decision 2: Protected System APK & Redirect Hardening**
  - *Chosen Approach*: Wrap `ZipFile` DEX reads in targeted `SecurityException` / `IOException` catches so unreadable system APKs still return permissions and manifest disclosures. Upgrade `HttpURLConnection` policy fetching to handle redirects (including HTTP-to-HTTPS hops), supply a standard browser `User-Agent`, and throw descriptive messages on non-200 HTTP status codes.

---

## 4. Technical Architecture & Data Strategy

### 3-Tier AI Execution & Data Flow

```text
┌───────────────────────────────────────────────────────────────────────────┐
│                      AppInvestigationScreen & Settings                    │
│  - Direct API Key (SharedPrefs)   - Quick-Fill Policy Chips               │
│  - Collapsible Scope Card         - Dismissible Error Banner              │
│  - Share Report (ACTION_SEND)     - AiFinding Cards + Cited Evidence      │
└───────────────────┬───────────────────────────────────────┬───────────────┘
                    ▼                                       ▼
┌───────────────────────────────────────┐ ┌─────────────────────────────────┐
│     PrivacyAiRepository (3-Tier)      │ │     AppInspectorRepository      │
│ 1. Direct REST (gemini-3.5-flash-lite)│ │ - ZipFile DEX scan (catches     │
│    via HttpURLConnection if key saved │ │   SecurityException/IOException)│
│ 2. Firebase.ai (3.5-flash-lite ->     │ │ - HttpURLConnection w/ browser  │
│    4-hydrogen) + fence stripping      │ │   User-Agent & redirect support │
│ 3. Deterministic local AiFindings     │ │ - 3 Phase-3 Demo Audit apps     │
│    + exact exception for error banner │ │                                 │
└───────────────────────────────────────┘ └─────────────────────────────────┘
```

### Interactive Component & State Mapping

- **Settings Key Controls**: Saving a key trims whitespace and writes to `SharedPreferences`; clearing removes the key and resets state immediately.
- **Policy Quick-Fill Chips**: Updating `policyInput` via chip tap clears prior policy error banners so the user can tap **Analyze Policy Text / URL** right away.
- **Share Report Action**: Formats the active `PrivacyReport` into a structured plain-text summary and launches an Android `ACTION_SEND` chooser safely.
