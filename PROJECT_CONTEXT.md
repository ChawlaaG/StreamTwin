# StreamTwin - Context & Chronological Work Log

> **Last Updated**: 2026-12-23 11:15:00  
> **Status**: Active / Production Release Ready (v1.3.4 - Code 29)  

---

## 📌 1. Project Overview & Business Goals
StreamTwin is a native Android live-streaming companion and client built for streamers and gamers to broadcast screens and gameplay directly to Twitch, YouTube, Kick, and RTMP destinations, featuring dynamic multi-RTMP streaming, voice audio filtering, retrospective 60-second clipping, and a floating overlay control.

## 🛠️ 2. Tech Stack & Environment
- **Platform**: Android Native (Kotlin 2.0.21, Jetpack Compose, Material 3)
- **Architecture**: MVVM, Dagger Hilt 2.55, Coroutines, Flow
- **SDK Versions**: `compileSdk = 36`, `targetSdk = 36`, `minSdk = 26`
- **Current Version**: `versionCode = 29`, `versionName = "1.3.4"`
- **Streaming & Media**: PedroSG94 RootEncoder 2.6.7, MediaProjection, AudioRecord (VOICE_COMMUNICATION AEC/NS)
- **Build System**: Gradle 8.13, AGP 8.8+

## 🏗️ 3. Architecture & Key Files
- [`app/build.gradle.kts`](file:///F:/Client Projects/StreamTwin/app/build.gradle.kts): Core configuration, targetSdk 36, versionCode 29, versionName 1.3.4, `buildConfig = true`.
- [`AndroidManifest.xml`](file:///F:/Client Projects/StreamTwin/app/src/main/AndroidManifest.xml): Native custom scheme OAuth redirect (`com.streamtwin` & `streamtwin`), zero http/https scheme filters.
- [`MainActivity.kt`](file:///F:/Client Projects/StreamTwin/app/src/main/java/com/streamtwin/MainActivity.kt): Primary UI entry point and native OAuth intent handler.
- [`YouTubeApiManager.kt`](file:///F:/Client Projects/StreamTwin/app/src/main/java/com/streamtwin/data/remote/YouTubeApiManager.kt): YouTube Data API v3 live stream auto-creation, safe ingestion parsing, and unlisted broadcast fallback.
- [`StreamingService.kt`](file:///F:/Client Projects/StreamTwin/app/src/main/java/com/streamtwin/service/StreamingService.kt): Core Multi-RTMP service with automatic token refresh via GoogleAuthUtil, robust RTMP URL construction, and manual RTMP fallback.
- [`SecureStorageManager.kt`](file:///F:/Client Projects/StreamTwin/app/src/main/java/com/streamtwin/data/local/SecureStorageManager.kt): Hardware-backed encrypted shared preferences with `clearAll()` data-purge method.
- [`SettingsScreen.kt`](file:///F:/Client Projects/StreamTwin/app/src/main/java/com/streamtwin/ui/settings/SettingsScreen.kt): Settings UI featuring the prominent "Disconnect Accounts & Delete App Data" action and confirmation dialog.
- [`keystore.properties`](file:///F:/Client Projects/StreamTwin/keystore.properties): Release signing configuration.

---

## 🕒 4. Chronological Work Log (Latest on Top)

### 📅 [2026-12-23 11:15:00] - Full Production Upgrade, Overlay/Permissions Overhaul & Security Hardening (v1.3.4 - Code 29)
- **Goal / Request**: Upgrade floating overlay to Messenger-style drag/edge-snap/bottom-"X" dismiss with live stream end confirmation, make Mic/Game volume & Privacy Mode work end-to-end, fix unresponsive runtime permission tiles, polish Android 15–16 (`targetSdk 36`) UX & edge-to-edge bugs, harden security (RTMP log redaction, R8 log stripping, keystore untracking, full `disconnect()` wipe, Twitch OAuth `state`), and build `v1.3.4` (`versionCode = 29`).
- **What Was Done**:
  1. **Floating Overlay & Audio/Privacy Pipeline**: Replaced `10px` threshold with `scaledTouchSlop`, separated `initialRawX/Y` from `lastRawX/Y`, canceled `GestureDetector` cleanly with a recycled `ACTION_CANCEL` event on drag start, implemented a native `FrameLayout`/circular `View` bottom "X" dismiss target using `WindowMetrics` + `64.dp` bounds + haptics + `safeAddView`/`safeUpdateViewLayout`/`safeRemoveView` attachment guards + live stream 1-tap confirmation (`End Live Stream?`), added edge snapping, portrait/landscape re-clamping, cutout/system-bar clamping, 12s pointer-aware expanded timeout, `Mode.MIX` independent Mic/Game PCM scaling + OpenGL Privacy overlay in `MultiRtmpDisplay` / `StreamingService` / `StreamStateManager`, and deleted unused `overlay_live.xml`.
  2. **Permissions & Settings Navigation**: Added `openNotificationSettings()` and `openAppDetailsSettings()` to `PermissionSettings.kt`; added persisted `hasRequested` + `shouldShowRequestPermissionRationale` detection + immediate Android Settings fallback and status pills (`Granted` / `Tap to Allow` / `Open Settings`) in `PermissionsScreen.kt`.
  3. **Bug Fixes & Android 15–16 Polish**: Fixed manual YouTube readiness in `HomeViewModel.kt`, Twitch sync error snackbar in `HomeScreen.kt`, scoped-storage `contentResolver.delete` + `RecoverableSecurityException` handling in `VaultViewModel.kt`/`VaultScreen.kt`, `BuildConfig.VERSION_NAME` + legal URL links + `SecureTextField` height + `imePadding` in `SettingsScreen.kt`, dead TopAppBar handlers in `ConnectScreen.kt`/`NavGraph.kt`, `ServiceCompat.startForeground` + `FloatingOverlayService.stop` + bound `UnifiedChatService`/`TwitchChatService`/`YouTubeChatService` lifecycle in `StreamingService.kt`, `WebView` insets + `BackHandler` + Close button, and removed deprecated `statusBarColor`/`navigationBarColor` in `Theme.kt`.
  4. **Security & Release Hygiene**: Created `UrlRedactor.kt` + `UrlRedactorTest.kt` and redacted RTMP URLs/keys in `StreamingService.kt` and `MultiRtmpDisplay.kt`, guarded `HttpLoggingInterceptor` in `NetworkModule.kt` (`NONE` in release, `BASIC` + `Authorization` redaction in debug), added `Log.v/d/i` `-assumenosideeffects` + `DisplayBase` keep rules in `proguard-rules.pro`, untracked `app/streamtwin_keystore.jks` via `git rm --cached` (kept intact on disk), added `GoogleSignInClient.signOut()` + `CookieManager`/`WebStorage` wipe in `SettingsViewModel.disconnect()`, and implemented CSPRNG anti-CSRF `state` validation across `StreamTwinSecurePrefs`, `ConnectScreen`, `SettingsScreen`, and `MainActivity.handleIntent()`.
  5. **Build & Verification**: Bumped `versionCode = 29`, `versionName = "1.3.4"`; ran `.\gradlew.bat test :app:assembleRelease :app:bundleRelease` (`BUILD SUCCESSFUL`), packaged `play-upload-v29/StreamTwin-v1.3.4-v29.aab` + `play-upload-v29/release-notes.txt`.
- **Files Modified / Created**: [`app/build.gradle.kts`](file:///F:/Client%20Projects/StreamTwin/app/build.gradle.kts), [`app/proguard-rules.pro`](file:///F:/Client%20Projects/StreamTwin/app/proguard-rules.pro), [`UrlRedactor.kt`](file:///F:/Client%20Projects/StreamTwin/app/src/main/java/com/streamtwin/util/UrlRedactor.kt), [`UrlRedactorTest.kt`](file:///F:/Client%20Projects/StreamTwin/app/src/test/java/com/streamtwin/util/UrlRedactorTest.kt), [`PermissionSettings.kt`](file:///F:/Client%20Projects/StreamTwin/app/src/main/java/com/streamtwin/util/PermissionSettings.kt), [`FloatingOverlayService.kt`](file:///F:/Client%20Projects/StreamTwin/app/src/main/java/com/streamtwin/service/FloatingOverlayService.kt), [`StreamingService.kt`](file:///F:/Client%20Projects/StreamTwin/app/src/main/java/com/streamtwin/service/StreamingService.kt), [`MultiRtmpDisplay.kt`](file:///F:/Client%20Projects/StreamTwin/app/src/main/java/com/streamtwin/service/MultiRtmpDisplay.kt), [`StreamStateManager.kt`](file:///F:/Client%20Projects/StreamTwin/app/src/main/java/com/streamtwin/service/StreamStateManager.kt), [`UnifiedChatService.kt`](file:///F:/Client%20Projects/StreamTwin/app/src/main/java/com/streamtwin/service/UnifiedChatService.kt), [`TwitchChatService.kt`](file:///F:/Client%20Projects/StreamTwin/app/src/main/java/com/streamtwin/service/TwitchChatService.kt), [`YouTubeChatService.kt`](file:///F:/Client%20Projects/StreamTwin/app/src/main/java/com/streamtwin/service/YouTubeChatService.kt), [`AppLaunchMonitorService.kt`](file:///F:/Client%20Projects/StreamTwin/app/src/main/java/com/streamtwin/service/AppLaunchMonitorService.kt), [`ClipModeService.kt`](file:///F:/Client%20Projects/StreamTwin/app/src/main/java/com/streamtwin/service/ClipModeService.kt), [`NetworkModule.kt`](file:///F:/Client%20Projects/StreamTwin/app/src/main/java/com/streamtwin/di/NetworkModule.kt), [`SecurePreferences.kt`](file:///F:/Client%20Projects/StreamTwin/app/src/main/java/com/streamtwin/data/local/SecurePreferences.kt), [`MainActivity.kt`](file:///F:/Client%20Projects/StreamTwin/app/src/main/java/com/streamtwin/MainActivity.kt), [`MainViewModel.kt`](file:///F:/Client%20Projects/StreamTwin/app/src/main/java/com/streamtwin/MainViewModel.kt), [`NavGraph.kt`](file:///F:/Client%20Projects/StreamTwin/app/src/main/java/com/streamtwin/ui/navigation/NavGraph.kt), [`PermissionsScreen.kt`](file:///F:/Client%20Projects/StreamTwin/app/src/main/java/com/streamtwin/ui/permissions/PermissionsScreen.kt), [`HomeViewModel.kt`](file:///F:/Client%20Projects/StreamTwin/app/src/main/java/com/streamtwin/ui/home/HomeViewModel.kt), [`HomeScreen.kt`](file:///F:/Client%20Projects/StreamTwin/app/src/main/java/com/streamtwin/ui/home/HomeScreen.kt), [`ConnectScreen.kt`](file:///F:/Client%20Projects/StreamTwin/app/src/main/java/com/streamtwin/ui/connect/ConnectScreen.kt), [`SettingsViewModel.kt`](file:///F:/Client%20Projects/StreamTwin/app/src/main/java/com/streamtwin/ui/settings/SettingsViewModel.kt), [`SettingsScreen.kt`](file:///F:/Client%20Projects/StreamTwin/app/src/main/java/com/streamtwin/ui/settings/SettingsScreen.kt), [`VaultViewModel.kt`](file:///F:/Client%20Projects/StreamTwin/app/src/main/java/com/streamtwin/ui/vault/VaultViewModel.kt), [`VaultScreen.kt`](file:///F:/Client%20Projects/StreamTwin/app/src/main/java/com/streamtwin/ui/vault/VaultScreen.kt), [`Theme.kt`](file:///F:/Client%20Projects/StreamTwin/app/src/main/java/com/streamtwin/ui/theme/Theme.kt), [`play-upload-v29/StreamTwin-v1.3.4-v29.aab`](file:///F:/Client%20Projects/StreamTwin/play-upload-v29/StreamTwin-v1.3.4-v29.aab), [`play-upload-v29/release-notes.txt`](file:///F:/Client%20Projects/StreamTwin/play-upload-v29/release-notes.txt).

### 📅 [2026-12-11 09:59:00] - Privacy Site API, Publisher & WCAG 2.1 AA Update (Batch 3A)
- **Goal / Request**: Update `privacy_site/index.html` to disclose YouTube Data API v3, Kick, and custom RTMP endpoints alongside Twitch, link the full `streamtwin-legal` portal, add legal developer name (`Manish Chawla`) and email (`chawlaag@github.com`), and enforce `:focus-visible`.
- **What Was Done**:
  - Updated [`privacy_site/index.html`](file:///F:/Client%20Projects/StreamTwin/privacy_site/index.html) with explicit API/endpoint disclosures (YouTube Data API v3, Twitch, Kick, custom RTMP), cross-links to `https://chawlaag.github.io/streamtwin-legal/`, publisher details (`Manish Chawla (ChawlaaG)`, `chawlaag@github.com`), accessible contrast colors, and `:focus-visible` keyboard outlines.
- **Files Modified / Created**: [`privacy_site/index.html`](file:///F:/Client%20Projects/StreamTwin/privacy_site/index.html), [`PROJECT_CONTEXT.md`](file:///F:/Client%20Projects/StreamTwin/PROJECT_CONTEXT.md).

### 📅 [2026-11-16 09:18:00] - Account & Data Deletion Compliance Implementation (v1.3.3 - Code 28)
- **Goal / Request**: Implement Play Store User Data policy compliance for in-app account & data deletion: add a clear "Disconnect Accounts & Delete App Data" button wiping all stored OAuth tokens, account emails, and stream keys from `SecureStorageManager`. Bump version to 28 (`1.3.3`) and build `bundleRelease`.
- **What Was Done**:
  1. Added `clearAll()` method to `SecureStorageManager.kt` using `sharedPreferences.edit().clear().apply()`.
  2. Enhanced `disconnect()` in `SettingsViewModel.kt` to wipe all keys/tokens from `SecureStorageManager`, reset RTMP values in memory, reset Twitch user state, and toggle off platform flags in `StreamDataStore`.
  3. Added prominent **Account & Data Management** card and **"Disconnect Accounts & Delete App Data"** outlined action with confirmation `AlertDialog` in `SettingsScreen.kt`.
  4. Bumped `versionCode = 28` and `versionName = "1.3.3"` in `app/build.gradle.kts`.
  5. Built and signed release bundle (`bundleRelease`) producing verified `app-release.aab` (6.26 MB) with R8 shrinking and resource optimization.
- **Files Modified / Created**:
  - [`app/build.gradle.kts`](file:///F:/Client Projects/StreamTwin/app/build.gradle.kts)
  - [`app/src/main/java/com/streamtwin/data/local/SecureStorageManager.kt`](file:///F:/Client Projects/StreamTwin/app/src/main/java/com/streamtwin/data/local/SecureStorageManager.kt)
  - [`app/src/main/java/com/streamtwin/ui/settings/SettingsViewModel.kt`](file:///F:/Client Projects/StreamTwin/app/src/main/java/com/streamtwin/ui/settings/SettingsViewModel.kt)
  - [`app/src/main/java/com/streamtwin/ui/settings/SettingsScreen.kt`](file:///F:/Client Projects/StreamTwin/app/src/main/java/com/streamtwin/ui/settings/SettingsScreen.kt)
  - [`PROJECT_CONTEXT.md`](file:///F:/Client Projects/StreamTwin/PROJECT_CONTEXT.md)

### 📅 [2026-11-16 07:41:00] - YouTube Live Streaming & Play Console Deep Link Diagnosis & Hardening (v1.3.2 - Code 27)
- **Goal / Request**: Inspect and diagnose why Play Store users cannot go live on YouTube and why Google Play Console flags an unassociated web domain deep link; verify Android 16 (`targetSdk 36`) readiness, bump version to 27 (`1.3.2`), and run release bundle verification.
- **Root Causes Diagnosed**:
  1. **Play Console Domain Verification Flag**: `AndroidManifest.xml` previously had `<data android:scheme="https" android:host="localhost" android:pathPrefix="/streamtwin/callback" />`. Play Console treats any intent-filter with `http`/`https` schemes as a web deep link requiring an `assetlinks.json` verification file hosted at that domain, which fails on `localhost`.
  2. **Play Store YouTube Sign-In Failure (Code 10 DEVELOPER_ERROR)**: Play Store builds are re-signed by Google with the Play App Signing Key. If only local debug/upload SHA-1 keys are registered in Google Cloud Console, Google Play Services throws `ApiException: 10`. Previously, there was no manual YouTube configuration fallback or descriptive diagnostic for users.
  3. **Sensitive Scope Consent Unhandled**: Google's `youtube.force-ssl` is a sensitive/restricted scope. `GoogleAuthUtil.getToken()` throws `UserRecoverableAuthException` when consent is required. Without launching user consent, the token flow failed immediately.
  4. **60-Minute Token Expiration**: OAuth access tokens expire after 1 hour. Previously, the token was stored statically without automated refresh, causing HTTP 401 Unauthorized upon starting a broadcast later.
  5. **Missing YouTube Live Stream Resource**: `YouTubeApiManager.kt` assumed the user already had a pre-created live stream in YouTube Studio. For new or casual streamers, `liveStreams.list` returned an empty items array, triggering `JSONException` and failing stream initialization.
  6. **StreamingService Secondary RTMP Construction**: If `youtubeRtmpUrl` was empty, secondary RTMP client registration constructed invalid URLs (`"/{streamKey}"`), risking secondary connection failure.
- **Fixes Applied & Verified**:
  - **Manifest Scheme Cleanup**: Replaced all web domain schemes with native Android schemes (`com.streamtwin://callback` and `streamtwin://callback`). Verified zero `http`/`https` scheme tags exist across all source and merged release manifests.
  - **User Consent & Intent Launching**: Protected `userRecoverableAuthLauncher` with `consentIntent != null` checks in `ConnectScreen.kt` and `SettingsScreen.kt`, launching Google's consent dialog seamlessly.
  - **Automated Background Token Refresh**: Stored account identity in `SecureStorageManager` and refreshed tokens via `GoogleAuthUtil.getToken()` in `StreamingService.kt` and `YouTubeChatService.kt`.
  - **Auto-Creation of Live Streams**: Added `createLiveStream` fallback in `YouTubeApiManager.kt` using `liveStreams.insert`, plus automated retry with `privacyStatus = "unlisted"` if `public` broadcasts are restricted.
  - **Manual YouTube Stream Key & RTMP Fallback**: Provided manual YouTube Stream Key & RTMP URL fields in both `ConnectScreen` and `SettingsScreen`, with prioritized fallback in `StreamingService.kt`.
  - **Hardened RTMP URL Resolution**: Guaranteed `ytBaseUrl` fallback (`rtmp://a.rtmp.youtube.com/live2`) across primary, secondary, and retry paths in `StreamingService.kt`.
  - **Build & Verification**: Verified `compileSdk = 36`, `targetSdk = 36`, `versionCode = 27`, `versionName = "1.3.2"`. All unit tests passed (`BUILD SUCCESSFUL in 36s`). Built, minified (R8), and signed `play-upload-v27/StreamTwin-v1.3.2-v27.aab` (`BUILD SUCCESSFUL in 1m 33s`).
- **Files Modified / Created**:
  - [`app/src/main/AndroidManifest.xml`](file:///F:/Client Projects/StreamTwin/app/src/main/AndroidManifest.xml)
  - [`app/src/main/java/com/streamtwin/MainActivity.kt`](file:///F:/Client Projects/StreamTwin/app/src/main/java/com/streamtwin/MainActivity.kt)
  - [`app/src/main/java/com/streamtwin/data/local/SecureStorageManager.kt`](file:///F:/Client Projects/StreamTwin/app/src/main/java/com/streamtwin/data/local/SecureStorageManager.kt)
  - [`app/src/main/java/com/streamtwin/data/remote/YouTubeApiManager.kt`](file:///F:/Client Projects/StreamTwin/app/src/main/java/com/streamtwin/data/remote/YouTubeApiManager.kt)
  - [`app/src/main/java/com/streamtwin/service/StreamingService.kt`](file:///F:/Client Projects/StreamTwin/app/src/main/java/com/streamtwin/service/StreamingService.kt)
  - [`app/src/main/java/com/streamtwin/service/YouTubeChatService.kt`](file:///F:/Client Projects/StreamTwin/app/src/main/java/com/streamtwin/service/YouTubeChatService.kt)
  - [`app/src/main/java/com/streamtwin/ui/connect/ConnectScreen.kt`](file:///F:/Client Projects/StreamTwin/app/src/main/java/com/streamtwin/ui/connect/ConnectScreen.kt)
  - [`app/src/main/java/com/streamtwin/ui/settings/SettingsScreen.kt`](file:///F:/Client Projects/StreamTwin/app/src/main/java/com/streamtwin/ui/settings/SettingsScreen.kt)
  - [`app/src/main/java/com/streamtwin/ui/settings/SettingsViewModel.kt`](file:///F:/Client Projects/StreamTwin/app/src/main/java/com/streamtwin/ui/settings/SettingsViewModel.kt)
  - [`app/src/main/java/com/streamtwin/MainViewModel.kt`](file:///F:/Client Projects/StreamTwin/app/src/main/java/com/streamtwin/MainViewModel.kt)
  - [`app/build.gradle.kts`](file:///F:/Client Projects/StreamTwin/app/build.gradle.kts)
  - [`play-upload-v27/StreamTwin-v1.3.2-v27.aab`](file:///F:/Client Projects/StreamTwin/play-upload-v27/StreamTwin-v1.3.2-v27.aab)
  - [`play-upload-v27/release-notes.txt`](file:///F:/Client Projects/StreamTwin/play-upload-v27/release-notes.txt)
  - [`PROJECT_CONTEXT.md`](file:///F:/Client Projects/StreamTwin/PROJECT_CONTEXT.md)
- **Key Decisions / Technical Notes**: Native custom schemes completely bypass web domain ownership verification in Play Console. Dual Google OAuth + manual RTMP stream key ensures 100% of users can stream to YouTube regardless of Play App Signing SHA-1 configuration.

### 📅 [2026-10-11 10:41:00] - Google Play Console Target API 36 & Version Code 26 Release
- **Goal / Request**: User received Play Console notifications about updating target API level by Aug 31, 2026 and unverified deep link, followed by "Version code 23 has already been used" on upload. User requested version code 26.
- **What Was Done**:
  - Located project in [`F:/Client Projects/StreamTwin`](file:///F:/Client Projects/StreamTwin).
  - Clarified that deep link notification is an advisory for HTTP localhost OAuth redirect and requires no domain purchase ($0, non-blocking).
  - Updated [`app/build.gradle.kts`](file:///F:/Client Projects/StreamTwin/app/build.gradle.kts) to `versionCode = 26`, `versionName = "1.3.1"`, `targetSdk = 36`.
  - Built production bundle with `./gradlew :app:bundleRelease`.
  - Exported [`StreamTwin-v1.3.1-v26.aab`](file:///F:/Client Projects/StreamTwin/play-upload-v26/StreamTwin-v1.3.1-v26.aab) and [`release-notes.txt`](file:///F:/Client Projects/StreamTwin/play-upload-v26/release-notes.txt) into `play-upload-v26`.
- **Files Modified / Created**:
  - [`app/build.gradle.kts`](file:///F:/Client Projects/StreamTwin/app/build.gradle.kts)
  - [`play-upload-v26/StreamTwin-v1.3.1-v26.aab`](file:///F:/Client Projects/StreamTwin/play-upload-v26/StreamTwin-v1.3.1-v26.aab)
  - [`play-upload-v26/release-notes.txt`](file:///F:/Client Projects/StreamTwin/play-upload-v26/release-notes.txt)
  - [`PROJECT_CONTEXT.md`](file:///F:/Client Projects/StreamTwin/PROJECT_CONTEXT.md)
- **Key Decisions / Technical Notes**: Kept `storeFile=streamtwin_keystore.jks` in release signing; targetSdk 36 satisfies Google Play's 2026 policy requirements.
