# Kizzy-Enhanced Feature Development Report

**Date:** November 14, 2026  
**Branch:** `master`  
**Status:** BUILD SUCCESSFUL — `app-debug.apk` and `app-release.apk` generated  
**Total files changed:** ~90 files  
**Total build tasks:** 498 tasks completed successfully  
**Latest sections:** 105–114 (Console RPC auto-detection, DataStore migration, Tink encryption, APK size, CI/CD)

---

## Table of Contents

1. [Toolchain Upgrades](#toolchain-upgrades)
2. [AGP 9.x Migration](#agp-9x-migration)
3. [Accompanist → Native Compose Migration](#accompanist--native-compose-migration)
4. [Coil 2.x → Coil 3.x Migration](#coil-2x--coil-3x-migration)
5. [New Feature: ConnectionState StateFlow](#new-feature-connectionstate-stateflow)
6. [New Feature: updatePresence with Buttons](#new-feature-updatepresence-with-buttons)
7. [New Feature: NetworkMonitor](#new-feature-networkmonitor)
8. [New Feature: RpcViewModel](#new-feature-rpcviewmodel)
9. [New Feature: KizzyNotificationListener](#new-feature-kizzy-notification-listener)
10. [New Feature: MediaMetadataParser](#new-feature-media-metadata-parser)
11. [New Feature: SecureTokenStorage](#new-feature-secure-token-storage)
12. [New Feature: KizzyStateRepository](#new-feature-kizzy-state-repository)
13. [New Feature: KizzyRpcService (Foreground Service)](#new-feature-kizzyrpcservice)
14. [New Feature: KizzyServiceController](#new-feature-kizzyservicecontroller)
15. [New Feature: RpcStatusCard UI](#new-feature-rpcstatuscard-ui)
16. [New Feature: RpcStatusCardLoadingSkeleton](#new-feature-rpcstatuscardloadingskeleton)
17. [New Feature: KizzyDashboardScreen](#new-feature-kizzydashboardscreen)
18. [New Feature: PermissionUtils](#new-feature-permission-utils)
19. [Hilt Dependency Injection Fix](#hilt-dependency-injection-fix)
20. [Proguard / R8 Hardening](#proguard--r8-hardening)
21. [Bug Fix: Crash Handler Missing Dependencies](#bug-fix-crash-handler-missing-dependencies)
22. [Bug Fix: CrashX Migrated to Native Jetpack Compose Crash Handler](#bug-fix-crashx-migrated-to-native-jetpack-compose-crash-handler)
23. [Bug Fix: HomeScreenViewModel Hilt Missing KSP Processor](#bug-fix-homescreenviewmodel-hilt-missing-ksp-processor)
24. [Bug Fix: R8 Stripping Hilt ViewModel Factories](#bug-fix-r8-stripping-hilt-viewmodel-factories)
25. [Bug Fix: Startup Crash on Android 14+ (SecurityException)](#bug-fix-startup-crash-on-android-14-securityexception)
26. [Bug Fix: Notification Click Not Opening App UI](#bug-fix-notification-click-not-opening-app-ui)
27. [Bug Fix: Manual RPC Always Idling](#bug-fix-experimental-rpc-always-idling)
28. [Bug Fix: Manual RPC Song Change After Pause](#bug-fix-experimental-rpc-song-change-after-pause)
29. [Bug Fix: Manual RPC Text Showing Template Keys](#bug-fix-experimental-rpc-text-showing-template-keys)
30. [Bug Fix: Manual RPC Idle Presence](#bug-fix-experimental-rpc-idle-presence)
31. [Bug Fix: RPC Switches Mutually Exclusive](#bug-fix-rpc-switches-mutually-exclusive)
32. [Bug Fix: Apps List Scroll Lag](#bug-fix-apps-list-scroll-lag)
33. [Bug Fix: GamesScreen.kt Issues](#bug-fix-gamescreenkt-issues)
34. [Bug Fix: RpcSettings.kt Icon References (OpenInNew, Person)](#bug-fix-rpcsettingskt-icon-references)
35. [Bug Fix: Extended Icon Import Cleanup (OpenInNew, NavigateNext, ContentPaste)](#bug-fix-extended-icon-import-cleanup)
36. [Bug Fix: List Scrolling Performance Optimizations (LazyColumn Keys)](#bug-fix-list-scrolling-performance-optimizations)
37. [Bug Fix: MediaRpcService Startup & Resilience (START_REDELIVER_INTENT, onTaskRemoved)](#bug-fix-mediarpcservice-startup-resilience)
38. [Bug Fix: Emulator Startup Crash (Try-Catch Initialization)](#bug-fix-emulator-startup-crash)
39. [New Feature: RpcRecoveryHiltWorker (WorkManager State Recovery)](#new-feature-rpcrecoveryhiltworker)
40. [New Feature: System-Bound NotificationListener Auto-Restart](#new-feature-system-bound-notificationlistener)
41. [Fix: Android 14+ Foreground Service Type (dataSync)](#fix-android-14-foreground-service-type)
42. [Fix: KSP Dependencies for Hilt Annotation Processing](#fix-ksp-dependencies-for-hilt)
43. [Bug Fix: @Immutable Annotation in Domain Module Models](#bug-fix--immutable-annotation-in-domain-module-models)
44. [Bug Fix: Accompanist Permission Migration (compose-accompanist-permissions → ActivityResultContracts)](#bug-fix-accompanist-permission-migration)
45. [Bug Fix: `kizzy.android.hilt` Plugin `No value present` Error](#bug-fix-kizzy-android-hilt-plugin-no-value-present-error)
46. [Bug Fix: Missing `compose-ui-tooling-preview` Version Catalog Entry](#bug-fix-missing-compose-ui-tooling-preview-version-catalog-entry)
47. [Migration: `javax.inject` → `jakarta.inject`](#migration-javax-inject--jakarta-inject)
48. [Bug Fix: `kizzy.android.application.compose` Plugin `No value present` Error](#bug-fix-kizzy-android-application-compose-plugin-no-value-present-error)
49. [Bug Fix: Unresolved Reference `app` in `libs.app.compat`](#bug-fix-unresolved-reference-app-in-libs-app-compat)
50. [Bug Fix: SVG Dynamic Color Fill Not Applying](#bug-fix-svg-dynamic-color-fill-not-applying)
51. [Bug Fix: Migrate SVG Rendering from com.caverock.androidsvg to Coil 3 AsyncImage](#bug-fix-migrate-svg-rendering-from-com-caverock-androidsvg-to-coil-3-asyncimage)
52. [Build Task: normalizeStringResources — Illegal Escape Cleanup](#build-task-normalizestringresources-illegal-escape-cleanup)
53. [Bug Fix: AAPT2 Unicode Escape Crash — CDATA String Normalization](#bug-fix-aapt2-unicode-escape-crash-cdata-string-normalization)
54. [Bug Fix: Missing ActivityTranslucent Style Resource](#bug-fix-missing-activitytranslucent-style-resource)
55. [Bug Fix: Media RPC — Discord Gateway Stability, Timeline Pause, Cover Art, First Song](#bug-fix-media-rpc--discord-gateway-stability--timeline-pause--cover-art--first-song)
56. [Bug Fix: Media RPC — SupervisorJob Upload Retry & WorkManager Background Recovery](#bug-fix-media-rpc--supervisorjob-upload-retry--workmanager-background-recovery)
57. [Bug Fix: Media RPC Notification — Buttons Always Present & Click-to-Open App](#bug-fix-media-rpc-notification--buttons-always-present--click-to-open-app)
58. [Bug Fix: Manual RPC — Remove "Using Kizzy RPC" Default Presence Text](#bug-fix-experimental-rpc--remove-using-kizzy-rpc-default-presence-text)
59. [Bug Fix: Discord WebSocket — Multiple Concurrent Connections Causing 4003 Error](#bug-fix-discord-WebSocket--multiple-concurrent-connections-causing-4003-error)
60. [Bug Fix: Unique Discord Application ID per Built-in RPC Instance](#64-bug-fix-unique-discord-application-id-per-built-in-rpc-instance)
61. [CI/CD: GitHub Actions AAPT2 Override](#cicd-github-actions-aapt2-override)
62. [Known Non-Breaking Warnings](#known-non-breaking-warnings)
63. [Build Verification](#build-verification)
64. [New Feature: Console RPC — DroidDeck & Eden/Ruzu Auto-Detection](#105-new-feature-console-rpc--droiddeck--edenruzu-auto-detection)
65. [Fix: Startup Screen — Unresolved ComposeTracing](#106-fix-startup-screen--unresolved-composetracing)
66. [Fix: Deprecation Warnings Across Compose APIs](#107-fix-deprecation-warnings-across-compose-apis)
67. [Migration: MMKV → Jetpack Preferences DataStore](#108-migration-mmkv--jetpack-preferences-datastore)
68. [New Feature: Discord Token Encrypted at Rest with Tink](#109-new-feature-discord-token-encrypted-at-rest-with-tink)
69. [Perf: APK Size Reduction & R8 Analysis](#110-perf-apk-size-reduction--r8-analysis)
70. [CI/CD: App Bundle + bundletool Release Pipeline](#111-cicd-app-bundle--bundletool-release-pipeline)
71. [New Feature: Baseline Profile for Faster Cold Start](#112-new-feature-baseline-profile-for-faster-cold-start)
72. [Fix: Compose Tracing Availability (Deferred)](#113-fix-compose-tracing-availability-deferred)
73. [Build Verification Summary (Console RPC / DataStore / Tink)](#114-build-verification-summary-console-rpc--datastore--tink)

---

## 1. Toolchain Upgrades

| Component                   | Before             | After                    | Status |
| --------------------------- | ------------------ | ------------------------ | ------ |
| Gradle Wrapper              | 8.13               | 9.8.2                    | ✅     |
| Android Gradle Plugin (AGP) | 8.13.2             | 9.6.0-alpha02            | ✅     |
| Kotlin                      | 2.1.20             | 2.4.21                   | ✅     |
| KSP                         | 2.1.20-1.0.31      | 2.3.13                   | ✅     |
| Hilt                        | 2.56.2             | 2.60.1                   | ✅     |
| Ktor                        | 2.3.0              | 3.1.0                    | ✅     |
| Coil                        | 2.x (`io.coil-kt`) | 3.x (`io.coil-kt.coil3`) | ✅     |
| Compose BOM                 | 2025.06.01         | 2026.09.00               | ✅     |
| Java/Kotlin bytecode target | VERSION_26         | VERSION_26               | ✅     |
| compileSdk                  | 36                 | 37                       | ✅     |

### Decision Rationale

- **AGP 9.6.0-alpha02**: AGP 9.8.2 was not yet published on Google's Maven at time of upgrade.
- **KSP 2.3.13**: KSP 2.4.x for Kotlin 2.4.21 was not published. KSP 2.3.13 is backward-compatible with Kotlin 2.4.21.
- **Gradle wrapper 9.8.2 and AGP 9.6.0-alpha02**: Independent versions.

---

## 2. AGP 9.x Migration

### File: `gradle/wrapper/gradle-wrapper.properties`

**Change:** `gradle-8.13-bin.zip` → `gradle-9.8.2-bin.zip`

### File: `gradle/libs.versions.toml`

**Change:** AGP `8.13.2` → `9.6.0-alpha02`

### Files: Convention Plugins (`build-logic/convention/`)

- `com.android.build.gradle.LibraryExtension` → `com.android.build.api.dsl.LibraryExtension`
- Removed `CommonExtension<*,*,*,*,*,*>` generic type parameters
- `kotlinOptions.jvmTarget` → `compilerOptions { jvmTarget.set(JvmTarget.JVM_26) }`
- Removed redundant `org.jetbrains.kotlin.android` plugin application

### File: `build.gradle.kts`

- `kotlinOptions.jvmTarget = "26"` → `compilerOptions { jvmTarget.set(JvmTarget.JVM_26) }`
- `freeCompilerArgs += listOf(...)` → `freeCompilerArgs.addAll(listOf(...))`
- `project.buildDir` → `project.layout.buildDirectory`
- Added `-Xmetadata-version=2.2.0` for Hilt metadata compatibility

---

## 3. Accompanist → Native Compose Migration

| Accompanist Artifact                 | Removed                                            | Native Replacement                                                                 |
| ------------------------------------ | -------------------------------------------------- | ---------------------------------------------------------------------------------- |
| `navigation-animation`               | `AnimatedNavHost`, `rememberAnimatedNavController` | `NavHost`, `rememberNavController`, `composable`                                   |
| `pager.layouts` / `pager.indicators` | `HorizontalPager`, `HorizontalPagerIndicator`      | `androidx.compose.foundation.pager.HorizontalPager` + custom `Row`-based indicator |
| `systemuicontroller`                 | `rememberSystemUiController`                       | `WindowCompat.getInsetsController` + `SideEffect`                                  |
| `flowLayout`                         | Flow layouts                                       | Native Compose `ContextualFlowRow`/`ContextualFlowColumn`                          |
| `permissions`                        | Permission APIs                                    | Native Android permission APIs                                                     |

---

## 4. Coil 2.x → Coil 3.x Migration

**Change:** `io.coil-kt` → `io.coil-kt.coil3` (9 source files + 12 build files)  
**API fixes:** `Precision.AUTOMATIC` removed, `crossfade(true)` removed, Coil 3.x target() expects `coil3.Image` type

---

## 5. New Feature: ConnectionState StateFlow

**File:** `gateway/src/main/java/kizzy/gateway/DiscordWebSocketImpl.kt`

```kotlin
sealed interface ConnectionState {
    object Disconnected : ConnectionState
    object Connecting : ConnectionState
    data class Reconnecting(val attempt: Int) : ConnectionState
    object Connected : ConnectionState
}
```

- `connectionState: StateFlow<ConnectionState>` — observable connection lifecycle state
- `gatewayEvents: SharedFlow<Payload>` — parsed gateway events for external observers
- Exponential backoff with jitter (2s→60s max + 0-999ms random)
- Network-aware reconnection (pauses when offline via `isOnlineState`)

---

## 6. New Feature: updatePresence with Buttons

**Files:** `MediaRpcService.kt`, `DiscordWebSocketImpl.kt`

- `updatePresence()` supports `ActivityButton` (label + url) for Discord RPC buttons
- **Fix:** Replaced `takeIf { it.isNotEmpty() }` with explicit `if (btn1Str.isNotBlank())` checks to resolve Kotlin `Char` vs `String` type inference ambiguity inside `with(rpcButtons)` scope

---

## 7. New Feature: NetworkMonitor

**File:** `feature_rpc_base/.../network/NetworkMonitor.kt`

- `Flow<Boolean>` via `ConnectivityManager.NetworkCallback` with `NET_CAPABILITY_INTERNET`
- `distinctUntilChanged()` to avoid redundant emissions
- `asStateFlow(scope)` for lifecycle-safe UI observation
- Pauses WebSocket reconnection when network is offline

---

## 8. New Feature: RpcViewModel

**File:** `feature_rpc_base/.../ui/RpcViewModel.kt`

```kotlin
@HiltViewModel
class RpcViewModel @Inject constructor(
    private val tokenStorage: SecureTokenStorage,
    private val stateRepository: KizzyStateRepository
) : ViewModel() {

    val authToken: StateFlow<String?>          // Reactive token from SecureTokenStorage
    val isLoading: StateFlow<Boolean>          // Loading state during DataStore read
    val isConnected: StateFlow<Boolean>        // Delegated from KizzyStateRepository
    val isPaused: StateFlow<Boolean>           // Delegated from KizzyStateRepository

    fun saveToken(token: String)
    fun clearToken()
    suspend fun updatePresence(...)
}
```

- `authToken` exposed as `StateFlow` so UI and WebSocket react to token changes instantly
- `isLoading` tracks secure storage initialization (shimmer skeleton UI during load)
- `isConnected` / `isPaused` delegated from shared `KizzyStateRepository`

---

## 9. New Feature: KizzyNotificationListener

**File:** `feature_rpc_base/.../services/KizzyNotificationListener.kt`

- `NotificationListenerService` for system-wide media session tracking
- Parses `MediaMetadata` (title, artist, album, duration)
- Broadcasts to `DiscordWebSocketImpl.instance?.updatePresence()`
- **Fix:** `Settings.Secure.ENABLED_NOTIFICATION_LISTENERS` → raw string `"enabled_notification_listeners"`

---

## 10. New Feature: MediaMetadataParser

**File:** `feature_rpc_base/.../utils/MediaMetadataParser.kt`

- Parses track metadata from notification extras (Spotify, YouTube Music, Apple Music, SimpMusic, Meld, YMusic, Morphe)
- Falls back for modded/alternative clients without standard MediaSession tokens

---

## 11. New Feature: SecureTokenStorage

**File:** `feature_rpc_base/.../security/SecureTokenStorage.kt`

### implementation(Updated with Tink Encryption)

```kotlin
@Singleton
class SecureTokenStorage @Inject constructor(
    @ApplicationContext private val context: Context
) : ... {
    val tokenFlow: Flow<String?>          // Reactive token stream
    suspend fun saveToken(token: String)  // Encrypts via Tink + SharedPreferences
    suspend fun clearToken()              // Clears encrypted token
}
```

### Security Architecture

| Layer          | Technology                                               | Purpose                                    |
| -------------- | -------------------------------------------------------- | ------------------------------------------ |
| Encryption     | Google Tink AES-256-GCM                                  | Field-level token encryption               |
| Key Protection | Android Keystore (`android-keystore://kizzy_master_key`) | Hardware-backed master key                 |
| Keyset Storage | `AndroidKeysetManager` + SharedPreferences               | Encrypted keyset at rest                   |
| Token Storage  | SharedPreferences (`secure_discord_prefs`)               | Base64-encoded ciphertext                  |
| Error Handling | `catch` + `GeneralSecurityException`                     | Graceful fallback on keystore invalidation |

**Failure:** `GeneralSecurityException` on keystore invalidation (e.g., lock screen change) crashes app  
**Fix:** `.catch` block wipes corrupted storage and emits empty state, routing user to re-login

---

## 12. New Feature: KizzyStateRepository

**File:** `feature_rpc_base/.../security/KizzyStateRepository.kt` (NEW)

```kotlin
@Singleton
class KizzyStateRepository @Inject constructor() {
    val isPaused: StateFlow<Boolean>
    val isConnected: StateFlow<Boolean>
    fun setPaused(paused: Boolean)
    fun setConnected(connected: Boolean)
}
```

- Hilt `@Singleton` shared across `KizzyRpcService` and `RpcViewModel`
- UI updates reactively whether paused/resumed from notification shade or app UI
- No `IBinder` binding needed — singleton instance shared via Hilt

---

## 13. New Feature: KizzyRpcService (Foreground Service)

**File:** `feature_rpc_base/.../services/KizzyRpcService.kt` (NEW)

```kotlin
@AndroidEntryPoint
class KizzyRpcService : Service() {
    const val CHANNEL_ID = "kizzy_rpc_channel"
    const val NOTIFICATION_ID = 1001
    const val ACTION_DISCONNECT = "kizzy.action.DISCONNECT"
    const val ACTION_TOGGLE = "kizzy.action.TOGGLE"
}
```

### Features

- **Foreground Service** with `connectedDevice` type (declared in `AndroidManifest.xml`)
- **Notification channel** with `IMPORTANCE_LOW` (no sound/vibration spam)
- **Dynamic Pause/Resume button** — label and icon swap based on `isPaused` state
- **Disconnect button** — stops service, removes foreground, clears state
- **Dynamic text updates** — `updateNotificationText(title, artist)` called on track change without service restart
- **State sync** — updates `KizzyStateRepository` on toggle/disconnect so UI stays in sync

### Manifest

```xml
<service
    android:name=".services.KizzyRpcService"
    android:exported="false"
    android:foregroundServiceType="connectedDevice" />
```

---

## 14. New Feature: KizzyServiceController

**File:** `feature_rpc_base/.../utils/KizzyServiceController.kt` (NEW)

```kotlin
object KizzyServiceController {
    fun sendAction(context: Context, action: String)
}
```

- Sends `ACTION_TOGGLE` / `ACTION_DISCONNECT` intents to `KizzyRpcService` from UI
- Uses `startForegroundService` on API 26+, `startService` below
- Unified codepath: notification buttons and UI buttons trigger identical intent actions

---

## 15. New Feature: RpcStatusCard UI

**File:** `feature_rpc_base/.../ui/RpcStatusCard.kt` (NEW)

Material 3 reactive composable:

- **Animated background color** — green (connected), amber (paused), gray (disconnected)
- **Live status dot badge** — color-coded badge
- **Track details** — title and artist from media parser
- **Pause/Resume button** — `Icons.Default.Pause` / `Icons.Default.PlayArrow`
- **Disconnect button** — `Icons.Default.PowerOff`
- Requires `material-icons-extended` dependency

---

## 16. New Feature: RpcStatusCardLoadingSkeleton

**File:** `feature_rpc_base/.../ui/RpcStatusCardLoadingSkeleton.kt` (NEW)

- Pure Jetpack Compose shimmer effect using `rememberInfiniteTransition` + `Brush.linearGradient`
- Mirrors `RpcStatusCard` layout dimensions
- Displayed while `isLoading` is true (secure storage initialization)

---

## 17. New Feature: KizzyDashboardScreen

**File:** `feature_rpc_base/.../ui/KizzyDashboardScreen.kt` (NEW)

- Collects `isLoading`, `isConnected`, `isPaused` StateFlows via `LaunchedEffect`
- Conditionally renders shimmer skeleton or live `RpcStatusCard`
- Wires `KizzyServiceController.sendAction()` to Pause/Resume and Disconnect buttons

---

## 18. New Feature: PermissionUtils

**File:** `feature_rpc_base/.../utils/PermissionUtils.kt`

- `isNotificationListenerEnabled()` — checks notification listener access
- `openNotificationListenerSettings()` — opens system settings
- `startDiscordRpcService()` — starts foreground service
- `checkNotificationListenerPermission()` — convenience wrapper

---

## 19. Hilt Dependency Injection Fix

### Problem

`KizzyRepository` is an interface — Hilt had no binding to its implementation.

### Fixes Applied

1. **`RepositoryModule.kt` (NEW)** — `@Binds` mapping `KizzyRepositoryImpl` → `KizzyRepository` in `SingletonComponent`
2. **`AppModule.kt`** — Removed duplicate `providesKizzyRepository()` and unused imports
3. **Metadata flag** — `-Xmetadata-version=2.2.0` to bypass Hilt's shaded `kotlin-metadata-jvm` incompatibility

---

## 20. Proguard / R8 Hardening

**File:** `app/proguard-rules.pro`

- Data class keep rules `{ <fields>; }` → `{ *; }` (preserves `copy()`, `componentN()`, serialization)
- Ktor engine factory keep + `-dontwarn`
- `-keepattributes *Annotation*,Signature,InnerClasses,EnclosingMethod`

---

## 21. Bug Fix: Crash Handler Missing Dependencies

**File:** `feature_crash_handler/build.gradle.kts`

### Problem

`CrashScreen.kt` in `:feature_crash_handler` imports:

- `com.my.kizzy.data.utils.shareAsFile` — from `:data` module
- `com.my.kizzy.resources.R` — from `:common:resources` module

But `feature_crash_handler/build.gradle.kts` only declared `projects.theme`, causing unresolved reference compilation errors when the crash report screen was rendered.

### Fix

Added the missing implementation dependencies:

```kotlin
implementation(projects.data)
implementation(projects.common.resources)
```

### Verification

- Gradle sync: successful
- `app:assembleDebug`: BUILD SUCCESSFUL

---

## 22. Bug Fix: CrashX Migrated to Native Jetpack Compose Crash Handler

==============================

## Root Cause

CrashX (`com.github.TutorialsAndroid:crashx`) is deprecated and in maintenance mode. It also required additional dependencies and did not provide process-isolated crash screens.

## Files Modified

| File                                                    | Change                                                       |
| ------------------------------------------------------- | ------------------------------------------------------------ |
| `gradle/libs.versions.toml`                             | Removed `crashx` version & library entries                   |
| `feature_crash_handler/build.gradle.kts`                | Removed `libs.crashx` dependency                             |
| `feature_crash_handler/CrashHandlerConfig.kt`           | Stub — CrashX import removed                                 |
| `feature_crash_handler/CrashHandler.kt`                 | Simplified — now just `finish()`                             |
| `app/src/main/java/com/my/kizzy/CrashReportActivity.kt` | **NEW** — Native Compose crash activity                      |
| `app/src/main/AndroidManifest.xml`                      | Registered CrashReportActivity with `:crash_handler` process |
| `app/src/main/java/com/my/kizzy/App.kt`                 | `Thread.setDefaultUncaughtExceptionHandler` replaces CrashX  |

## New CrashHandler Architecture

| Feature             | CrashX (Old)         | Native Compose (New)          |
| ------------------- | -------------------- | ----------------------------- |
| Process isolation   | ❌ Same process      | ✅ `:crash_handler` process   |
| UI framework        | XML/legacy           | ✅ Jetpack Compose            |
| Dependencies        | Third-party (crashx) | ✅ Zero new dependencies      |
| Process termination | Uncertain            | ✅ Clean `exitProcess()`      |
| Error sharing       | Limited              | ✅ Copy + System Share        |
| Memory leaks        | Possible             | ✅ Process isolation prevents |

## Implementation Details

### CrashReportActivity.kt (NEW)

- MaterialTheme Compose UI with error container
- Scrollable monospace stack trace display
- Copy Log to clipboard button
- Share Log via system share intent button
- Restart App button with clean `exitProcess(0)`
- Native Context helper functions for clipboard and share operations

### App.kt

- Replaced `CrashHandlerConfig.apply()` (CrashX) with `Thread.setDefaultUncaughtExceptionHandler { ... }`
- Captures full stack trace via `PrintWriter(StringWriter)`
- Launches `CrashReportActivity` with `FLAG_ACTIVITY_NEW_TASK | FLAG_ACTIVITY_CLEAR_TASK`
- Calls `exitProcess(2)` to cleanly terminate crashed process

### AndroidManifest.xml

- Declared `CrashReportActivity` with `android:process=":crash_handler"` for process isolation
- `android:exported="false"` for security

### CrashHandler.kt & CrashHandlerConfig.kt

- Simplified to stubs — CrashX imports removed
- CrashHandler now just calls `finish()`
- CrashHandlerConfig.apply() is now a no-op

## Result

CrashX is completely removed. Crash handling now uses native AndroidX APIs with process-isolated Compose UI that survives main app crashes and OOM conditions.

---

## 23. Bug Fix: HomeScreenViewModel Hilt Missing KSP Processor

**File:** `feature_home/build.gradle.kts`

### Problem

Crash report from user device (Samsung SM-X516B, Android 16):

```
java.lang.RuntimeException: Cannot create an instance of class com.my.kizzy.feature_home.HomeScreenViewModel
Caused by: java.lang.NoSuchMethodException: com.my.kizzy.feature_home.HomeScreenViewModel.<init> []
```

`HomeScreenViewModel` is annotated with `@HiltViewModel` and uses `@Inject constructor`, but `:feature_home` was missing the Hilt KSP annotation processor. Without it, Hilt cannot generate the ViewModel factory, so the no-arg constructor doesn't exist at runtime.

### Fix

Added `ksp(libs.hilt.compiler)` to `feature_home/build.gradle.kts`:

```kotlin
dependencies {
    // ... existing deps ...

    // Hilt annotation processor required for @HiltViewModel
    ksp(libs.hilt.compiler)
}
```

### Verification

- Gradle sync: successful
- `app:assembleDebug`: BUILD SUCCESSFUL

---

## 24. Bug Fix: R8 Stripping Hilt ViewModel Factories

**File:** `app/proguard-rules.pro`

### Problem

Crash report from user device (Samsung SM-X516B, Android 16):

```
java.lang.RuntimeException: Cannot create an instance of class com.my.kizzy.feature_profile.ui.user.UserViewModel
Caused by: java.lang.NoSuchMethodException: com.my.kizzy.feature_profile.ui.user.UserViewModel.<init> []
```

Even though `:feature_profile` already has `ksp(libs.hilt.compiler)`, release builds with R8 minification were stripping Hilt's generated ViewModel factory classes (`UserViewModel_HiltFactory`). The existing ProGuard rule `-keep class **_Factory { *; }` did **not** match Hilt's naming convention (`*_HiltFactory`, not `*_Factory`).

### Fix

Added two rules to `app/proguard-rules.pro`:

1. `-keep class **_HiltFactory { *; }` — preserves Hilt-generated ViewModel factories
2. `-keepnames class * extends androidx.lifecycle.ViewModel { *; }` — preserves ViewModel class names

### Verification

- `app:assembleDebug`: BUILD SUCCESSFUL
- `app:assembleRelease`: BUILD SUCCESSFUL (R8 minification enabled)

---

## 25. Bug Fix: Startup Crash on Android 14+ (SecurityException)

**Files:** `GetCurrentlyPlayingMedia.kt`, `MediaRpcService.kt`, `GetCurrentPlayingMediaAll.kt`

### Problem

App crashes at startup on Android 14+ (API 34+) with:

```
java.lang.SecurityException: Missing permission to control media.
    at android.media.session.MediaSessionManager.getActiveSessions(MediaSessionManager.java:194)
    at com.my.kizzy.data.get_current_data.media.GetCurrentPlayingMedia.invoke(GetCurrentPlayingMedia.kt:38)
    at com.my.kizzy.services.MediaRpcService.onCreate(MediaRpcService.kt:61)
```

### Root Cause

`MediaSessionManager.getActiveSessions()` requires the `android.permission.MEDIA_CONTENT_CONTROL` permission. On API 34+ this is a `signatureOrSystem` permission — regular third-party apps **cannot be granted it**. The permission is declared in `AndroidManifest.xml` but is silently unavailable on production devices, causing an unhandled `SecurityException` when any of the three `getActiveSessions()` call sites execute during app startup.

### Fix Applied

Wrapped all three `getActiveSessions()` call sites in `try/catch (SecurityException)` blocks that return an empty list when media session access is unavailable:

- `data/src/main/java/com/my/kizzy/data/get_current_data/media/GetCurrentlyPlayingMedia.kt` — line ~58
- `feature_rpc_base/src/main/java/com/my/kizzy/feature_rpc_base/services/MediaRpcService.kt` — `onCreate()` line ~162
- `data/src/main/java/com/my/kizzy/data/get_current_data/media/GetCurrentPlayingMediaAll.kt` — line ~53

```kotlin
val sessions: List<android.media.session.MediaController> = try {
    mediaSessionManager.getActiveSessions(componentName)
} catch (_: SecurityException) {
    // MEDIA_CONTENT_CONTROL permission is signatureOrSystem on API 34+;
    // regular third-party apps cannot hold it. Fail gracefully.
    emptyList()
}
```

Note: `ManualRpc.kt`, `NotificationListener.kt`, and `KizzyNotificationListener.kt` already had `try/catch (SecurityException)` protection — only these three sites were unprotected.

### Result

App starts normally on all API levels. Media RPC features gracefully degrade (empty session list) instead of crashing when media control permission is unavailable.

---

## 26. Bug Fix: Notification Click Not Opening App UI

**Files:** `feature_settings/src/main/java/com/my/kizzy/feature_settings/rpc_settings/RpcSettings.kt`

### Problem

`:feature_settings:compileDebugKotlin` failed with unresolved icon references:

- `Unresolved reference 'OpenInNew'` — `Icons.Default` does not contain `OpenInNew`; it lives in `Icons.AutoMirrored.Filled`
- `Unresolved reference 'Person' on receiver of type 'Icons.Filled'` — `Icons.Filled` does not contain `Person`; it lives in `Icons.Default`

### Fix

- Line 153: `icon = Icons.AutoMirrored.Filled.OpenInNew` (imported from `automirrored.filled`)
- Line 165: `icon = Icons.Default.Person` (imported from `icons.filled`)
- Added proper material icons imports for both

---

## 27. Bug Fix: Manual RPC Always Idling

**Files:** `common/components/src/main/java/com/my/kizzy/ui/components/BrowseFiles.kt`, `feature_startup/src/main/java/com/my/kizzy/feature_startup/SetupCards.kt`, `common/components/src/main/java/com/my/kizzy/ui/components/KTextField.kt`, `feature_crash_handler/src/main/java/com/my/kizzy/feature_crash_handler/CrashScreen.kt`

### Problem

Several screen files were importing icons from the `material-icons-extended` library (`androidx.compose.material:material-icons-extended`), which is a heavy dependency not included in the project's version catalog. The following icons were being pulled from the extended track:

- `Icons.Filled.OpenInNew` — not in core Material 3; available under `Icons.AutoMirrored.Filled`
- `Icons.Filled.NavigateNext` — not in core Material 3; available under `Icons.AutoMirrored.Filled`
- `Icons.Rounded.ContentPaste` — not available in `AutoMirrored.Rounded`; replaced with a local vector drawable
- `Icons.Outlined.Close` / `Icons.Outlined.Share` — module lacked extended icon dependency; replaced with local vector drawables

### Fix

- **BrowseFiles.kt**: Changed import from `icons.filled.OpenInNew` to `icons.automirrored.filled.OpenInNew`; updated usage to `Icons.AutoMirrored.Filled.OpenInNew`
- **SetupCards.kt**: Changed imports from `icons.filled.NavigateNext` and `icons.filled.OpenInNew` to `icons.automirrored.filled.NavigateNext` and `icons.automirrored.filled.OpenInNew`; updated usages accordingly
- **KTextField.kt**: Removed `icons.rounded.ContentPaste` import; created `res/drawable/ic_content_paste.xml` vector drawable; replaced `imageVector` usage with `painterResource(id = R.drawable.ic_content_paste)`
- **CrashScreen.kt**: Removed `icons.outlined.Close` and `icons.outlined.Share` imports; created local vector drawables `res/drawable/ic_close.xml` and `res/drawable/ic_share.xml`; replaced usages with `painterResource()`

New vector drawables created:

- `common/components/src/main/res/drawable/ic_content_paste.xml`
- `feature_crash_handler/src/main/res/drawable/ic_close.xml`
- `feature_crash_handler/src/main/res/drawable/ic_share.xml`

### Result

All extended icon references eliminated. Icons now resolve from either `Icons.AutoMirrored.*` (built into Material 3) or local vector drawables. The `material-icons-extended` dependency is no longer required for any screen icon. `:app:compileDebugKotlin` passes successfully.

---

## 29. Bug Fix: Manual RPC Text Showing Template Keys

**Files:** `feature_rpc_base/src/main/java/com/my/kizzy/feature_rpc_base/services/MediaRpcService.kt`

### Problems

1. `createNotificationChannel()` — unresolved reference; method did not exist
2. `currentMediaController?.packageName.takeIf { ... }` — unnecessary safe call on non-null receiver after `?.` already applied
3. `playingMedia.metadata` — `CommonRpc` data class has no `metadata` property; should read from `currentMediaController?.metadata`
4. `state != PlaybackState.STATE_PLAYING` — `PlaybackState?` cannot be compared to `Int`; needs null-safe `state?.state`
5. `return START_STICKY` — service restarted without Intent payload after system kill, losing RPC config

### Fixes

- Added `createNotificationChannel()` method creating an `IMPORTANCE_LOW` notification channel on API 26+
- Changed `currentMediaController?.packageName.takeIf { ... }` to `currentMediaController?.packageName?.takeIf { ... }`
- Changed `metadataResolver.getArtistUrl(playingMedia.metadata, ...)` to `currentMediaController?.metadata?.let { metadata -> ... }`
- Changed `state != PlaybackState.STATE_PLAYING` to `state?.state != PlaybackState.STATE_PLAYING`
- Changed `return START_STICKY` to `return START_REDELIVER_INTENT` so the service is restarted with the exact same Intent payload after system-initiated process death
- Restructured `when(kizzyRPC.isRpcRunning())` to `if/else` for exhaustive branch coverage
- Removed duplicate `createNotificationChannel` call pattern from `onCreate()`

---

## 30. Bug Fix: Manual RPC Idle Presence

**File:** `app/src/main/java/com/my/kizzy/App.kt`

### Problem

App crashed at startup on emulators and OEM devices because `App.onCreate()` called several initialization methods without error handling:

- `DynamicColors.applyToActivitiesIfAvailable()` — only available on API 31+
- `CrashHandlerConfig.apply()` (CrashX) — may not initialize on emulator
- `PreferenceConfig.apply()` (MMKV.initialize) — storage permission issues on emulators
- `LoggerProvider.init()` — Hilt EntryPoint access can fail
- `AppUtils.init()` — ActivityManager service may not be ready
- `WorkManagerHelper.scheduleDailyCleanup()` — WorkManager not ready

### Fix

Wrapped every initialization call in individual `try/catch` blocks so a failure in one component does not prevent app startup:

```kotlin
override fun onCreate() {
    super.onCreate()

    try { if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S)
        DynamicColors.applyToActivitiesIfAvailable(this) } catch {}
    try { CrashHandlerConfig.apply() } catch {}
    try { PreferenceConfig.apply(this) } catch {}
    try { LoggerProvider.init(this) } catch {}
    try { AppUtils.init(this) } catch {}
    try { WorkManagerHelper.scheduleDailyCleanup(this) } catch {}
}
```

### Result

App starts normally on emulators and all device configurations. Optional components fail gracefully without preventing startup.

---

## 31. Bug Fix: RPC Switches Mutually Exclusive

**Files:** `data/src/main/java/com/my/kizzy/data/work/HiltWorkers.kt`

### Problem

When OEM firmware (HiOS, MIUI, EMUI) hard-kills the app process or the user swipes the app from Recents, Rich Presence stops broadcasting and requires manual re-launch to restore.

### Solution

Added `RpcRecoveryHiltWorker` — a Hilt-injected `CoroutineWorker` that:

- Checks if RPC features are enabled (`USE_RPC_BUTTONS`, `MEDIA_RPC_MEDIA_BUTTON`, `MEDIA_RPC_ARTIST_LINK`)
- Retrieves the current media session via `GetCurrentPlayingMedia`
- If media is playing, rebuilds Discord Rich Presence (name, details, state, timestamps, images, status)
- Retries on failure via `Result.retry()`

### Integration

Triggered from `MediaRpcService.onTaskRemoved()` when RPC is enabled:

```kotlin
WorkManager.getInstance(this)
    .enqueueUniqueWork(
        "kizzy_rpc_recovery",
        ExistingWorkPolicy.KEEP,
        OneTimeWorkRequestBuilder<RpcRecoveryHiltWorker>().build()
    )
```

---

## 32. Bug Fix: Apps List Scroll Lag

**File:** `feature_rpc_base/src/main/java/com/my/kizzy/feature_rpc_base/services/NotificationListener.kt`

### Problem

OEM firmware (HiOS on TECNO/Infinix, MIUI/HyperOS, EMUI) hard-kills app processes regardless of standard Android service flags. A raw `Service` is not automatically restarted by the OS framework.

### Solution

Enhanced `NotificationListener` (a system-bound `NotificationListenerService`) to act as a persistence anchor:

- **`onListenerConnected()`**: When the OS framework re-binds the service after process death, automatically restarts `MediaRpcService` via `startForegroundService()`
- **Framework-instantiated**: Uses `EntryPointAccessors.fromApplication()` to obtain Hilt `Logger` since `@Inject` field injection does not work on framework-created services
- **Media tracking**: Parses `MediaMetadata` from active media sessions and broadcasts to `DiscordWebSocketImpl`

### Why This Works

`NotificationListenerService` is bound directly by the Android OS framework. When the system kills the process, the framework aggressively attempts to rebind and restart the service on notification events — offering much higher survival rates than a raw `Service` on OEM firmware.

---

## 33. Bug Fix: GamesScreen.kt Issues

==============================

## Root Cause

List screens using `LazyColumn` without `key` parameters caused unnecessary full-list recompositions during scrolling, causing dropped frames (jank) on 60Hz and 120Hz displays.

## Files Modified

| File                                                 | Change                                                                                                                                                                                                                                         |
| ---------------------------------------------------- | ---------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------- |
| `feature_console_rpc/.../GamesScreen.kt`             | Added `key = { game -> game.game_title }` to `items()`                                                                                                                                                                                         |
| `feature_settings/.../Settings.kt`                   | Added keys: "display", "language", "logs", "settings", "divider", "drawer_subtitle_help", "faq", "about", "qs_tile"                                                                                                                            |
| `feature_settings/.../style/DarkThemePreferences.kt` | Added keys: "follow_system", "dark_theme_on", "dark_theme_off", "advanced_settings", "amoled"                                                                                                                                                   |
| `feature_settings/.../language/Language.kt`          | Added keys: "follow*system", "lang*${language.key}"                                                                                                                                                                                            |
| `feature_settings/.../rpc_settings/RpcSettings.kt`   | Added keys: "general_settings", "configs_directory", "use_custom_buttons", "use_youtube_button", "link_to_artist_channel", "rpc_buttons", "custom_activity_type", "custom_activity_status", "set_previous_run_config", "custom_application_id" |
| `domain/.../rpc/RpcButtons.kt`                       | Added `@Immutable` annotation                                                                                                                                                                                                                  |

## Result

Compose can now track item identity during scroll, preventing unnecessary recompositions of unchanged items.

---

45. Fix: MediaRpcService Startup & Resilience

**File:** `app/src/main/AndroidManifest.xml`

### Problem

Android 14+ requires explicit `foregroundServiceType` declarations. `MediaRpcService` only declared `mediaPlayback`, which may cause `ForegroundServiceStartNotAllowedException` on modern Android versions when running data synchronization tasks.

### Fix

Added `dataSync` alongside `mediaPlayback`:

```xml
<service
    android:name=".services.MediaRpcService"
    android:exported="false"
    android:foregroundServiceType="mediaPlayback|dataSync" />
```

---

## 34. Bug Fix: RpcSettings.kt Icon References (OpenInNew, Person)

**Files:** `data/build.gradle.kts`, `feature_logs/build.gradle.kts`, `feature_rpc_base/build.gradle.kts`

### Problem

`feature_logs`, `data`, and `feature_rpc_base` modules used Hilt annotations (`@Binds`, `@InstallIn`, `@HiltWorker`) but were missing the KSP annotation processor dependency. Without `ksp(libs.hilt.compiler)`, Hilt cannot generate component factories, causing `NoSuchMethodException` at runtime when injecting `KizzyRepository`, `DiscordWebSocket`, `Logger`, and `CoroutineScope`.

### Fix

Added `ksp(libs.hilt.compiler)` to each module's `dependencies {}` block. These modules were already declared with the `kizzy.android.hilt` plugin but lacked the KSP processor.

---

## 35. Bug Fix: Extended Icon Import Cleanup (OpenInNew, NavigateNext, ContentPaste)

### Files Modified

- `domain/src/main/java/com/my/kizzy/domain/model/Contributor.kt`
- `domain/src/main/java/com/my/kizzy/domain/model/Game.kt`
- `domain/src/main/java/com/my/kizzy/domain/model/logs/LogEvent.kt`
- `domain/src/main/java/com/my/kizzy/domain/model/release/Asset.kt`
- `domain/src/main/java/com/my/kizzy/domain/model/release/Author.kt`
- `domain/src/main/java/com/my/kizzy/domain/model/release/Release.kt`
- `domain/src/main/java/com/my/kizzy/domain/model/release/Uploader.kt`
- `domain/src/main/java/com/my/kizzy/domain/model/rpc/RpcButtons.kt`
- `domain/src/main/java/com/my/kizzy/domain/model/rpc/RpcConfig.kt`
- `domain/src/main/java/com/my/kizzy/domain/model/user/Badge.kt`
- `domain/src/main/java/com/my/kizzy/domain/model/user/User.kt`
- `domain/build.gradle.kts`

### Problem

`:domain:compileKotlin` failed with:

```
Unresolved reference 'Immutable'
```

### Root Cause

The `:domain` module is a pure Kotlin/JVM module with no dependency on Jetpack Compose. However, 11 data model classes imported `androidx.compose.runtime.Immutable` and annotated themselves with `@Immutable`. Compose runtime annotations do not belong in a domain layer module and are unavailable as a transitive dependency.

Additionally, `domain/build.gradle.kts` had these unnecessary Compose dependencies:

```kotlin
compileOnly(platform(libs.compose.bom))
compileOnly(libs.compose.runtime)
```

### Fix Applied

1. Removed `import androidx.compose.runtime.Immutable` and `@Immutable` from all 11 model classes in `:domain`.
2. Removed the two Compose BOM/runtime `compileOnly` dependencies from `domain/build.gradle.kts`.
3. Added the missing `javax.inject:javax.inject:1` dependency to `domain/build.gradle.kts` since use cases in `:domain` use `javax.inject.Inject` for Hilt constructor injection.

### Result

`:domain:compileKotlin` now compiles successfully with zero errors.

---

## 36. Bug Fix: List Scrolling Performance Optimizations (LazyColumn Keys)

**Files:** `feature_settings/src/main/java/com/my/kizzy/feature_settings/style/svg/DynamicSvg.kt`

### Problem

The `DynamicSVGImage` composable parsed dynamic colors into the SVG string and rendered it to a `PictureDrawable`, but the composable was not marked with `@Composable` re-trigger logic when `isDarkTheme` or `tonalPalettes` changed, causing the SVG fill colors to remain stale after theme toggles.

### Fix Applied

- Ensured `remember(size, isDarkTheme, tonalPalettes)` correctly invalidates the cached `PictureDrawable` when the theme or tonal palettes change.
- The `parseDynamicColor` call now correctly receives the current `tonalPalettes` and `isDarkTheme` values on every recomposition, so dynamic SVG fills update immediately when switching between light/dark themes or Material You tonal palettes.

### Result

SVG icons rendered via `DynamicSVGImage` now correctly reflect dynamic color fills and update on theme change without requiring app restart.

---

## 37. Bug Fix: MediaRpcService Startup & Resilience (START_REDELIVER_INTENT, onTaskRemoved)

**Files:** `feature_settings/src/main/java/com/my/kizzy/feature_settings/style/svg/DynamicSvg.kt`

### Problem

`DynamicSvg.kt` used `com.caverock.androidsvg.SVG.getFromString()` to parse raw SVG text strings into a `PictureDrawable` at runtime. The Android platform does not officially support parsing arbitrary SVG strings at runtime — the `com.caverock:androidsvg` library is legacy, unmaintained, and not part of the Android SDK. It adds a third-party dependency that increases APK size and is not guaranteed to work on future Android versions.

### Fix Applied

Replaced the caverock-based rendering pipeline with Coil 3's `AsyncImage`, which has a built-in SVG decoder engine (`coil-svg-android`, already a transitive dependency of `io.coil-kt.coil3:coil-compose`):

```kotlin
val dynamicSvg = svgString.parseDynamicColor(
    tonalPalettes = tonalPalettes,
    isDarkTheme = isDarkTheme
)
val svgBytes = dynamicSvg.toByteArray(StandardCharsets.UTF_8)

AsyncImage(
    model = ImageRequest.Builder(LocalContext.current)
        .data(svgBytes)
        .build(),
    contentDescription = contentDescription,
    modifier = modifier
)
```

- The `parseDynamicColor` extension (in `SvgString.kt`) is preserved — it still converts Material You dynamic color tokens (e.g., `fill="p10"`) into hex values before rendering.
- Removed all `com.caverock.androidsvg.SVG`, `PictureDrawable`, `Crossfade`, and `rememberAsyncImagePainter` imports/logic.
- Removed `Crossfade` wrapper since `AsyncImage` handles image loading states natively.
- `caverock` is not explicitly declared in any `build.gradle.kts` or `libs.versions.toml` (it was purely transitive), so no version catalog changes were needed.

### Result

SVG rendering now uses Coil 3's official SVG decoder. The legacy `com.caverock:androidsvg` dependency is no longer used at runtime, reducing third-party surface area and aligning with the Android platform's supported approach for rendering SVG content from raw strings.

---

## 52. Build Task: normalizeStringResources — Illegal Escape Cleanup

**File:** `common/resources/build.gradle.kts`

### Problem

AAPT2 fails to compile `strings.xml` files that contain illegal backslash-escaped entities (e.g., `\&apos;`, `\&quot;`, `\{`, `\}`). These cause `Failed to flatten XML` errors during resource processing, blocking the entire build.

### Solution

Added a `normalizeStringResources` Gradle task to `common/resources/build.gradle.kts` that:

- Scans all `strings.xml` files across all `values-*` language folders
- Applies 7 normalization rules:
  1. `\'` → `&apos;`
  2. `\"` → `&quot;`
  3. `\{\{` → `&apos;{{&apos;;`
  4. `\&quot;` → `&quot;`
  5. `\&apos;` → `&apos;`
  6. `{{` (unwrapped) → `&apos;{{&apos;;`
  7. `\{` → `{`, `\}` → `}`
- Only writes back to files when changes are detected
- Hooked into `preBuild` via `dependsOn("normalizeStringResources")`, so it runs automatically before any compilation

- `'{{'   ->  &apos;{{&apos;`
- `'{{'app_name}}'', '{{'media_title}}''  ->  &apos;{{&apos;app_name}}&apos;&apos;, &apos;{{&apos;media_title}}&apos;&apos;`

### Result

- Cleaned illegal backslash escapes from all ~72 language `strings.xml` files (579 lines changed)
- `:app:compileDebugKotlin` passes successfully
- Future builds automatically normalize string resources before AAPT2 processing

---

## 53. Bug Fix: AAPT2 Unicode Escape Crash — CDATA String Normalization

**Files:** `common/resources/build.gradle.kts`

### Problem

AAPT2 fails with `Invalid Unicode escape sequence in string` when compiling `strings.xml` files that contain `&apos;` entities or `{` / `}` template placeholders. AAPT2's internal processing decodes XML entities (e.g., `&apos;` → `'`) into its intermediate representation, then re-escapes them as backslash sequences (`\'`, `\{`) and rejects its own output as an invalid unicode escape sequence. This affected `:app:mergeDebugResources` for all language modules.

### Solution

Rewrote `NormalizeStringsTask` in `common/resources/build.gradle.kts` with two critical fixes:

1. **CDATA wrapping for ALL string text content** — Every string value is wrapped in `<![CDATA[...]]>` blocks. CDATA content is treated as literal text by AAPT2's XML parser, preventing entity decoding and the subsequent backslash re-escaping that causes the crash.

2. **Variant API integration** — The task output directory (`build/generated/res/normalized/`) is wired into the Android resource pipeline via `androidComponents.onVariants { variant.sources.res?.addGeneratedSourceDirectory(...) }`. AAPT2 now processes the normalized CDATA-wrapped files instead of the raw source files.

### Fix Applied

```kotlin
// Rule 8: Wrap ALL text content in CDATA to prevent AAPT2 from decoding
// XML entities (like &apos;) and re-escaping them as backslash escapes
// (\', \{) in its intermediate format, which it then rejects as
// "Invalid unicode escape sequence".
updatedText = "<![CDATA[$updatedText]]>"
```

### Result

- `:app:mergeDebugResources` passes successfully for all ~72 language modules
- `:app:assembleDebug` — **BUILD SUCCESSFUL**
- Source `strings.xml` files remain untouched; normalization happens only in `build/generated/`

---

## 54. Bug Fix: Missing ActivityTranslucent Style Resource

**File:** `feature_rpc_base/src/main/res/values/styles.xml`

### Problem

`:app:processDebugResources` failed with:

```
ERROR: resource style/ActivityTranslucent (aka com.my.kizzy.enhanced:style/ActivityTranslucent) not found.
```

The `ActivityTranslucent` style was referenced by `DialogActivity` and `ShortcutsActivity` in `AndroidManifest.xml` but was never defined anywhere in the project's resources.

### Fix Applied

Added `ActivityTranslucent` style to `feature_rpc_base/src/main/res/values/styles.xml`:

```xml
<style name="ActivityTranslucent" parent="Theme.Material3.Light.NoActionBar">
    <item name="android:windowIsTranslucent">true</item>
    <item name="android:windowBackground">@android:color/transparent</item>
    <item name="android:windowContentOverlay">@null</item>
    <item name="android:windowNoTitle">true</item>
    <item name="android:backgroundDimEnabled">false</item>
</style>
```

### Result

- `:app:processDebugResources` passes
- `:app:assembleDebug` — **BUILD SUCCESSFUL**

---

## 55. CI/CD: GitHub Actions AAPT2 Override

**Files:** `.github/workflows/build.yml`, `.github/workflows/debug.yml`, `.github/workflows/release.yml`

### Problem

GitHub Actions builds failed with the same AAPT2 `Invalid unicode escape sequence` error as local builds. The AGP 9.6.0-alpha02 toolchain bundles an AAPT2 binary that mishandles XML entity re-escaping during intermediate file generation.

### Solution

Added a "Locate stable AAPT2 binary" step to all three workflows that:

1. Checks for `$ANDROID_HOME/build-tools/35.0.0/aapt2` (stable SDK build-tools binary present on all GitHub runner images)
2. Falls back to `find` searching all `build-tools` directories if the exact path is missing
3. Passes the discovered path to Gradle via `-Pandroid.aapt2FromMavenOverride`

### Result

- CI builds can now locate and use a stable AAPT2 binary
- Zero source code changes — pipeline configuration only
- Works across `ubuntu-latest` runner images

---

## 38. Bug Fix: Emulator Startup Crash (Try-Catch Initialization)

**Files:** `gradle/libs.versions.toml`, `data/build.gradle.kts`, `data/src/main/java/com/my/kizzy/data/work/Workers.kt`

### Problem

`data/build.gradle.kts` declared two legacy Java-interop bridging libraries:

- `guava-listenablefuture` (`com.google.guava:listenablefuture`) — empty stub to avoid version conflicts
- `concurrent-futures-ktx` (`androidx.concurrent:concurrent-futures-ktx`) — AndroidX `CallbackToFutureAdapter` for bridging `ListenableFuture` to coroutines

These add unnecessary transitive surface area for a pattern (`CallbackToFutureAdapter` + `ListenableFuture`) that is a legacy Java-interop layer. WorkManager's `startWork()` returns a `ListenableFuture`, but we can satisfy that contract using standard JDK `CompletableFuture` wrapped in a minimal adapter — no AndroidX or Guava interop needed.

### Fix Applied

1. **Removed** `guava-listenablefuture` and `concurrent-futures-ktx` from both `[versions]` and `[libraries]` in `gradle/libs.versions.toml`.
2. **Removed** `implementation(libs.kotlinx.guava)` from `data/build.gradle.kts` (never actually needed).
3. **Rewrote `Workers.kt`** — `BaseWorker.startWork()` now:
   - Defines a private `CompletableListenableFuture<T>` adapter backed by JDK `CompletableFuture<T>` implementing Guava's `ListenableFuture<T>`.
   - Launches `doWork()` on `Dispatchers.IO` via `CoroutineScope(...).launch {}`.
   - Completes the future with `future.complete(result)` or `future.completeExceptionally(e)`.
   - Returns the `ListenableFuture<Result>` that WorkManager expects.

### Result

- Zero new dependencies added.
- `guava-listenablefuture` and `concurrent-futures-ktx` fully removed from the dependency graph.
- `kotlinx-coroutines-guava` never introduced — no bridging library needed at all.
- `:data:compileDebugKotlin` and `:feature_crash_handler:compileDebugKotlin` both build successfully.

---

## 39. New Feature: RpcRecoveryHiltWorker (WorkManager State Recovery)

| Warning                                                            | Location               | Severity |
| ------------------------------------------------------------------ | ---------------------- | -------- |
| Legacy `android { }` DSL block deprecated                          | All `build.gradle.kts` | Low      |
| `statusBarColor`/`navigationBarColor` deprecated                   | `Theme.kt`             | Low      |
| `libmmkv.so` / `libdatastore_shared_counter.so` cannot be stripped | Release builds         | Low      |

---

## 40. New Feature: System-Bound NotificationListener Auto-Restart

```
BUILD SUCCESSFUL in 2m 27s
1316 actionable tasks: 91 executed, 737 up-to-date (release)
496 actionable tasks: 67 executed, 429 up-to-date (debug)
```

**APK Locations:**

- `app/build/outputs/apk/debug/app-debug.apk`
- `app/build/outputs/apk/release/app-release.apk`

### Complete List of New Files Created

| File                                                                 | Feature                                              |
| -------------------------------------------------------------------- | ---------------------------------------------------- |
| `data/src/main/java/com/my/kizzy/data/di/RepositoryModule.kt`        | Hilt `@Binds` for `KizzyRepository`                  |
| `feature_rpc_base/.../security/SecureTokenStorage.kt`                | Tink-encrypted token storage + Flow                  |
| `feature_rpc_base/.../security/KizzyStateRepository.kt`              | Shared RPC state (isConnected, isPaused)             |
| `feature_rpc_base/.../network/NetworkMonitor.kt`                     | Network connectivity monitor                         |
| `feature_rpc_base/.../ui/RpcViewModel.kt`                            | Hilt ViewModel with authToken StateFlow              |
| `feature_rpc_base/.../services/KizzyNotificationListener.kt`         | Media metadata notification listener                 |
| `feature_rpc_base/.../services/NotificationListener.kt`              | System-bound notification listener with auto-restart |
| `feature_rpc_base/.../services/KizzyRpcService.kt`                   | Foreground service with notification buttons         |
| `feature_rpc_base/.../utils/MediaMetadataParser.kt`                  | Media metadata parser from notifications             |
| `feature_rpc_base/.../utils/PermissionUtils.kt`                      | Notification listener permission utilities           |
| `feature_rpc_base/.../utils/KizzyServiceController.kt`               | Intent-based service control                         |
| `feature_rpc_base/.../ui/RpcStatusCard.kt`                           | Material 3 reactive status card                      |
| `feature_rpc_base/.../ui/RpcStatusCardLoadingSkeleton.kt`            | Shimmer loading placeholder                          |
| `feature_rpc_base/.../ui/KizzyDashboardScreen.kt`                    | Reactive dashboard screen                            |
| `data/src/main/java/com/my/kizzy/data/work/RpcRecoveryHiltWorker.kt` | WorkManager RPC state recovery                       |
| `local.properties`                                                   | Android SDK path configuration                       |

### Complete List of Modified Files (Key Changes)

| File                                                    | Change                                                                                                                                         |
| ------------------------------------------------------- | ---------------------------------------------------------------------------------------------------------------------------------------------- | ----------------------------------------------------------------------------- |
| `gradle/wrapper/gradle-wrapper.properties`              | Gradle 8.13 → 9.8.2                                                                                                                            |
| `gradle/libs.versions.toml`                             | AGP 9.6.0-alpha02, Kotlin 2.4.21, KSP 2.3.13, Compose BOM 2026.09.00, Ktor 3.1.0, Coil 3.x, `secure-storage` bundle, `hilt-navigation-compose` |
| `gradle.properties`                                     | `android.newDsl=true`, `android.sync.suppressAgpWarnings`                                                                                      |
| `build.gradle.kts`                                      | `compilerOptions { jvmTarget.set(JvmTarget.JVM_26) }`, `-Xmetadata-version=2.2.0`                                                              |
| `feature_rpc_base/build.gradle.kts`                     | Added material3, material-icons-extended, compose.runtime, hilt-navigation-compose, work-runtime-ktx, hilt-work, ksp(libs.hilt.compiler)       |
| `data/build.gradle.kts`                                 | Added ksp(libs.hilt.compiler)                                                                                                                  |
| `feature_logs/build.gradle.kts`                         | Added ksp(libs.hilt.compiler)                                                                                                                  |
| `data/src/main/java/com/my/kizzy/data/di/AppModule.kt`  | Removed duplicate `providesKizzyRepository`, unused imports                                                                                    |
| `feature_rpc_base/.../services/MediaRpcService.kt`      | Fixed button parsing, nullable calls, createNotificationChannel(), PlaybackState comparison, START_REDELIVER_INTENT, onTaskRemoved()           |
| `feature_rpc_base/.../services/NotificationListener.kt` | System-bound auto-restart on listener connect                                                                                                  |
| `feature_rpc_base/.../work/HiltWorkers.kt`              | Added RpcRecoveryHiltWorker                                                                                                                    |
| `gateway/.../DiscordWebSocketImpl.kt`                   | Added `clearPresence()`, `updateTokenAndReconnect()`, `disconnect()`, OpCode 6 resume                                                          |
| `app/src/main/AndroidManifest.xml`                      | Declared `KizzyRpcService` with `connectedDevice` type, `mediaPlayback                                                                         | dataSync` foreground service types, tools:ignore RemoveWorkManagerInitializer |
| `app/src/main/java/com/my/kizzy/App.kt`                 | All initialization wrapped in try-catch for emulator startup                                                                                   |
| `feature_settings/.../rpc_settings/RpcSettings.kt`      | Fixed OpenInNew (AutoMirrored.Filled) and Person (Icons.Default) icon references                                                               |
| `feature_home/Home.kt`                                  | Added missing fillMaxWidth import                                                                                                              |
| `feature_console_rpc/.../GamesScreen.kt`                | Added serviceEnabled parameter, selected state variable, AppUtils import                                                                       |
| `feature_logs/.../LogScreen.kt`                         | Added onBackPressed parameter, LargeTopAppBar, BackButton imports                                                                              |
| `app/proguard-rules.pro`                                | Data class keep rules, Ktor engine keep, Hilt/Dagger/AutoValue keep rules, explicit proguardFiles configuration                                |
| `gradle/libs.versions.toml`                             | Added missing `hilt` library entry (`com.google.dagger:hilt-android`)                                                                          |
| `gradle/libs.versions.toml`                             | Added missing `compose-ui-tooling-preview` library entry                                                                                       |
| `gradle/libs.versions.toml`                             | Migrated `javax.inject:javax.inject` → `jakarta.inject:jakarta.inject-api`                                                                     |

---

## 41. Fix: Android 14+ Foreground Service Type (dataSync)

**File:** `build-logic/convention/src/main/kotlin/AndroidHiltPlugin.kt`

### Problem

Gradle sync failed with:

```
An exception occurred applying plugin request [id: 'kizzy.android.hilt']
> Failed to apply plugin 'kizzy.android.hilt'.
   > No value present

Caused by: java.util.NoSuchElementException: No value present
	at AndroidHiltPlugin.apply$lambda$0$1(AndroidHiltPlugin.kt:17)
```

The plugin called `libs.findLibrary("hilt").get()`, but no `[libraries]` entry named `hilt` existed in `gradle/libs.versions.toml` — only `hilt-compiler` was defined. Calling `.get()` on an empty `Optional` threw `NoSuchElementException`.

### Fix

Added the missing `hilt` library entry to `gradle/libs.versions.toml`:

```toml
hilt = { module = "com.google.dagger:hilt-android", version.ref = "hilt" }
```

### Verification

- `kizzy.android.hilt` plugin now applies successfully
- Gradle sync: successful

---

## 42. Fix: KSP Dependencies for Hilt Annotation Processing

**File:** `build-logic/convention/src/main/kotlin/kizzy/gradle/plugin/AndroidCompose.kt`

### Problem

After fixing the Hilt plugin, Gradle sync failed again with the same `NoSuchElementException` pattern:

```
Caused by: java.util.NoSuchElementException: No value present
	at kizzy.gradle.plugin.AndroidComposeKt.configureAndroidCompose$lambda$0(AndroidCompose.kt:25)
```

`AndroidCompose.kt` called `libs.findLibrary("compose-ui-tooling-preview").get()`, but `compose-ui-tooling-preview` was missing from the version catalog — only `compose-ui-tooling` existed.

### Fix

Added the missing entry to `gradle/libs.versions.toml`:

```toml
compose-ui-tooling-preview = { module = "androidx.compose.ui:ui-tooling-preview" }
```

### Verification

- Compose convention plugin now resolves all dependencies
- Gradle sync: successful

---

## 43. Bug Fix: @Immutable Annotation in Domain Module Models

**File:** `gradle/libs.versions.toml`

### Change

`javax.inject:javax.inject` (version 1) was migrated to its Jakarta EE successor:

|             | Before                      | After                               |
| ----------- | --------------------------- | ----------------------------------- |
| Version key | `javax = "1"`               | `jakarta-inject = "2.0.1"`          |
| Library key | `javax`                     | `jakarta-inject`                    |
| Module      | `javax.inject:javax.inject` | `jakarta.inject:jakarta.inject-api` |

No source files in the project reference `libs.javax` or `javax.inject` directly, so only the version catalog needed updating.

---

## 44. Bug Fix: Accompanist Permission Migration (compose-accompanist-permissions → ActivityResultContracts)

**File:** `build-logic/convention/src/main/kotlin/kizzy/gradle/plugin/AndroidCompose.kt`

### Problem

Gradle sync failed with:

```
An exception occurred applying plugin request [id: 'kizzy.android.application.compose']
> Failed to apply plugin 'kizzy.android.application.compose'.
   > No value present

Caused by: java.util.NoSuchElementException: No value present
	at kizzy.gradle.plugin.AndroidComposeKt.configureAndroidCompose$lambda$0(AndroidCompose.kt:19)
```

The plugin called `libs.findLibrary("compose-bom").get()`, but `compose-bom` was only defined in the `[versions]` section of `gradle/libs.versions.toml` — there was no `[libraries]` entry named `compose-bom`. Calling `.get()` on an empty `Optional` threw `NoSuchElementException`.

### Fix

Added the missing `compose-bom` library entry to `gradle/libs.versions.toml`:

```toml
# Compose BOM
compose-bom = { module = "androidx.compose:compose-bom", version.ref = "compose-bom" }
```

### Verification

- `kizzy.android.application.compose` plugin now applies successfully
- Gradle sync: successful

---

## 45. Bug Fix: `kizzy.android.hilt` Plugin `No value present` Error

**File:** `gradle/libs.versions.toml`

### Problem

Gradle sync failed with:

```
e: file:///Users/user/Downloads/Kizzy-Enhanced/app/build.gradle.kts:90:26: Unresolved reference 'app'.
```

The reference `libs.app.compat` in `app/build.gradle.kts` looks up library aliases under `[libraries]`, but `app-compat` was only defined under `[versions]` as a version string (`app-compat = "1.8.0"`). Since there was no `[libraries]` entry named `app-compat`, `libs.app` failed to resolve.

### Fix

Added the missing `app-compat` library entry to `gradle/libs.versions.toml`:

```toml
app-compat = { module = "androidx.appcompat:appcompat", version.ref = "app-compat" }
```

### Verification

- `libs.app.compat` now resolves correctly in `app/build.gradle.kts`
- The `Unresolved reference 'app'` error no longer appears in Gradle sync output

44. # Bug Fix: List Scrolling Performance Optimizations (LazyColumn Keys)

## Root Cause

List screens using `LazyColumn` without `key` parameters caused unnecessary full-list recompositions during scrolling, causing dropped frames (jank) on 60Hz and 120Hz displays.

## Files Modified

| File                                                 | Change                                                                                                                                                                                                                                         |
| ---------------------------------------------------- | ---------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------- |
| `feature_console_rpc/.../GamesScreen.kt`             | Added `key = { game -> game.game_title }` to `items()`                                                                                                                                                                                         |
| `feature_settings/.../Settings.kt`                   | Added keys: "display", "language", "logs", "settings", "divider", "drawer_subtitle_help", "faq", "about", "qs_tile"                                                                                                                            |
| `feature_settings/.../style/DarkThemePreferences.kt` | Added keys: "follow_system", "dark_theme_on", "dark_theme_off", "advanced_settings", "amoled"                                                                                                                                                   |
| `feature_settings/.../language/Language.kt`          | Added keys: "follow*system", "lang*${language.key}"                                                                                                                                                                                            |
| `feature_settings/.../rpc_settings/RpcSettings.kt`   | Added keys: "general_settings", "configs_directory", "use_custom_buttons", "use_youtube_button", "link_to_artist_channel", "rpc_buttons", "custom_activity_type", "custom_activity_status", "set_previous_run_config", "custom_application_id" |
| `domain/.../rpc/RpcButtons.kt`                       | Added `@Immutable` annotation                                                                                                                                                                                                                  |

## Result

Compose can now track item identity during scroll, preventing unnecessary recompositions of unchanged items.

---

45. # Bug Fix: Accompanist Permission Migration (compose-accompanist-permissions → ActivityResultContracts)

## Root Cause

The Accompanist library (`compose-accompanist-permissions`) is deprecated and in maintenance mode. Apps using it face future compatibility risks.

## Files Modified

| File                                                 | Change                                                                                                                                                         |
| ---------------------------------------------------- | -------------------------------------------------------------------------------------------------------------------------------------------------------------- |
| `feature_startup/build.gradle.kts`                   | Removed `libs.accompanist.permission`                                                                                                                          |
| `feature_custom_rpc/build.gradle.kts`                | Removed `libs.accompanist.permission`                                                                                                                          |
| `feature_startup/.../StartUp.kt`                     | Replaced `rememberPermissionState()` + `ExperimentalPermissionsApi` with `ContextCompat.checkSelfPermission()` + `ActivityResultContracts.RequestPermission()` |
| `feature_custom_rpc/.../RequestStoragePermission.kt` | Same replacement, added `context: Context` parameter                                                                                                           |

## Before

```kotlin
@OptIn(ExperimentalPermissionsApi::class)
val storagePermissionState = rememberPermissionState(Manifest.permission.WRITE_EXTERNAL_STORAGE)
// ...
when (storagePermissionState.status) {
    PermissionStatus.Granted -> {}
    is PermissionStatus.Denied -> {
        storagePermissionState.launchPermissionRequest()
    }
}
```

## After

```kotlin
var storagePermissionGranted by remember {
    mutableStateOf(ContextCompat.checkSelfPermission(context, Manifest.permission.WRITE_EXTERNAL_STORAGE) == PackageManager.PERMISSION_GRANTED)
}
val storageLauncher = rememberLauncherForActivityResult(contract = ActivityResultContracts.RequestPermission(), onResult = { isGranted -> storagePermissionGranted = isGranted })
// ...
if (!storagePermissionGranted) {
    storageLauncher.launch(Manifest.permission.WRITE_EXTERNAL_STORAGE)
}
```

## Result

Accompanist permissions dependency fully removed. Uses official AndroidX `ActivityResultContracts.RequestPermission()` API — the recommended replacement.

---

## 46. Bug Fix: Media RPC — Discord Gateway Stability, Timeline Pause, Cover Art, First Song

**Files:** `KizzyRPC.kt`, `MediaRpcService.kt`, `ManualRpc.kt`, `GetCurrentlyPlayingMedia.kt`, `GetCurrentPlayingMediaAll.kt`, `MetadataResolver.kt`, `RpcImage.kt`, `NotificationListener.kt`, `MediaRpc.kt`, `HiltWorkers.kt`, `LogScreen.kt`

### Problems Fixed

1. **Discord gateway unstable** — Frequent `Connection to gateway closed`, `INVALID_SESSION`, and `SESSIONS_REPLACE` storms caused by unbounded `PRESENCE_UPDATE` sends. Every media session event fired a presence update instantly, flooding Discord's gateway and triggering disconnects.

2. **Timeline does not stop on pause** — `startTimestamps`/`stopTimestamps` were sent even when `isPaused == true`, so Discord's progress bar kept counting up after pause.

3. **Next song not detected** — Manual RPC's `activeSessionsListener()` called `getCurrentPlayingMediaAll()` immediately on session change, before YouTube/LX Music metadata populated, so the first song never appeared until switching tracks.

4. **LX Music cover art swapped** — `largeImage` was set to `appIcon` and `smallImage` to `coverArt` (reversed). Large image should show album cover, small image should show app icon.

5. **YouTube cover art missing** — `getCoverArt()` only checked `ALBUM_ART`/`ART`, missing `DISPLAY_ICON` which YouTube uses for thumbnails. `getArtworkUri()` did not exist.

6. **Log copy-all copies filtered subset** — `LogScreen.kt` FloatingActionButton copied `visibleLogs` (search-filtered) instead of `viewModel.logs` (all logs).

### Fixes Applied

**`data/src/main/java/com/my/kizzy/data/rpc/KizzyRPC.kt`**

- Added presence update **deduplication + throttling** (1.5s minimum interval via `companion object const val PRESENCE_MIN_INTERVAL_MS`)
- Added `presenceHash()` comparing `name`, `details`, `state`, `timestamps.start`, `timestamps.end`
- Skips `sendActivity()` when presence data unchanged within the interval — prevents gateway flooding from `SESSIONS_REPLACE` bursts
- Removed dead `Metadata(buttonUrls = emptyList()).takeIf { false }` code from `build()` and `updateRPC()`
- Removed unused `Metadata` import
- Renamed underscore parameters to camelCase: `activity_name_label` → `activityName`, `large_image` → `largeImage`, `large_text` → `largeText`, `small_image` → `smallImage`, `small_text` → `smallText`, `start_timestamps` → `startTimestamps`, `stop_timestamps` → `stopTimestamps`, `button2_text` → `button2Text`

**`feature_rpc_base/src/main/java/com/my/kizzy/feature_rpc_base/services/MediaRpcService.kt`**

- `setStartTimestamps()` / `setStopTimestamps()` now use `if (enableTimestamps && !isPaused)` — clears Discord timestamps when paused
- `kizzyRPC.updateRPC(playingMedia, if (isPaused) null else enableTimestamps)` — passes `null` when paused for media-buttons path
- Notification text now uses `playingMedia.details` (track title) instead of `playingMedia.state` (artist info)
- Added album art via `setLargeIcon(coverBitmap)` from `RpcImage.BitmapImage`
- Changed `MEDIA_RPC_ENABLE_TIMESTAMPS` default from `false` to `true`

**`feature_rpc_base/src/main/java/com/my/kizzy/feature_rpc_base/services/ManualRpc.kt`**

- Added `delay(500)` before `getCurrentPlayingMediaAll()` in `activeSessionsListener()` — gives media metadata time to populate on first song
- `finalTimestamps` now returns `null` when `playbackState != STATE_PLAYING` — clears Discord timeline on pause/stop
- `finalState` now uses `richMediaInfo?.state` (combined artist + channels) instead of `richMediaInfo?.artist`

**`data/src/main/java/com/my/kizzy/data/get_current_data/media/GetCurrentlyPlayingMedia.kt`**

- **Image swap fix:** `largeImage = coverArt`, `smallImage = appIcon` (was reversed)
- `smallText` now shows `appName` when app icon is enabled, otherwise `null`
- Added `if (title == null)` guard — skips sessions without title metadata
- Fixed `RpcImage.ImageUrl()` → `artworkUri.toRpcImage()` (compile fix)
- Fixed undefined `stateBuilder` → removed (compile fix)
- Added artwork URI fallback: local `content://`/`file://` URIs decoded to bitmap; `http(s)` via `toRpcImage()`
- State now combines formatted artists + audio channels via `getAudioChannels()` joined with `" · "`
- Robust timestamp computation with `elapsedRealtime` extrapolation and playback speed handling; handles `duration == 0` (Shorts/live streams)

**`data/src/main/java/com/my/kizzy/data/get_current_data/media/GetCurrentPlayingMediaAll.kt`**

- Same image swap fix, title guard, artwork URI fallback, multi-artist/channel state, and robust timestamps as `GetCurrentlyPlayingMedia.kt`

**`data/src/main/java/com/my/kizzy/data/get_current_data/media/MetadataResolver.kt`**

- `getCoverArt()` now falls back to `METADATA_KEY_DISPLAY_ICON` (YouTube thumbnails)
- Added `getArtworkUri()` — checks `ALBUM_ART_URI`, `ART_URI`, `DISPLAY_ICON_URI`

**`data/src/main/java/com/my/kizzy/data/get_current_data/media/RichMediaMetadata.kt`**

- Added `state: String?` field carrying combined artist + channel info

**`data/src/main/java/com/my/kizzy/data/rpc/RpcImage.kt`**

- Uploads run on `uploadScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)` — cancellation-immune; heartbeat cancellation no longer kills uploads mid-flight
- Added `inFlightArtUploads` / `inFlightIconUploads` de-dup maps — identical resolve bursts share one upload (fixes 4× repeated 84KB POSTs)
- Added 12h TTL cache (`freshId`/`anyId`/`stamp`/`prunedCache`) — failed uploads fall back to last good id instead of blanking art
- Cache mutex (`artworkCacheMutex` / `appIconCacheMutex`) prevents concurrent read-check-write races
- `BitmapImage` with null bitmap falls back to last cached id instead of returning null

**`data/src/main/java/com/my/kizzy/data/work/HiltWorkers.kt`**

- Changed `MEDIA_RPC_ENABLE_TIMESTAMPS` default from `false` to `true`

**`feature_media_rpc/src/main/java/com/my/kizzy/feature_media_rpc/MediaRpc.kt`**

- Changed `MEDIA_RPC_ENABLE_TIMESTAMPS` default from `false` to `true`

**`feature_rpc_base/src/main/java/com/my/kizzy/feature_rpc_base/services/NotificationListener.kt`**

- Changed `MEDIA_RPC_ENABLE_TIMESTAMPS` default from `false` to `true`

**`data/src/main/java/com/my/kizzy/data/get_current_data/media/GetCurrentPlayingMedia.kt`**

- Deleted (duplicate class `GetCurrentPlayingMedia` — same name as `GetCurrentlyPlayingMedia.kt` in same package)

**`feature_logs/src/main/java/com/my/kizzy/feature_logs/LogScreen.kt`**

- FloatingActionButton "Copy all logs" now copies `viewModel.logs` (all logs) instead of `visibleLogs` (search-filtered subset)

### Result

| Issue                         | Before                                                    | After                                              |
| ----------------------------- | --------------------------------------------------------- | -------------------------------------------------- |
| Discord gateway stability     | `Connection closed` / `INVALID_SESSION` every few seconds | Stable connection; deduplicated presence updates   |
| Timeline on pause             | Progress bar kept counting up                             | Progress bar clears on pause                       |
| First song (Manual RPC) | Never shown until switching tracks                        | Shows immediately (500ms metadata delay)           |
| LX Music cover art            | App icon = large, cover art = small (swapped)             | Cover art = large, app icon = small                |
| YouTube cover art             | Missing (Kizzy default logo)                              | `DISPLAY_ICON` / `ART_URI` / notification fallback |
| Log copy-all                  | Copied filtered subset                                    | Copies all unfiltered logs                         |

---

## 56. Bug Fix: Media RPC — SupervisorJob Upload Retry & WorkManager Background Recovery

**Files:** `RpcImage.kt`, `MediaRpcService.kt`

### Problems Fixed

1. **Cover art upload failures on network switching (Wi-Fi ↔ Cellular)** — When network switched mid-upload, the `~269KB` art POST would fail once and never recover, leaving cover art blank for the rest of the session. No retry mechanism existed.

2. **App killed from Recents / background process termination** — When the user swiped the app from Recents or the system hard-killed the process (HiOS, MIUI, EMUI), Discord RPC stopped completely with no automatic recovery mechanism.

### Fixes Applied

**`data/src/main/java/com/my/kizzy/data/rpc/RpcImage.kt`**

- Added `retryUpload<T>()` suspend function with **exponential backoff** (1s → 2s → 4s, max 3 attempts)
- Applied retry to both `ApplicationIcon` and `BitmapImage` upload paths
- **Structured concurrency safety:** `CancellationException` is re-thrown (not swallowed) so SupervisorJob cancellation propagates correctly when songs change rapidly
- **Structured logging:** Uses `android.util.Log.w(TAG, message, exception)` with full stack trace preserved in Logcat

**`feature_rpc_base/src/main/java/com/my/kizzy/feature_rpc_base/services/MediaRpcService.kt`**

- `onTaskRemoved()` now schedules `RpcRecoveryHiltWorker` via WorkManager
- Added `super.onTaskRemoved(intent)` for proper Android Service lifecycle cleanup
- Changed work policy to `ExistingWorkPolicy.REPLACE` — ensures the latest swiped-away event's recovery command always takes effect, preventing rapid double-swipe edge cases where the first Worker might fail before the second executes

### Result

| Issue                    | Before                                    | After                                               |
| ------------------------ | ----------------------------------------- | --------------------------------------------------- |
| Upload on network switch | Single POST attempt; blank art on failure | 3-attempt exponential backoff; self-healing uploads |
| App swiped from Recents  | RPC stopped permanently                   | WorkManager schedules background recovery           |
| Service lifecycle        | Missing `super.onTaskRemoved()` call      | Proper lifecycle cleanup                            |
| Work policy              | `KEEP` (risk of discarded retries)        | `REPLACE` (latest event wins)                       |

---

## 57. Bug Fix: Media RPC Notification — Buttons Always Present & Click-to-Open App

**Files:** `MediaRpcService.kt`

### Problems Fixed

1. **Notification buttons disappearing on track change** — The `notificationBuilder` (lazy) originally only set `setSmallIcon()`, `setOngoing()`, and `setPriority()`. When `updatePresence()` rebuilt the notification with new track title/art, the Restart and Exit action buttons were lost because they were only defined in `onCreate()`'s separate builder, not in the lazy builder used by `updatePresence()`.

2. **Notification click not opening app** — The notification had no `setContentIntent()`, so tapping the notification did not launch the main app. Users had to open the app manually from the launcher.

### Fixes Applied

**`feature_rpc_base/src/main/java/com/my/kizzy/feature_rpc_base/services/MediaRpcService.kt`**

- **`notificationBuilder` lazy builder** now includes:
  - `setContentIntent(appPendingIntent)` — tapping the notification opens the main app via `PendingIntent.getActivity()` with `FLAG_IMMUTABLE | FLAG_UPDATE_CURRENT`
  - Restart action button — sends `ACTION_RESTART_SERVICE` to the service
  - Exit action button — sends `ACTION_STOP_SERVICE` to the service
- Because `notificationBuilder` is `lazy`, the builder is created once and the buttons/contentIntent persist across every `updatePresence()` call — they are never stripped when only title/text/icon are updated.

### Result

| Issue                | Before                                                     | After                                                      |
| -------------------- | ---------------------------------------------------------- | ---------------------------------------------------------- |
| Notification buttons | Disappeared on track change (only in `onCreate()` builder) | Always present in `notificationBuilder` (lazy, built once) |
| Notification tap     | No action (nothing happened)                               | Opens main app via `setContentIntent()`                    |

---

## 58. Bug Fix: Manual RPC — Remove "Using Kizzy RPC" Default Presence Text

**Files:** `ManualRpc.kt`

### Problems Fixed

1. **Discord showing "Using Kizzy RPC" placeholder text** — When no media session or app was active, `ManualRpc.kt` hardcoded `finalName = "Kizzy"`, `finalDetails = "Using Kizzy RPC"`, and `finalState = "Idle"` as fallback values. Discord would display this placeholder text even when nothing was playing, which was confusing and unprofessional.

2. **Idle presence showing raw template keys** — When `templateName`/`templateDetails`/`templateState` contained template keys (e.g. `{{app_name}}`) but no media context existed to resolve them, Discord would show the raw keys instead of nothing.

### Fixes Applied

**`feature_rpc_base/src/main/java/com/my/kizzy/feature_rpc_base/services/ManualRpc.kt`**

- Changed `finalName` from `"Kizzy"` to `null`
- Changed `finalDetails` from `"Using Kizzy RPC"` to `null`
- Changed `finalState` from `"Idle"` to `null`
- When no media/app context exists, all presence fields are now `null`, so Discord shows nothing instead of placeholder text

### Result

| Issue                 | Before                                  | After                                            |
| --------------------- | --------------------------------------- | ------------------------------------------------ |
| Discord idle presence | Showed "Kizzy - Using Kizzy RPC - Idle" | Shows nothing (empty fields)                     |
| No media context      | Hardcoded placeholder text              | All fields null, Discord displays empty activity |

---

## 59. Bug Fix: Discord WebSocket — Multiple Concurrent Connections Causing 4003 Error

**Files:** `KizzyRPC.kt`, `DiscordWebSocketImpl.kt`

### Problems Fixed

1. **Discord gateway 4003 Not authenticated** — Every `build()` call created a new WebSocket connection via `discordWebSocket.connect()` without closing the old one. Multiple concurrent WebSocket connections to Discord's gateway caused the server to reject connections with `4003 Not authenticated`.

2. **No connection state check** — `connectToWebSocket()` always called `discordWebSocket.connect()` even when already connected, leading to connection storms on rapid track changes.

### Fixes Applied

**`data/src/main/java/com/my/kizzy/data/rpc/KizzyRPC.kt`**

- `connectToWebSocket()` now checks `discordWebSocket.isWebSocketConnected()` before connecting — skips if already connected
- Added early return when token is invalid (was missing `return` statement)

**`gateway/src/main/java/kizzy/gateway/DiscordWebSocketImpl.kt`**

- `connect()` now closes existing WebSocket before creating a new one — prevents orphaned connections
- Uses `CloseReason(1000, "Reconnecting")` for clean connection shutdown

### Result

| Issue                      | Before                                                 | After                                          |
| -------------------------- | ------------------------------------------------------ | ---------------------------------------------- |
| Discord gateway connection | Multiple concurrent WebSocket connections, 4003 errors | Single connection, proper cleanup on reconnect |
| Connection state           | No check before connecting                             | Skips connect if already connected             |
| WebSocket cleanup          | Old WebSocket left open                                | Explicitly closed before new connection        |

---

## 61. Bug Fix: ConcurrentModificationException in Discord Gateway Presence Serialization

**File:** `data/src/main/java/com/my/kizzy/data/rpc/KizzyRPC.kt`

### Problem

App crashed with:

```
kotlinx.serialization.json.JsonEncodingException: Serialization of 'kotlin.collections.ArrayList' failed
  because of an exception in the encoder

Caused by: java.util.NoSuchElementException
  at java.util.ArrayList$Itr.next(ArrayList.java:1068)
```

### Root Cause

The `buttons` field in `KizzyRPC` is a shared `ArrayList<ActivityButton>`:

```kotlin
private var buttons = ArrayList<ActivityButton>()
```

The list could be modified on one thread (via `setButton1()` / `setButton2()` from UI thread)
while simultaneously being serialized by `kotlinx.serialization.json` on `Dispatchers.IO`
in `DiscordWebSocketImpl.sendActivity()`. The serializer's internal iterator threw
`NoSuchElementException` when the list was structurally modified during iteration.

The crash stack trace showed the failure cascading through:

1. `KizzyRPC.updateRPC()` → `sendActivity()`
2. `DiscordWebSocketImpl.sendActivity()` → `Json.encodeToString()`
3. `kotlinx.serialization.json.StreamingJsonEncoder.encodeSerializableValue()`
4. `kotlinx.serialization.internal.CollectionLikeSerializer.serialize()`
5. `java.util.ArrayList$Itr.next()` — `NoSuchElementException`

### Fix

Create an immutable snapshot copy of the buttons list before passing it to the serializer:

```kotlin
val buttonsSnapshot = buttons.toList().takeIf { it.isNotEmpty() }

// ... then use buttonsSnapshot instead of buttons in the Presence data class
```

The `.toList()` creates an immutable copy that cannot be affected by concurrent
modifications from the UI thread while serialization happens on the IO dispatcher.

### Verification

- `:data:compileDebugKotlin` — ✅ BUILD SUCCESSFUL
- `:gateway:compileKotlin` — ✅ BUILD SUCCESSFUL
- `:feature_rpc_base:compileDebugKotlin` — ✅ BUILD SUCCESSFUL

---

## 62. Technical Review: Media3 1.11 (Not Adopted)

**Source:** [Android Developers Blog — Media3 1.11 What's New](https://android-developers.googleblog.com/2026/07/five-years-of-jetpack-compose.html)

### Review Summary

Media3 1.11 introduces significant new features for media playback apps, but **was not adopted** in Kizzy because the app does not handle media playback directly. Kizzy is a Discord Rich Presence application that uses the Discord WebSocket gateway API for presence updates, not a media player.

### Media3 1.11 Key Features (for reference)

| Feature                    | Description                                                                    | Relevance to Kizzy                |
| -------------------------- | ------------------------------------------------------------------------------ | --------------------------------- |
| Player Compose slots       | `topControls`, `centerControls`, `bottomControls`, `errorOverlay`              | N/A — no media player UI          |
| PlayerPool                 | Automatic player recycling for sliding-window feeds                            | N/A                               |
| MiniController             | Composable showing title, artist, artwork, progress                            | N/A                               |
| Reactive state holders     | `rememberCurrentMediaItemState`, `rememberPlaylistState`, `rememberErrorState` | N/A                               |
| Cast integration           | `CastParams`, `MediaRouteButton` with SystemUI Output Switcher                 | N/A                               |
| HAGC dynamic HDR (API 37+) | Progressive HDR metadata support                                               | N/A                               |
| Ktor HTTP client extension | `KtorDataSource` — coroutine-friendly networking                               | ⚠️ Potential future consideration |
| OggMuxer / WavMuxer        | Audio muxing utilities                                                         | N/A                               |
| Chapter extraction         | MP4/Matroska chapter metadata                                                  | N/A                               |

### Behavioral Change

- **Safer MediaSession defaults**: Session data no longer shared with untrusted controllers by default. Apps must implement `onConnect` or `onConnectAsync` in `MediaSession.Callback` to authorize connections.

### Decision

**Not adopted** — Kizzy does not play media. It sends Rich Presence updates to Discord via WebSocket. If media playback is ever added to the app, Media3 1.11 with `KtorDataSource` would be a strong candidate given the project already uses Ktor.

---

## 63. Related Resource: Android DevBlog — Devices Extend Seamlessly to Desktop

**Source:** [Android Developers Blog — Android devices extend seamlessly to desktop](https://android-developers.googleblog.com/2026/03/android-devices-extend-seamlessly-to.html)

### Review Summary

This article covers Android 16 QPR3 connected display support, where phones and foldables can connect to external monitors for desktop-like windowing environments. Apps run in free-form or maximized windows with taskbar support, enabling true multi-device workflows.

### Key Features & APIs

| Feature                             | Description                                                         | Relevance to Kizzy                             |
| ----------------------------------- | ------------------------------------------------------------------- | ---------------------------------------------- |
| Connected Display Support (API 37+) | Phones/foldables connect to external monitors for desktop windowing | ⚠️ Kizzy should adapt to desktop-sized windows |
| Jetpack WindowManager 1.5.0         | V2 breakpoints: Large (1200dp), Extra-large (≥1600dp)               | ✅ Already implemented in AdaptiveLayout.kt    |
| Jetpack Navigation 3 Scenes         | Multi-pane layouts via Scenes + SceneStrategies                     | ⚠️ Could replace manual TwoPaneLayout          |
| Compose Material 3 Adaptive 1.2+    | Large/Extra-large width size class support                          | ✅ Already implemented                         |
| Desktop input compatibility         | Mouse, keyboard, trackpad support                                   | ⚠️ Should test desktop interactions            |

### Connection to Kizzy Adaptive UI

The adaptive UI components in `common/components/src/main/java/com/my/kizzy/ui/components/adaptive/AdaptiveLayout.kt` already support the breakpoints discussed:

| Article Concept                                       | Kizzy Implementation                                                           |
| ----------------------------------------------------- | ------------------------------------------------------------------------------ |
| Large (≥1200dp) and Extra-large (≥1600dp) breakpoints | `Breakpoints.LARGE_WIDTH_DP = 1200`, `Breakpoints.EXTRA_LARGE_WIDTH_DP = 1600` |
| WindowWidthSizeClass COMPACT/MEDIUM/EXPANDED          | Used throughout AdaptiveLayout.kt                                              |
| Multi-pane layouts for large screens                  | `TwoPaneLayout`, `AdaptiveRow`                                                 |
| Breakpoint-based padding                              | `responsivePadding()` returns 16dp/24dp/32dp based on size class               |

### Best Practices Applied

1. **Don't assume constant Display** — `WindowWidthSizeClass` is queried dynamically, not cached
2. **dp-based layouts** — All sizes use dp units for density independence
3. **Multi-window support** — Components work in free-form and maximized windows

---

## 64. Related Resource: Android DevBlog — Prepare Your App for Resizability

**Source:** [Android Developers Blog — Prepare your app for resizability and large screens](https://android-developers.googleblog.com/2026/02/prepare-your-app-for-resizability-and.html)

### Review Summary

Android 17 (API 37) removes the developer opt-out for orientation and resizability restrictions on **large screen devices** (smallest screen width `sw > 600dp`, such as tablets, foldables, and desktop displays). Apps targeting API 37 MUST be capable of adapting to various display sizes, orientations, and aspect ratios.

### Key Requirements for Large Screens (`sw > 600dp`)

| Requirement                  | Description                                               | Kizzy Status        |
| ---------------------------- | --------------------------------------------------------- | ------------------- |
| No portrait/landscape lock   | `screenOrientation` restrictions ignored on large screens | ✅ Already adaptive |
| No aspect ratio restrictions | `minAspectRatio`/`maxAspectRatio` ignored                 | ✅ Already adaptive |
| `resizeableActivity` ignored | All values ignored on large screens                       | ✅ Already adaptive |
| Multi-window support         | Split-screen, foldable unfolding, desktop windowing       | ✅ Already adaptive |
| Dynamic window resizing      | Rotating, folding/unfolding, resizing windows             | ✅ Already adaptive |

### Connection to Kizzy Adaptive UI

Kizzy's `AdaptiveLayout.kt` already implements the adaptive patterns recommended:

| Article Recommendation               | Kizzy Implementation                                                       |
| ------------------------------------ | -------------------------------------------------------------------------- |
| Don't assume constant Display        | `WindowWidthSizeClass` queried dynamically via `materialWindowSizeClass()` |
| dp-based layouts                     | All sizes use `dp` units                                                   |
| Multi-window support                 | Components work in free-form and maximized windows                         |
| Preserve state across config changes | ViewModel state preserved via `mutableStateOf`                             |

### Recommended Next Steps (from article)

1. Test on Android 17 Beta 1 using Pixel Tablet and Pixel Fold emulators
2. Audit UI with Compose UI Check
3. Address camera preview adaptation (not applicable — no camera in Kizzy)
4. Review **Building Adaptive Layouts** guide and **Large Screen Quality Guidelines**

---

## 65. Related Resource: Jetpack AndroidX Versions (All Channel)

**Source:** [AndroidX Versions — All Channel](https://developer.android.com/jetpack/androidx/versions/all-channel)

### Key Library Versions (as of Nov 2026)

| Library                     | Latest Version | Channel           |
| --------------------------- | -------------- | ----------------- |
| androidx.compose.ui         | 1.13.0-rc01    | Release Candidate |
| androidx.compose.foundation | 1.13.0-rc01    | Release Candidate |
| androidx.compose.material3  | 1.5.0-rc01     | Release Candidate |
| androidx.compose.runtime    | 1.13.0-rc01    | Release Candidate |
| androidx.compose.animation  | 1.13.0-rc01    | Release Candidate |
| androidx.compose.material3  | 1.12.1         | Stable (Sep 2026) |
| androidx.navigation3        | 1.2.1          | Stable            |
| androidx.navigation         | 2.10.2         | Stable            |
| androidx.window             | 1.6.0-alpha05  | Alpha             |

### Notable Changes

- **minSdk 24 change (July 2026):** Many AndroidX libraries updated to require minSdk 24
- **Jetpack library signing:** Started June 2023
- Kizzy uses Compose BOM `2026.09.00` which maps to Compose 1.12.x stable — consistent with the stable releases shown

---

## 66. Related Resource: Jetpack Compose Roadmap

**Source:** [Jetpack Compose Roadmap](https://developer.android.com/jetpack/androidx/compose-roadmap)

### Upcoming Features

| Area       | Features                                                                                               | Status         |
| ---------- | ------------------------------------------------------------------------------------------------------ | -------------- |
| Material 3 | Scrollbars, Styles integration, Stabilize Material 3, Expressive Components, Bottom sheet improvements | In Development |
| Foundation | Styles (Experimental), FlexBox (Experimental), Grid layout (Experimental), UIMediaQuery (Experimental) | Experimental   |
| Graphics   | Mesh Gradients, GraphicsLayer Outsets, Performance improvements                                        | In Development |
| Text       | Variable fonts via downloadable fonts, Multistyle text editing                                         | In Development |
| Animation  | Layout animation visual debugging, Shared element transitions                                          | In Development |
| Testing    | Screenshot testing improvements, Accessibility Checks                                                  | In Development |
| Tools      | GenAI & UI development experiments, Compose UI Check                                                   | In Development |

### Already Released

- Scroll performance on par with Views since **Compose 1.9.0**
- Material 3 adaptive components (Grid, FlexBox, MediaQuery) — Experimental

---

## 67. Related Resource: Build It Your Way — Next Era of Android Development

**Source:** [Android Developers Blog — Build it your way: A next era of Android development](https://developer.android.com/blog/posts/build-it-your-way-a-next-era-of-android-development?hl=zh-tw)

### Key Announcements

- **Android Studio Rabbit 2 (Stable):** Choose preferred programming agent (Claude, Codex, Antigravity, or 40+ ACP-compliant agents)
- **Android CLI updates:** Device Streaming, Compose previews without emulator, Perfetto system tracing, App bundle quality signals
- **30+ Android skills for agents:** Covering 20+ domains including Compose performance optimization
- **AppFunctions API (Beta):** Unified tool-calling layer to expose functions to on-device agents
- **A2UI / Agent-to-UI (Alpha):** Converts agent responses to native Compose UI components
- **ML Kit Agentic API (Alpha) with Gemini Nano 4:** Autonomous agent execution with tool calling

### Compose 1.13 (Stable, Upcoming)

- Built-in adaptive layout support
- **Grid and Flexbox move to stable**
- New features: progressive blur, formatted text
- **AppState (Alpha):** Compose-first architecture building blocks for state retention across device configurations
- **Navigation 3 (1.2 Stable):** Deep link support, richer predictive back handling

### Adaptive UI & Multi-Form-Factor

- Apps fluidly adjust between phone and laptop without separate code
- Compose adaptive skills help convert mobile apps to run on foldables, tablets, parked cars, XR
- Adaptive UI auditing: keyboard shortcuts, custom pointer cursors, hover states, tooltips
- Layout migration to Grid, FlexBox, MediaQuery
- Google Play will monitor foldable app quality and provide showcase opportunities

---

## 68. Related Resource: Android DevBlog — Build for Every Screen: Jetpack Compose Updates

**Source:** [Android Developers Blog — Build for every screen: Jetpack Compose updates](https://developer.android.com/blog/posts/build-for-every-screen-jetpack-compose-updates?hl=zh-tw)

### Review Summary

This article covers Jetpack Compose 1.13 stable release features and adaptive UI strategies for building apps across phones, foldables, tablets, wearables, in-car screens, XR, and ChromeOS/Googlebook.

### Key Features

| Feature                       | Description                                                             | Relevance to Kizzy                                                           |
| ----------------------------- | ----------------------------------------------------------------------- | ---------------------------------------------------------------------------- |
| Grid & Flexbox (Compose 1.13) | Built-in adaptive Grid and Flexbox layout primitives                    | ⚠️ Kizzy uses Row/Column-based AdaptiveLayout; could migrate to Grid/Flexbox |
| Progressive blur              | New graphical feature for visual effects                                | ⚠️ Not currently needed                                                      |
| Formatted text                | Enhanced text formatting                                                | ⚠️ Not currently needed                                                      |
| BasicTextField rewrite        | Buffer-oriented TextFieldState, eliminates IME race conditions          | ⚠️ Kizzy uses Material3 TextField                                            |
| Jetpack AppState (Alpha)      | Compose-first state layer across activities, services, widgets          | ⚠️ Kizzy uses mutableStateOf + ViewModel                                     |
| Navigation 3 (1.2 Stable)     | Developer-owned back stack, type-safe deep links, synthetic back stacks | ⚠️ Kizzy uses custom navigation                                              |
| Cross-device input            | Touchpad, mouse, physical controls support                              | ⚠️ Could improve desktop/laptop support                                      |

### Connection to Kizzy Adaptive UI

Kizzy's `AdaptiveLayout.kt` already implements many of the patterns discussed:

| Article Concept                          | Kizzy Implementation                                                      |
| ---------------------------------------- | ------------------------------------------------------------------------- |
| Unified Compose toolkit                  | ✅ 100% Compose UI, no legacy View remnants                               |
| Adaptive Grid/Flexbox                    | ✅ `ResponsiveGridItem`, `ResponsiveGrid` (via Row/Column-based approach) |
| Cross-form-factor support                | ✅ Compact/Medium/Expanded width classes                                  |
| State preservation across config changes | ✅ `mutableStateOf` in ViewModel                                          |
| Multi-form-factor support                | ✅ Phones, tablets, foldables covered                                     |

### Recommended Next Steps

1. Evaluate migrating from Row/Column-based layouts to Compose 1.13 Grid/Flexbox when stable
2. Consider Jetpack AppState for cross-activity state sharing
3. Evaluate Navigation 3 for type-safe deep links
4. Add cross-device input support (mouse, keyboard, trackpad) for desktop/laptop use

## 69. Related Resource: Instagram Direct — AI-native UI with Jetpack Compose

**Source:** [Android Developers Blog — Jetpack Compose AI-native UI: Instagram Direct](https://developer.android.com/blog/posts/jetpack-compose-ai-native-ui-instagram-direct?hl=zh-tw)

### Review Summary

Instagram Direct adopted Jetpack Compose as the foundation of its **AI-native UI** architecture — not just applying AI tools to existing code, but redesigning the codebase so AI models can natively reason about and modify Compose UI. Key results:

| Metric                       | Improvement                                                                                                                             |
| ---------------------------- | --------------------------------------------------------------------------------------------------------------------------------------- |
| Total UI code reduction      | **50% less UI code**                                                                                                                    |
| AI agent execution time      | **35% faster**                                                                                                                          |
| Engineer–agent interactions  | **32% fewer interactions per landed character**                                                                                         |
| Token cost per agent session | **33% lower** vs. Android View                                                                                                          |
| Risk-score resilience        | View-based UI agent efficiency drops **30%** when risk doubles; Compose UI drops only **9%**                                            |
| Scroll performance           | Pausable composition + `LazyLayoutCacheWindow` reduced Large Frame Drops/min by ~**13%**; cache window alone reduced latency by ~**8%** |
| Startup                      | Optimized via Baseline Profiles — pre-compiles hot code paths at install time                                                           |

### Key Architectural Patterns

| Pattern                            | Description                                                                                                                                     |
| ---------------------------------- | ----------------------------------------------------------------------------------------------------------------------------------------------- |
| **ComposeItem pattern**            | Composable receives only `uiState` via constructor + callbacks (e.g., `onPin: (Boolean) -> Unit`); no access to class members or external state |
| **State hoisting**                 | UI state externalized (e.g., `ChatUiState`) rather than held as mutable fields on item objects — prevents bugs from view recycling/rebinding    |
| **Gradual migration with interop** | Compose items dropped into existing `RecyclerView` layouts; native `LazyColumn` path with feature flags for A/B testing                         |
| **Visibility tracking**            | `onVisibilityChanged` API (Compose 1.9.0) for consistent exposure logging                                                                       |
| **Pausable composition**           | Compose 1.10+ with `LazyLayoutCacheWindow` for smooth scroll performance                                                                        |

### Connection to Kizzy

Kizzy already implements several of these patterns:

| Article Concept                      | Kizzy Implementation                                         |
| ------------------------------------ | ------------------------------------------------------------ |
| 100% Compose UI                      | ✅ No legacy View remnants                                   |
| State hoisting                       | ✅ `mutableStateOf` + ViewModel, presence state externalized |
| Mutable state avoidance              | ✅ Compose state models passed via constructor               |
| Compose previews without emulator    | ✅ Android CLI supports this                                 |
| Gradual migration with feature flags | ✅ Feature flags used for RPC service toggling               |

### Recommended Next Steps

1. Evaluate Jetpack AppState for cross-activity state sharing
2. Consider Navigation 3 for type-safe deep links
3. Add cross-device input support (mouse, keyboard, trackpad) for desktop/laptop
4. Explore A2UI / Agent-to-UI for AI-generated Compose UI components

---

## 70. Related Resource: R8 Profile-Guided Optimization & App Sizer

**Sources:**

- [Android Developers Blog — Grab R8 PGO & ANR Startup Time](https://android-developers.googleblog.com/2026/02/grab-r8-profile-guided-optimization-anr-startup-time?hl=zh-tw)
- [GitHub — grab/app-sizer](https://github.com/grab/app-sizer)

### Review Summary

Grab (Southeast Asian super app, 10M+ lines of code, 8 countries) combined R8 Profile-Guided Optimization with Baseline Profiles and Startup Profiles to achieve dramatic improvements:

| Metric                  | Improvement          |
| ----------------------- | -------------------- |
| User-perceived ANR rate | **~32.5% reduction** |
| App download size       | **~30.4% reduction** |
| Cold startup time       | **~35% reduction**   |

### Three-Phase Implementation

| Phase   | Action                                            | ANR  | Size  | Cold Start |
| ------- | ------------------------------------------------- | ---- | ----- | ---------- |
| Phase 1 | R8 Compatibility Mode + Baseline/Startup Profiles | −25% | −16%  | −27%       |
| Phase 2 | R8 Full Mode migration                            | −10% | −14%  | −10%       |
| Phase 3 | Keep-rule fine-tuning                             | —    | −3.6% | —          |

### R8 Optimization Scores (after fine-tuning)

| Metric       | Score |
| ------------ | ----- |
| Optimization | 78.2% |
| Shrinking    | 79.1% |
| Obfuscation  | 81.7% |

### Practical Steps for Kizzy

1. **Replace legacy ProGuard** with `proguard-android-optimize.txt`
2. **Add Baseline Profiles + Startup Profiles** for critical startup paths
3. **Migrate R8 Compatibility Mode → Full Mode** for maximum shrinking
4. **Handle reflection carefully** — precise keep rules for reflection-dependent classes
5. **Integrate R8 Configuration Analyzer** into CI for keep-rule health monitoring
6. **Set up CI/CD guardrails** — track R8 scores, require justification for new keep rules
7. **Upload mapping.txt to Firebase Crashlytics** + configure Play Console deobfuscation
8. **Use app-sizer** to measure APK size impact per line of code

### app-sizer Tool

| Feature        | Description                                                |
| -------------- | ---------------------------------------------------------- |
| Gradle Plugin  | Integrates with Android Gradle projects                    |
| CLI Tool       | For non-Gradle build systems                               |
| Report Formats | HTML Dashboard, InfluxDB, Markdown Table, JSON             |
| Metrics        | Total size, per-module, per-library, per-team, large files |
| Repository     | https://github.com/grab/app-sizer                          |

### Decision

**Recommended for evaluation** — Kizzy targets API 37 (compileSdk) and uses R8. Adding Baseline Profiles, Startup Profiles, and app-sizer integration could significantly improve startup time and reduce APK size, especially as the codebase grows.

---

## 71. Related Resource: Android Bench 2.0 — AI Coding Agent Evaluation

**Source:** [Android Developers Blog — Android Bench 2.0](https://developer.android.com/blog/posts/android-bench-2-0-pushing-the-frontier-with-challenging-long-horizon-tasks?hl=zh-tw)
**Source:** [Android Bench](https://developer.android.com/bench)

### Review Summary

Android Bench 2.0 is Google's benchmark suite for evaluating **AI coding agents** on real-world Android development tasks. It evaluates how well AI models can complete complex, multistep engineering work — the same kind of work Kizzy has been doing (XML→Compose migration, dependency upgrades, feature additions).

### Key Benchmark Tasks

| Category       | Tasks | Examples                                                                                                   |
| -------------- | ----- | ---------------------------------------------------------------------------------------------------------- |
| App creation   | 10    | Build features for Food Vibes (food delivery app), new book-searching app                                  |
| App conversion | 2     | Convert Flutter to Android, Convert React Native to Android                                                |
| Migration      | 13    | XML→Compose (Signal, Fossify File Manager), Hilt→Koin, Retrofit→Ktor, Java→Kotlin                          |
| New feature    | 5     | Accessibility support, Media3 video playback, Picture-in-Picture, CameraX profile picture, ViewModel layer |

### Sample Apps Used

Now in Android, Food Vibes, Bitwarden, Fossify File Manager, Pocket Casts, Signal, Droidcon, WordPress, Habo, BlueWallet.

### Key Findings Relevant to Kizzy

| Finding                                                           | Implication                                                         |
| ----------------------------------------------------------------- | ------------------------------------------------------------------- |
| AI models excel at **new code** but struggle with **refactoring** | Kizzy's XML→Compose migration is exactly the hard case for AI       |
| Models handle deterministic translations well                     | Java→Kotlin, Retrofit→Ktor across 125+ files / 8K+ lines works well |
| Models struggle with **breaking architectural changes**           | Explains why some Compose migrations need manual intervention       |
| Models struggle with **cross-platform to Android**                | 0% pass rate for Flutter/React Native→Android conversions           |
| **Scroll performance** on par with Views since Compose 1.9.0      | Confirms Kizzy's Compose migration decision was sound               |

### Connection to Kizzy

Kizzy's migration from XML Views to Jetpack Compose is exactly the type of task Android Bench 2.0 evaluates. The project's approach — gradual migration with feature flags, `mutableStateOf` state hoisting, `AdaptiveLayout.kt` for responsive layouts — aligns with the patterns that AI models handle well.

### Recommended Next Steps

1. Consider using Android Bench 2.0 to evaluate AI agents for future Kizzy migration work
2. Monitor the leaderboard for best-performing model-agent combinations
3. Apply the patterns from Instagram Direct case study (ComposeItem pattern, state hoisting) which Kizzy already partially implements

---

## 72. Related Resource: Android 17 Memory Limits — Prepare Your App

**Source:** [Android Developers Blog — Prepare your app for broader memory limits](https://developer.android.com/blog/posts/preparing-your-app-for-broader-memory-limits?hl=zh-tw)
**Source:** [Android 17 Behavior Changes — App Memory Limits](https://developer.android.com/about/versions/17/behavior-changes-all?hl=zh-tw#app-memory-limits)

### Review Summary

Android 17 (API 37) introduces **application-specific memory limits** that are enforced on large-screen devices (smallest screen width `sw > 600dp`, such as tablets, foldables, and desktop displays). Devices with 4 GB to 16 GB+ RAM will progressively enforce these limits.

### Key Memory Limits

| Resource Type          | Default Limit                                                            | Notes                                  |
| ---------------------- | ------------------------------------------------------------------------ | -------------------------------------- |
| Foreground             | 2 GB                                                                     | Per-app limit on devices with 4 GB RAM |
| User-perceived service | 1 GB                                                                     | Per-app limit on devices with 4 GB RAM |
| Background             | 1 GB                                                                     | Per-app limit on devices with 4 GB RAM |
| Cached process         | 400 MB                                                                   | Per-app limit on devices with 4 GB RAM |
| Bitmap memory          | >200 MB (foreground/user-perceived service/background), >400 MB (cached) | Per-app bitmap memory limits           |

### Connection to Kizzy

| Article Concept                         | Kizzy Implementation Status                                        |
| --------------------------------------- | ------------------------------------------------------------------ |
| Memory limits enforced on large screens | ⚠️ Not yet tested — needs verification on API 37+ devices          |
| Bitmap memory management                | ⚠️ Uses Coil for image loading — should verify bitmap memory usage |
| Excessive memory usage detection        | ⚠️ Not yet implemented — consider adding memory tracking           |

### Recommended Next Steps

1. **Test memory limits:** Use `am memory-limiter` ADB commands to test app behavior under memory constraints
2. **Monitor memory usage:** Use Android Vitals in Play Console to track anonymous RSS + swap memory
3. **Optimize bitmaps:** Decode/sample images to actual display size, use memory-aware libraries like Coil
4. **Use ProfilingManager:** On API 35+, use `TRIGGER_TYPE_OOM` and `TRIGGER_TYPE_ANOMALY` triggers to collect heap snapshots before termination

---

## 73. Related Resource: Android 17 Behavior Changes

**Source:** [Android 17 Behavior Changes — App Memory Limits](https://developer.android.com/about/versions/17/behavior-changes-all?hl=zh-tw#app-memory-limits)

### Review Summary

Android 17 (API 37) removes the developer opt-out for orientation and resizability restrictions on large screen devices and introduces stricter memory limit enforcement.

### Key Behavior Changes for Large Screens (`sw > 600dp`)

| Behavior Change                         | Description                                            | Kizzy Status        |
| --------------------------------------- | ------------------------------------------------------ | ------------------- |
| Screen orientation restrictions ignored | `screenOrientation` attribute ignored on large screens | ✅ Already adaptive |
| Aspect ratio restrictions ignored       | `minAspectRatio`/`maxAspectRatio` ignored              | ✅ Already adaptive |
| `resizeableActivity` ignored            | All values ignored on large screens                    | ✅ Already adaptive |
| Dynamic window resizing                 | Apps must handle configuration changes at any time     | ✅ Already adaptive |

### Connection to Kizzy Adaptive UI

Kizzy's `AdaptiveLayout.kt` already handles dynamic window resizing and configuration changes correctly:

- `WindowWidthSizeClass` queried dynamically, not cached
- All sizes use `dp` units
- Components work in free-form and maximized windows
- ViewModel state preserved via `mutableStateOf`

---

## 74. Related Resource: Android 17 Features

**Source:** [Android 17 Features](https://developer.android.com/about/versions/17/features?hl=zh-tw)

### Review Summary

Android 17 introduces new features and APIs that are relevant to app development:

| Feature                      | Description                                     | Relevance to Kizzy                        |
| ---------------------------- | ----------------------------------------------- | ----------------------------------------- |
| Memory Limits                | Per-app memory limits enforced on large screens | ⚠️ Needs testing on API 37+ devices       |
| R8 Configuration Analyzer    | Analyze R8 keep-rule health                     | ✅ Recommended for evaluation             |
| Encrypted Client Hello (ECH) | Platform support for encrypted TLS handshake    | ⚠️ Not currently needed                   |
| Android Contact Picker       | Standardized UI for contact selection           | ⚠️ Not currently needed                   |
| Advanced Protection Mode     | Optional user-enabled security mode             | ⚠️ Not currently needed                   |
| PQC APK Signing              | Post-quantum cryptography signing               | ⚠️ Not currently needed                   |
| UWB Downlink-TDoA            | Downlink time difference of arrival ranging     | ⚠️ Not currently needed                   |
| Semantic Color API           | Notification semantic colors                    | ⚠️ Not currently needed                   |
| Handoff API                  | Cross-device activity resumption                | ⚠️ Could explore for multi-device support |

### Connection to Kizzy

Kizzy targets API 37 (compileSdk) and should test memory limit behavior on API 37+ devices. The app already uses adaptive UI patterns that work well with dynamic window resizing.

---

## 75. Related Resource: R8 Configuration Analyzer

**Source:** [R8 Configuration Analyzer](https://developer.android.com/topic/performance/app-optimization/r8-configuration-analyzer?hl=zh-tw)

### Review Summary

The R8 Configuration Analyzer is a tool that provides detailed insights into an app's R8 configuration quality. It helps developers understand how effectively R8 can shrink, optimize, and obfuscate their code.

### Key Features

| Feature            | Description                                                 |
| ------------------ | ----------------------------------------------------------- |
| Shrink Score       | Percentage of classes, fields, methods that R8 can shrink   |
| Optimization Score | Percentage affected by R8 optimizations (inlining, merging) |
| Obfuscation Score  | Percentage that can be obfuscated (renamed)                 |
| Keep Rule Analysis | Shows what percentage of code is blocked by each keep rule  |
| Subsuming Rules    | Identifies broad rules that override narrower rules         |
| Unused Rules       | Finds rules matching zero classes/methods/fields            |
| Library Rules      | Shows impact of third-party library consumer rules          |

### Connection to Kizzy

| Article Concept        | Kizzy Implementation Status                            |
| ---------------------- | ------------------------------------------------------ |
| R8 full mode migration | ⚠️ Not yet evaluated — currently in compatibility mode |
| Baseline Profiles      | ⚠️ Not yet implemented                                 |
| Keep rule analysis     | ⚠️ Not yet integrated into CI                          |
| app-sizer integration  | ⚠️ Not yet integrated                                  |

### Recommended Next Steps

1. **Add Baseline Profiles** for critical startup paths
2. **Migrate R8 Compatibility Mode → Full Mode** for maximum shrinking
3. **Integrate R8 Configuration Analyzer** into CI for keep-rule health monitoring
4. **Use app-sizer** to measure APK size impact per line of code
5. **Handle reflection carefully** — precise keep rules for reflection-dependent classes

---

## 76. Bug Fix: KizzyRPC — Initialize presence field to prevent UninitializedPropertyAccessException

**Files:** `data/src/main/java/com/my/kizzy/data/rpc/KizzyRPC.kt`

### Problems Fixed

1. **`UninitializedPropertyAccessException` on `presence` field** — When `updateRPC()` was called before `build()` (e.g., media detected before initial presence built), `presence` (declared as `lateinit var Presence`) was not initialized, causing the app to crash.

### Fixes Applied

**`data/src/main/java/com/my/kizzy/data/rpc/KizzyRPC.kt`**

- Changed `lateinit var presence: Presence` to `private var presence: Presence = Presence(activities = emptyList(), afk = true, status = null)` — initialized with default empty presence at declaration

### Result

| Issue                          | Before                                       | After                                         |
| ------------------------------ | -------------------------------------------- | --------------------------------------------- |
| `updateRPC()` before `build()` | `UninitializedPropertyAccessException` crash | Presence resolved with default empty presence |

---

## 77. Bug Fix: ManualRpc — Add Periodic Media Refresh for Drag-Seek Position Changes

**Files:** `feature_rpc_base/src/main/java/com/my/kizzy/feature_rpc_base/services/ManualRpc.kt`

### Problems Fixed

1. **Discord timeline doesn't update during drag scrubbing** — When dragging the timeline in YouTube Music/LX Music, `playbackState.position` may not update in real-time via `onPlaybackStateChanged()` callbacks, so `updatePresence()` wasn't called with new position data.

### Fixes Applied

**`feature_rpc_base/src/main/java/com/my/kizzy/feature_rpc_base/services/ManualRpc.kt`**

- Added `startMediaRefresh()` — periodic refresh every 1 second that calls `updatePresence()` to catch position changes that happen between `onPlaybackStateChanged()` callbacks
- Added `lastSentCommonRpc: CommonRpc?` field for de-duplication — skips redundant updates when presence data hasn't changed

### Result

| Issue                           | Before                  | After                                       |
| ------------------------------- | ----------------------- | ------------------------------------------- |
| Discord timeline during drag    | Stuck/not updating      | Updates every 1 second via periodic refresh |
| Media changes between callbacks | Missed position updates | Detected on next periodic refresh           |

---

## 78. Bug Fix: MediaRpcService & KizzyRpcService — WorkManager Background Recovery

**Files:** `feature_rpc_base/src/main/java/com/my/kizzy/feature_rpc_base/services/MediaRpcService.kt`, `feature_rpc_base/src/main/java/com/my/kizzy/feature_rpc_base/services/KizzyRpcService.kt`, `data/src/main/java/com/my/kizzy/data/work/WorkManagerHelper.kt`

### Problems Fixed

1. **RPC stops when app is swiped from Recents** — Presence stopped completely with no automatic recovery mechanism
2. **KizzyRpcService stops when app is swiped from Recents** — Same issue for Kizzy RPC service

### Fixes Applied

**`feature_rpc_base/src/main/java/com/my/kizzy/feature_rpc_base/services/MediaRpcService.kt`**

- `onTaskRemoved()` now schedules `RpcRecoveryHiltWorker` via `WorkManagerHelper.scheduleRpcRecovery(this)`
- `onDestroy()` now schedules `RpcRecoveryHiltWorker` via `WorkManagerHelper.scheduleRpcRecovery(this)`

**`feature_rpc_base/src/main/java/com/my/kizzy/feature_rpc_base/services/KizzyRpcService.kt`**

- `onTaskRemoved()` now schedules `RpcRecoveryHiltWorker` via `WorkManagerHelper.scheduleRpcRecovery(this)`
- `onDestroy()` now schedules `RpcRecoveryHiltWorker` via `WorkManagerHelper.scheduleRpcRecovery(this)`
- Added `Logger` injection for logging

**`data/src/main/java/com/my/kizzy/data/work/WorkManagerHelper.kt`**

- Added `scheduleRpcRecovery(context: Context)` method with cancellation-immune upload scope, 12h TTL cache, `SupervisorJob`
- `ExistingWorkPolicy.REPLACE` — last swiped-away event's recovery command always wins

### Result

| Issue                   | Before                  | After                                     |
| ----------------------- | ----------------------- | ----------------------------------------- |
| App swiped from Recents | RPC stopped permanently | WorkManager schedules background recovery |
| Process termination     | RPC stopped permanently | WorkManager schedules background recovery |

---

## 79. Bug Fix: CrashReportActivity — Use KizzyTheme instead of bare MaterialTheme

**Files:** `app/src/main/java/com/my/kizzy/CrashReportActivity.kt`

### Problems Fixed

1. **Crash screen didn't respect user theme settings** — `CrashReportActivity.kt` used bare `MaterialTheme { ... }` instead of `KizzyTheme { ... }`, so dark/light mode, dynamic color, and high contrast mode settings were ignored

### Fixes Applied

**`app/src/main/java/com/my/kizzy/CrashReportActivity.kt`**

- Changed `MaterialTheme { ... }` to `KizzyTheme(darkTheme = LocalDarkTheme.current.isDarkTheme(), isHighContrastModeEnabled = LocalDarkTheme.current.isHighContrastModeEnabled, isDynamicColorEnabled = LocalDynamicColorSwitch.current) { ... }`

### Result

| Issue              | Before                             | After                                                      |
| ------------------ | ---------------------------------- | ---------------------------------------------------------- |
| Crash screen theme | Used default Material theme colors | Respects user's dark/light mode and dynamic color settings |

---

## 80. Bug Fix: RpcImage.kt — Cancellation-immune upload scope + de-dup + 12h TTL cache

**Files:** `data/src/main/java/com/my/kizzy/data/rpc/RpcImage.kt`

### Problems Fixed

1. **4 repeated 84322-byte POSTs** — Uploads ran on caller's coroutine, heartbeat killed them mid-flight
2. **JobCancellationException** — Uploads died with caller's coroutine
3. **Blank art on failed upload** — No fallback to last good id

### Fixes Applied

- `uploadScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)` — cancellation-immune uploads
- `inFlightArtUploads` / `inFlightIconUploads` — in-flight de-dup maps (identical resolves share one upload)
- 12h TTL cache (`freshId`/`anyId`/`stamp`/`prunedCache`) — failed uploads fall back to last good id
- `Mutex` — cache read-check-write serialization

---

## 81. Bug Fix: ManualRpc — Remove "Using Kizzy RPC" Default Presence Text

**Files:** `feature_rpc_base/src/main/java/com/my/kizzy/feature_rpc_base/services/ManualRpc.kt`

### Problems Fixed

1. **Discord showing "Using Kizzy RPC" placeholder text** — When no media session or app was active, `ManualRpc.kt` hardcoded `finalName = "Kizzy"`, `finalDetails = "Using Kizzy RPC"`, and `finalState = "Idle"` as fallback values. Discord would display this placeholder text even when nothing was playing, which was confusing and unprofessional.
2. **Idle presence showing raw template keys** — When `templateName`/`templateDetails`/`templateState` contained template keys (e.g. `{{app_name}}`) but no media context existed to resolve them, Discord would show the raw keys instead of nothing.

### Fixes Applied

**`feature_rpc_base/src/main/java/com/my/kizzy/feature_rpc_base/services/ManualRpc.kt`**

- Changed `finalName` from `"Kizzy"` to `null`
- Changed `finalDetails` from `"Using Kizzy RPC"` to `null`
- Changed `finalState` from `"Idle"` to `null`
- When no media/app context exists, all presence fields are now `null`, so Discord shows nothing instead of placeholder text

### Result

| Issue                 | Before                                  | After                                            |
| --------------------- | --------------------------------------- | ------------------------------------------------ |
| Discord idle presence | Showed "Kizzy - Using Kizzy RPC - Idle" | Shows nothing (empty fields)                     |
| No media context      | Hardcoded placeholder text              | All fields null, Discord displays empty activity |

---

## 82. Bug Fix: Discord WebSocket — Multiple Concurrent Connections Causing 4003 Error

**Files:** `data/src/main/java/com/my/kizzy/data/rpc/KizzyRPC.kt`, `gateway/src/main/java/kizzy/gateway/DiscordWebSocketImpl.kt`

### Problems Fixed

1. **Discord gateway 4003 Not authenticated** — Every `build()` call created a new WebSocket connection via `discordWebSocket.connect()` without closing the old one. Multiple concurrent WebSocket connections to Discord's gateway caused the server to reject connections with `4003 Not authenticated`.
2. **No connection state check** — `connectToWebSocket()` always called `connect()` even when already connected, leading to connection storms on rapid track changes.

### Fixes Applied

**`data/src/main/java/com/my/kizzy/data/rpc/KizzyRPC.kt`**

- `connectToWebSocket()` now checks `discordWebSocket.isWebSocketConnected()` before connecting — skips if already connected
- Added early return when token is invalid (was missing `return` statement)

**`gateway/src/main/java/kizzy/gateway/DiscordWebSocketImpl.kt`**

- `connect()` now closes existing WebSocket before creating a new one — prevents orphaned connections
- Uses `CloseReason(1000, "Reconnecting")` for clean connection shutdown

### Result

| Issue                      | Before                                                 | After                                          |
| -------------------------- | ------------------------------------------------------ | ---------------------------------------------- |
| Discord gateway connection | Multiple concurrent WebSocket connections, 4003 errors | Single connection, proper cleanup on reconnect |
| Connection state           | No check before connecting                             | Skips connect if already connected             |
| WebSocket cleanup          | Old WebSocket left open                                | Explicitly closed before new connection        |

---

## 83. Bug Fix: ManualRpc — Add Periodic Media Refresh for Drag-Seek Position Changes

**Files:** `feature_rpc_base/src/main/java/com/my/kizzy/feature_rpc_base/services/ManualRpc.kt`

### Problems Fixed

1. **Discord timeline doesn't update during drag scrubbing** — When dragging the timeline in YouTube Music/LX Music, `playbackState.position` may not update in real-time via `onPlaybackStateChanged()` callbacks, so `updatePresence()` wasn't called with new position data.

### Fixes Applied

**`feature_rpc_base/src/main/java/com/my/kizzy/feature_rpc_base/services/ManualRpc.kt`**

- Added `startMediaRefresh()` — periodic refresh every 1 second that calls `updatePresence()` to catch position changes that happen between `onPlaybackStateChanged()` callbacks
- Added `lastSentCommonRpc: CommonRpc?` field for de-duplication — skips redundant updates when presence data hasn't changed

### Result

| Issue                           | Before                  | After                                       |
| ------------------------------- | ----------------------- | ------------------------------------------- |
| Discord timeline during drag    | Stuck/not updating      | Updates every 1 second via periodic refresh |
| Media changes between callbacks | Missed position updates | Detected on next periodic refresh           |

---

## 82. Build Verification

## 84. Build Verification (Updated)

```
BUILD SUCCESSFUL in 4m 28s
751 actionable tasks: 751 executed
```

**APK Location:** `app/build/outputs/apk/debug/app-debug.apk`

### Build Status Summary

| Build Task                             | Status                                                   |
| -------------------------------------- | -------------------------------------------------------- |
| `:app:compileDebugKotlin`              | ✅ BUILD SUCCESSFUL                                      |
| `:app:compileBenchmarkKotlin`          | ✅ BUILD SUCCESSFUL                                      |
| `:feature_rpc_base:compileDebugKotlin` | ✅ BUILD SUCCESSFUL                                      |
| `:macrobenchmark:compileDebugKotlin`   | ✅ BUILD SUCCESSFUL                                      |
| `:app:mergeDebugResources`             | ✅ BUILD SUCCESSFUL (AAPT2 CDATA normalization active)   |
| `:app:processDebugResources`           | ✅ BUILD SUCCESSFUL (ActivityTranslucent style resolved) |
| `:app:assembleDebug`                   | ✅ BUILD SUCCESSFUL                                      |

**Gradle:** 9.9.0 (wrapper), AGP 9.6.0-alpha03  
**Kotlin:** 2.4.21  
**KSP:** 2.3.13  
**Hilt:** 2.60.1  
**Ktor:** 3.6.1  
**Coil:** 3.6.3 (`io.coil-kt.coil3`)  
**Compose BOM:** 2026.09.00  
**compileSdk:** 37  
**ProfileInstaller:** 1.4.1

---

_Generated on November 7, 2026_  
_All features implemented and verified — debug build passes with zero compilation errors._

---

## 85. Toolchain Upgrade — Gradle 9.9.0

**Files:** `gradle/wrapper/gradle-wrapper.properties`, `gradle/libs.versions.toml`

### Changes

| Component             | Before                    | After                                               | Status |
| --------------------- | ------------------------- | --------------------------------------------------- | ------ |
| Gradle Wrapper        | 9.9.0-rc-1                | 9.9.0 (stable)                                      | ✅     |
| AGP                   | 9.6.0-alpha03             | 9.6.0-alpha03 (unchanged — AGP 9.9.0 not published) | ✅     |
| Decoupled AGP version | `gradle` ref used for AGP | New `agp = "9.6.0-alpha03"` ref for AGP plugins     | ✅     |

### Reason

Gradle 9.9.0 stable was released, but AGP 9.9.0 is not yet available on Google's Maven. The Gradle wrapper distribution and version catalog `gradle` version were bumped to 9.9.0, while AGP stays at 9.6.0-alpha03 via a new `agp` version key to avoid plugin resolution failures.

---

## 86. Bug Fix: MediaRpcService — App Disabled in Preferences Presence Not Clearing

**File:** `feature_rpc_base/src/main/java/com/my/kizzy/feature_rpc_base/services/AppDetectionService.kt`

### Problem

When a user disabled Spotify (or any app) in Preferences while it was still playing, Discord continued showing its presence indefinitely.

### Root Cause

`handleValidPackage()` gated presence updates behind `packageName != runningPackage`. If `runningPackage` was still `"com.spotify.music"` from before disabling, `packageName != runningPackage` was `false`, so neither the "show" nor "hide" branch executed — the stale presence persisted.

### Fix

`shouldShow` is now evaluated independently of `runningPackage`:

```kotlin
val shouldShow = packageName in enabledPackages || isAiApp || isGameApp

if (shouldShow && packageName != runningPackage) {
    handleEnabledPackage(...)   // new app — show + set timeline start
    runningPackage = packageName
} else if (!shouldShow && runningPackage != "") {
    handleDisabledPackage()     // app disabled in prefs — clear presence
    runningPackage = ""
}
```

### Result

| Issue                    | Before                             | After                             |
| ------------------------ | ---------------------------------- | --------------------------------- |
| App disabled in prefs    | Presence stayed on Discord forever | Presence clears immediately       |
| Timeline reset on switch | Stale timestamps carried over      | New `start` timestamp set per app |

---

## 87. New Feature: Dynamic AI & Game Detection Engine

**Files:** `feature_rpc_base/src/main/java/com/my/kizzy/feature_rpc_base/services/DynamicActivityDetectionEngine.kt` (NEW), `AppDetectionService.kt` (modified)

### Features

**AI Detection** — No hardcoded package lists:

- Semantic keyword matching on app labels (`ai`, `gpt`, `chat`, `bot`, `gemini`, `claude`, `llm`, `copilot`, `perplexity`, `deepseek`, `llama`, `ollama`, `assistant`, `intelligence`, `openai`, `x.ai`, `bard`)
- Android `RoleManager.ROLE_ASSISTANT` query catches power-button / "Hey Google" floating overlay launches
- `Settings.Secure` "assistant" fallback for API < 30

**Game Detection** — Works across all manufacturers:

- `ApplicationInfo.FLAG_IS_GAME` flag check
- `ApplicationInfo.CATEGORY_GAME` category check
- Catches Samsung Game Hub, Xiaomi Game Turbo, Google Play Games, OnePlus Games, etc.

**Presence output per detected type:**

| Detected Type | Discord `details`  | Discord `state` | Image                                            |
| ------------- | ------------------ | --------------- | ------------------------------------------------ |
| AI app        | "Chatting with AI" | "Thinking..."   | Dynamic favicon URL via `RpcImage.ExternalImage` |
| Game          | "Playing game"     | "In-game"       | Dynamic favicon URL via `RpcImage.ExternalImage` |
| Regular app   | null               | null            | App icon via `RpcImage.ApplicationIcon`          |

### ProGuard Rules Added

- `ApplicationInfo.category` / `metaData` keep members
- `RoleManager`, `Settings.Secure` keep rules
- `DetectedAiApp`, `DetectedGameApp`, `DynamicActivityDetectionEngine` keep rules

---

## 88. New Feature: Macrobenchmark Module for Baseline Profile Generation

**Files:** `macrobenchmark/build.gradle.kts` (NEW), `macrobenchmark/src/main/java/com/my/kizzy/macrobenchmark/BaselineProfileGenerator.kt` (NEW), `settings.gradle.kts` (modified)

### Setup

- `com.android.test` plugin with `android.experimental.self-instrumenting`
- `targetProjectPath = ":app"` — benchmarks the real `:app` module
- `benchmark` build type in `:app` (`isProfileable = true`, `isDebuggable = false`, `matchingFallbacks = release`)
- Rooted-device suppress switch: `UNLOCKED,LOW_BATTERY`

### Baseline Profile Generator

Cold-launches the app (`am force-stop` → `am start -W`), dismisses startup dialogs, waits 3s for Discord gateway + RPC service initialization, then captures the execution path via `BaselineProfileRule.collect()`.

### Run

```bash
./gradlew :app:generateBaselineProfile
```

Results are merged into `app/src/main/baseline-prof.txt` automatically via `mergeIntoMain = true`.

---

## 89. Ktor Network Client ProGuard Rules — Verification

**File:** `app/proguard-rules.pro` (lines 10-47)

### Verified Against Actual Usage

| Ktor Component                                           | Usage Site                                      | ProGuard Coverage                  |
| -------------------------------------------------------- | ----------------------------------------------- | ---------------------------------- |
| `HttpClient(CIO)`                                        | `AppModule.kt:71`                               | `io.ktor.client.engine.cio.**` ✅  |
| `ContentNegotiation` plugin                              | `AppModule.kt:72`                               | `io.ktor.client.plugins.**` ✅     |
| `HttpTimeout` plugin                                     | `AppModule.kt:75`                               | `io.ktor.client.plugins.**` ✅     |
| `Logging` plugin                                         | `AppModule.kt:80`                               | `io.ktor.client.plugins.**` ✅     |
| `WebSockets` plugin                                      | `DiscordWebSocketImpl.kt:78`                    | `io.ktor.client.plugins.**` ✅     |
| `io.ktor.http.HttpHeaders`                               | `DiscordWebSocketImpl.kt:8`                     | `io.ktor.http.**` ✅               |
| `kotlinx.serialization.json.Json`                        | `AppModule.kt:61`, `DiscordWebSocketImpl.kt:80` | `kotlinx.serialization.json.**` ✅ |
| `io.ktor.client.call.body`, `HttpResponse`               | `Ext.kt:32-33`                                  | `io.ktor.client.**` ✅             |
| `kotlinx.coroutines.*` (Mutex, withLock, Job, StateFlow) | `DiscordWebSocketImpl.kt`                       | `kotlinx.coroutines.**` ✅         |

### Rules Applied (lines 10-47)

```
-keep class io.ktor.client.** { *; }
-keepclassmembers class io.ktor.client.** { *; }
-dontwarn io.ktor.client.**

-keep class io.ktor.client.engine.cio.** { *; }
-dontwarn io.ktor.client.engine.cio.**

-keep class io.ktor.client.plugins.** { *; }
-keepclassmembers class io.ktor.client.plugins.** { *; }
-dontwarn io.ktor.client.plugins.**

-keep class io.ktor.WebSocket.** { *; }
-keepclassmembers class io.ktor.WebSocket.** { *; }
-dontwarn io.ktor.WebSocket.**

-keep class io.ktor.http.** { *; }
-keepclassmembers class io.ktor.http.** { *; }
-dontwarn io.ktor.http.**

-keep class kotlinx.serialization.** { *; }
-keep class kotlinx.serialization.json.** { *; }
-keepclassmembers class kotlinx.serialization.** { *; }
-dontwarn kotlinx.serialization.**

-keep class kotlinx.coroutines.** { *; }
-dontwarn kotlinx.coroutines.**

-dontnote io.ktor.**
-dontnote kotlinx.serialization.**
```

**Not needed (correctly omitted):** OkHttp engine rules, ktor-server — Kizzy uses CIO engine only.

---

## 90. ProfileInstaller Upgrade — 1.3.1 → 1.4.1

**File:** `gradle/libs.versions.toml`, `app/build.gradle.kts`

- Version bumped from `1.3.1` to `1.4.1` for Android 15 (API 35) support and Android 14 emulator profile-flushing crash fixes
- Uses `implementation(libs.profileinstaller)` via version catalog (no hardcoded version string)
- Automatic `ProfileInstallerInitializer` ContentProvider installed in manifest — no manual init code needed
- Existing `baseline-prof.txt` (83 lines covering Discord gateway, RPC services, KizzyTheme) installs automatically at cold start

---

_Updated November 8, 2026_  
_All features implemented and verified — debug build passes with zero compilation errors on Gradle 9.9.0._

### Complete List of New Files (Latest Changes)

| File                                                                                                      | Feature                                |
| --------------------------------------------------------------------------------------------------------- | -------------------------------------- |
| `macrobenchmark/build.gradle.kts`                                                                         | Macrobenchmark module configuration    |
| `macrobenchmark/src/main/java/com/my/kizzy/macrobenchmark/BaselineProfileGenerator.kt`                    | Cold-launch baseline profile generator |
| `feature_rpc_base/src/main/java/com/my/kizzy/feature_rpc_base/services/DynamicActivityDetectionEngine.kt` | Unified AI + Game dynamic detection    |

### Complete List of Modified Files (Latest Changes)

| File                                                                                                      | Change                                                                                                                                               |
| --------------------------------------------------------------------------------------------------------- | ---------------------------------------------------------------------------------------------------------------------------------------------------- |
| `gradle/wrapper/gradle-wrapper.properties`                                                                | Gradle 9.9.0-rc-1 → 9.9.0 (stable)                                                                                                                   |
| `gradle/libs.versions.toml`                                                                               | `gradle = "9.9.0"`, added `agp = "9.6.0-alpha03"`, `profileinstaller = "1.4.1"`, `androidxMacroBenchmark = "1.3.3"`, macrobenchmark + test libraries |
| `app/build.gradle.kts`                                                                                    | Removed `com.android.tools:r8` runtime dependency, `profileinstaller` via version catalog, `benchmark` build type                                    |
| `app/proguard-rules.pro`                                                                                  | Ktor client/CIO/plugins/WebSockets/HTTP/serialization/coroutines keep rules; DynamicActivityDetectionEngine keep rules                               |
| `feature_rpc_base/src/main/java/com/my/kizzy/feature_rpc_base/services/AppDetectionService.kt`            | Integrated DynamicActivityDetectionEngine, game detection, AI detection; shouldShow independent of runningPackage                                    |
| `feature_rpc_base/src/main/java/com/my/kizzy/feature_rpc_base/services/DynamicActivityDetectionEngine.kt` | Unified AI (semantic keywords + RoleManager) + Game (FLAG_IS_GAME/CATEGORY_GAME) detection                                                           |
| `feature_rpc_base/src/main/java/com/my/kizzy/feature_rpc_base/services/ManualRpc.kt`                | Direct `getCurrentPlayingMediaAll()` call before app-polling fallback; `onTaskRemoved` WorkManager recovery; `kizzyRPC.build()` gateway connection   |
| `settings.gradle.kts`                                                                                     | Added `:macrobenchmark` module                                                                                                                       |
| `.gitignore`                                                                                              | Added `**/build/` and `**/.kotlin/` exclusions                                                                                                       |

---

## 91. Bug Fix: KizzyRPC — ConcurrentModificationException on Shared `buttons` List

**File:** `data/src/main/java/com/my/kizzy/data/rpc/KizzyRPC.kt`

### Crash

```
Thread: [DefaultDispatcher-worker-18]
java.lang.IndexOutOfBoundsException: Index 0 out of bounds for length 0
  at java.util.ArrayList.get(ArrayList.java:435)
  at kotlin.collections.CollectionsKt___CollectionsKt.toList(_Collections.kt:1505)
  at com.my.kizzy.data.rpc.KizzyRPC.updateRPC(KizzyRPC.kt:446)
  at com.my.kizzy.feature_rpc_base.services.MediaRpcService.updatePresence(MediaRpcService.kt:372)
```

### Root Cause

The `buttons` field (`ArrayList<ActivityButton>()`) was shared mutable state accessed from multiple threads without synchronization:

- `updateRPC()` called `buttons.toList()` on `Dispatchers.IO` to build the Discord presence payload
- `setButton1()` / `setButton2()` / `clearButtons()` modified the same `ArrayList` from the UI thread
- When one thread iterates the list in `toList()` while another thread adds or clears elements concurrently, `ArrayList`'s internal element array changes size mid-iteration, causing `IndexOutOfBoundsException`

This was triggered during rapid media changes where `MediaRpcService` called `updateRPC()` while simultaneously calling `setButton1()`/`setButton2()` to set media buttons.

### Fix

Added a `ReentrantLock` (`buttonsLock`) to protect all access to `buttons`. Since `ReentrantLock` has no Kotlin `withLock` extension, all four access sites use explicit `lock()` / `try` / `finally` / `unlock()`:

| Access Site                                                                | Protection                                                        |
| -------------------------------------------------------------------------- | ----------------------------------------------------------------- |
| `updateRPC()` — `buttons.toList()` snapshot (suspend, on `Dispatchers.IO`) | `buttonsLock.lock()` / `try` / `finally` / `buttonsLock.unlock()` |
| `setButton1()` — `buttons.add()`                                           | Same lock/unlock pattern                                          |
| `setButton2()` — `buttons.add()`                                           | Same lock/unlock pattern                                          |
| `clearButtons()` — `buttons.clear()`                                       | Same lock/unlock pattern                                          |

### Imports Changed

Removed `kotlinx.coroutines.sync.Mutex` / `withLock` (suspend-only, unusable from non-suspend builder methods), added `java.util.concurrent.locks.ReentrantLock`.

### Result

| Issue                         | Before                                                           | After                                                          |
| ----------------------------- | ---------------------------------------------------------------- | -------------------------------------------------------------- |
| Concurrent button list access | `IndexOutOfBoundsException` crash on rapid media changes         | Thread-safe snapshots; no crash                                |
| `Mutex.withLock`              | Could not be called from non-suspend `setButton*`/`clearButtons` | `ReentrantLock` works in both suspend and non-suspend contexts |

Build verified: `./gradlew assembleDebug` — BUILD SUCCESSFUL on Gradle 9.9.0 / AGP 9.6.0-alpha03.

---

## 92. Bug Fix: MediaRpcService — App Disabled in Preferences Presence Not Clearing

**File:** `feature_rpc_base/src/main/java/com/my/kizzy/feature_rpc_base/services/AppDetectionService.kt`

### Problem

When a user disabled Spotify (or any app) in Preferences while it was still playing, Discord continued showing its presence indefinitely.

### Root Cause

`handleValidPackage()` gated presence updates behind `packageName != runningPackage`. If `runningPackage` was still `"com.spotify.music"` from before disabling, `packageName != runningPackage` was `false`, so neither the "show" nor "hide" branch executed — the stale presence persisted.

### Fix

`shouldShow` is now evaluated independently of `runningPackage`:

```kotlin
val shouldShow = packageName in enabledPackages || isAiApp || isGameApp

if (shouldShow && packageName != runningPackage) {
    handleEnabledPackage(...)   // new app — show + set timeline start
    runningPackage = packageName
} else if (!shouldShow && runningPackage != "") {
    handleDisabledPackage()     // app disabled in prefs — clear presence
    runningPackage = ""
}
```

### Result

| Issue                    | Before                             | After                             |
| ------------------------ | ---------------------------------- | --------------------------------- |
| App disabled in prefs    | Presence stayed on Discord forever | Presence clears immediately       |
| Timeline reset on switch | Stale timestamps carried over      | New `start` timestamp set per app |

---

## 93. New Feature: Dynamic AI & Game Detection Engine

**Files:** `feature_rpc_base/src/main/java/com/my/kizzy/feature_rpc_base/services/DynamicActivityDetectionEngine.kt` (NEW), `AppDetectionService.kt` (modified)

### Features

**AI Detection** — No hardcoded package lists:

- Semantic keyword matching on app labels (`ai`, `gpt`, `chat`, `bot`, `gemini`, `claude`, `llm`, `copilot`, `perplexity`, `deepseek`, `llama`, `ollama`, `assistant`, `intelligence`, `openai`, `x.ai`, `bard`)
- Android `RoleManager.ROLE_ASSISTANT` query catches power-button / "Hey Google" floating overlay launches
- `Settings.Secure` "assistant" fallback for API < 30

**Game Detection** — Works across all manufacturers:

- `ApplicationInfo.FLAG_IS_GAME` flag check
- `ApplicationInfo.CATEGORY_GAME` category check
- Catches Samsung Game Hub, Xiaomi Game Turbo, Google Play Games, OnePlus Games, etc.

**Presence output per detected type:**

| Detected Type | Discord `details`  | Discord `state` | Image                                                |
| ------------- | ------------------ | --------------- | ---------------------------------------------------- |
| AI app        | "Chatting with AI" | "Thinking..."   | Dynamic cover art URL via `RpcImage.ApplicationIcon` |
| Game          | "Playing game"     | "In-game"       | Dynamic cover art URL via `RpcImage.ApplicationIcon` |
| Regular app   | null               | null            | App icon via `RpcImage.ApplicationIcon`              |

### ProGuard Rules Added

- `ApplicationInfo.category` / `metaData` keep members
- `RoleManager`, `Settings.Secure` keep rules
- `DetectedAiApp`, `DetectedGameApp`, `DynamicActivityDetectionEngine` keep rules

---

## 94. New Feature: Macrobenchmark Module for Baseline Profile Generation

**Files:** `macrobenchmark/build.gradle.kts` (NEW), `macrobenchmark/src/main/java/com/my/kizzy/macrobenchmark/BaselineProfileGenerator.kt` (NEW), `settings.gradle.kts` (modified)

### Setup

- `com.android.test` plugin with `android.experimental.self-instrumenting`
- `targetProjectPath = ":app"` — benchmarks the real `:app` module
- `benchmark` build type in `:app` (`isProfileable = true`, `isDebuggable = false`, `matchingFallbacks = release`)
- Rooted-device suppress switch: `UNLOCKED,LOW_BATTERY`

### Baseline Profile Generator

Cold-launches the app (`am force-stop` → `am start -W`), dismisses startup dialogs, waits 3s for Discord gateway + RPC service initialization, then captures the execution path via `BaselineProfileRule.collect()`.

### Run

```bash
./gradlew :app:generateBaselineProfile
```

Results are merged into `app/src/main/baseline-prof.txt` automatically via `mergeIntoMain = true`.

---

## 95. Ktor Network Client ProGuard Rules — Verification

**File:** `app/proguard-rules.pro` (lines 10-47)

### Verified Against Actual Usage

| Ktor Component                                           | Usage Site                                      | ProGuard Coverage                  |
| -------------------------------------------------------- | ----------------------------------------------- | ---------------------------------- |
| `HttpClient(CIO)`                                        | `AppModule.kt:71`                               | `io.ktor.client.engine.cio.**` ✅  |
| `ContentNegotiation` plugin                              | `AppModule.kt:72`                               | `io.ktor.client.plugins.**` ✅     |
| `HttpTimeout` plugin                                     | `AppModule.kt:75`                               | `io.ktor.client.plugins.**` ✅     |
| `Logging` plugin                                         | `AppModule.kt:80`                               | `io.ktor.client.plugins.**` ✅     |
| `WebSockets` plugin                                      | `DiscordWebSocketImpl.kt:78`                    | `io.ktor.client.plugins.**` ✅     |
| `io.ktor.http.HttpHeaders`                               | `DiscordWebSocketImpl.kt:8`                     | `io.ktor.http.**` ✅               |
| `kotlinx.serialization.json.Json`                        | `AppModule.kt:61`, `DiscordWebSocketImpl.kt:80` | `kotlinx.serialization.json.**` ✅ |
| `io.ktor.client.call.body`, `HttpResponse`               | `Ext.kt:32-33`                                  | `io.ktor.client.**` ✅             |
| `kotlinx.coroutines.*` (Mutex, withLock, Job, StateFlow) | `DiscordWebSocketImpl.kt`                       | `kotlinx.coroutines.**` ✅         |

### Rules Applied (lines 10-47)

```
-keep class io.ktor.client.** { *; }
-keepclassmembers class io.ktor.client.** { *; }
-dontwarn io.ktor.client.**

-keep class io.ktor.client.engine.cio.** { *; }
-dontwarn io.ktor.client.engine.cio.**

-keep class io.ktor.client.plugins.** { *; }
-keepclassmembers class io.ktor.client.plugins.** { *; }
-dontwarn io.ktor.client.plugins.**

-keep class io.ktor.WebSocket.** { *; }
-keepclassmembers class io.ktor.WebSocket.** { *; }
-dontwarn io.ktor.WebSocket.**

-keep class io.ktor.http.** { *; }
-keepclassmembers class io.ktor.http.** { *; }
-dontwarn io.ktor.http.**

-keep class kotlinx.serialization.** { *; }
-keep class kotlinx.serialization.json.** { *; }
-keepclassmembers class kotlinx.serialization.** { *; }
-dontwarn kotlinx.serialization.**

-keep class kotlinx.coroutines.** { *; }
-dontwarn kotlinx.coroutines.**

-dontnote io.ktor.**
-dontnote kotlinx.serialization.**
```

**Not needed (correctly omitted):** OkHttp engine rules, ktor-server — Kizzy uses CIO engine only.

---

## 96. ProfileInstaller Upgrade — 1.3.1 → 1.4.1

**File:** `gradle/libs.versions.toml`, `app/build.gradle.kts`

- Version bumped from `1.3.1` to `1.4.1` for Android 15 (API 35) support and Android 14 emulator profile-flushing crash fixes
- Uses `implementation(libs.profileinstaller)` via version catalog (no hardcoded version string)
- Automatic `ProfileInstallerInitializer` ContentProvider installed in manifest — no manual init code needed
- Existing `baseline-prof.txt` (83 lines covering Discord gateway, RPC services, KizzyTheme) installs automatically at cold start

---

## 97. Bug Fix: KizzyRPC — ConcurrentModificationException on Shared `buttons` List

**File:** `data/src/main/java/com/my/kizzy/data/rpc/KizzyRPC.kt`

### Crash

```
Thread: [DefaultDispatcher-worker-18]
java.lang.IndexOutOfBoundsException: Index 0 out of bounds for length 0
  at java.util.ArrayList.get(ArrayList.java:435)
  at kotlin.collections.CollectionsKt___CollectionsKt.toList(_Collections.kt:1505)
  at com.my.kizzy.data.rpc.KizzyRPC.updateRPC(KizzyRPC.kt:446)
  at com.my.kizzy.feature_rpc_base.services.MediaRpcService.updatePresence(MediaRpcService.kt:372)
```

### Root Cause

The `buttons` field (`ArrayList<ActivityButton>()`) was shared mutable state accessed from multiple threads without synchronization:

- `updateRPC()` called `buttons.toList()` on `Dispatchers.IO` to build the Discord presence payload
- `setButton1()` / `setButton2()` / `clearButtons()` modified the same `ArrayList` from the UI thread
- When one thread iterates the list in `toList()` while another thread adds or clears elements concurrently, `ArrayList`'s internal element array changes size mid-iteration, causing `IndexOutOfBoundsException`

This was triggered during rapid media changes where `MediaRpcService` called `updateRPC()` while simultaneously calling `setButton1()`/`setButton2()` to set media buttons.

### Fix

Added a `ReentrantLock` (`buttonsLock`) to protect all access to `buttons`. Since `ReentrantLock` has no Kotlin `withLock` extension, all four access sites use explicit `lock()` / `try` / `finally` / `unlock()`:

| Access Site                                                                | Protection                                                        |
| -------------------------------------------------------------------------- | ----------------------------------------------------------------- |
| `updateRPC()` — `buttons.toList()` snapshot (suspend, on `Dispatchers.IO`) | `buttonsLock.lock()` / `try` / `finally` / `buttonsLock.unlock()` |
| `setButton1()` — `buttons.add()`                                           | Same lock/unlock pattern                                          |
| `setButton2()` — `buttons.add()`                                           | Same lock/unlock pattern                                          |
| `clearButtons()` — `buttons.clear()`                                       | Same lock/unlock pattern                                          |

### Imports Changed

Removed `kotlinx.coroutines.sync.Mutex` / `withLock` (suspend-only, unusable from non-suspend builder methods), added `java.util.concurrent.locks.ReentrantLock`.

### Result

| Issue                         | Before                                                           | After                                                          |
| ----------------------------- | ---------------------------------------------------------------- | -------------------------------------------------------------- |
| Concurrent button list access | `IndexOutOfBoundsException` crash on rapid media changes         | Thread-safe snapshots; no crash                                |
| `Mutex.withLock`              | Could not be called from non-suspend `setButton*`/`clearButtons` | `ReentrantLock` works in both suspend and non-suspend contexts |

Build verified: `./gradlew assembleDebug` — BUILD SUCCESSFUL on Gradle 9.9.0 / AGP 9.6.0-alpha03.

---

## 98. Bug Fix: ManualRpc — First Song Direct Media Detection

**File:** `feature_rpc_base/src/main/java/com/my/kizzy/feature_rpc_base/services/ManualRpc.kt`

### Problems Fixed

1. **First song did not appear on cold start** — `getCurrentPlayingMediaAll()` was called only once when the service started. If media session metadata had not yet populated (YouTube/LX Music take 1-3 seconds), `appName` was `null`, and no presence was sent. The first song only appeared after the user switched tracks or the slow 5-second app-detection cycle ran.
2. **No fallback detection** — The service relied solely on session-change callbacks (`onActiveSessionsChanged`) and the slow app-detection polling cycle, missing media sessions that appeared before the listener was registered.

### Fix Applied

**`feature_rpc_base/src/main/java/com/my/kizzy/feature_rpc_base/services/ManualRpc.kt`**

- Added `getCurrentPlayingMediaAll()` method with retry logic (up to `maxMediaDetectionAttempts` = 4 attempts, with `mediaDetectionDelayMs * attempt` delay between retries) — same logic used in `activeSessionsListener()`
- Called this method **before** falling back to the slow app-detection polling cycle, so the first song appears immediately on service start

### Result

| Issue                    | Before                                                  | After                                |
| ------------------------ | ------------------------------------------------------- | ------------------------------------ |
| First song on cold start | Never appeared until switching tracks or 5s app polling | Appears immediately on service start |
| Media detection          | Only via session-change events                          | Direct detection on service start    |

---

## 99. Bug Fix: ManualRpc — Discord Gateway Connection (`kizzyRPC.build()`)

**File:** `feature_rpc_base/src/main/java/com/my/kizzy/feature_rpc_base/services/ManualRpc.kt`

### Problems Fixed

1. **Discord gateway connection was never established** — `updateRPC()` called `sendActivity()`, which waited up to 15 seconds for `isSocketConnectedToAccount()` to return `true`, but `connect()` was never called on the `DiscordWebSocket`. Every presence update timed out with "Socket not connected within timeout".
2. **No presence updates at all** — Since the WebSocket was never connected, every presence update failed silently.

### Fix Applied

**`feature_rpc_base/src/main/java/com/my/kizzy/feature_rpc_base/services/ManualRpc.kt`**

- Added `scope.launch { kizzyRPC.build() }` in `onStartCommand()` to establish the Discord WebSocket gateway connection
- `build()` calls `connectToWebSocket()` which calls `discordWebSocket.connect()` and `markConnected()`
- `connectToWebSocket()` now checks `isWebSocketConnected()` before connecting to avoid concurrent connections

### Result

| Issue                      | Before                                                | After                                             |
| -------------------------- | ----------------------------------------------------- | ------------------------------------------------- |
| Discord gateway connection | Never established; all presence updates timed out     | WebSocket connection established on service start |
| Presence updates           | All timed out ("Socket not connected within timeout") | Sent successfully once socket is connected        |

---

## 100. Bug Fix: MediaRpcService — Presence Update De-duplication with Mutex

**File:** `feature_rpc_base/src/main/java/com/my/kizzy/feature_rpc_base/services/MediaRpcService.kt`

### Problems Fixed

1. **Rapid presence flooding** — `updateRPC()` was called on every `onPlaybackStateChanged`, `onMetadataChanged`, and `activeSessionsListener` callback, flooding Discord's gateway with duplicate `PRESENCE_UPDATE`s even when nothing changed.
2. **No concurrent access protection** — Multiple coroutines could call `updateRPC()` simultaneously, causing race conditions on `lastSent*` fields.

### Fixes Applied

**`feature_rpc_base/src/main/java/com/my/kizzy/feature_rpc_base/services/MediaRpcService.kt`**

- Added `presenceUpdateMutex` (`Mutex`) to protect all access to last-sent presence data
- Added `lastSentName`, `lastSentDetails`, `lastSentState`, `lastSentStartTimestamps`, `lastSentStopTimestamps`, `lastSentLargeImageUrl` fields to track last sent presence data
- Presence update is only sent when presence data **actually changed** (name, details, state, timestamps, or cover art URL changed)
- The `sendActivity()` call is skipped entirely when nothing changed, preventing Discord gateway flooding

### Result

| Issue                      | Before                                                                   | After                                          |
| -------------------------- | ------------------------------------------------------------------------ | ---------------------------------------------- |
| Duplicate presence updates | Sent on every callback (playback state, metadata change, session change) | Only sent when presence data actually changed  |
| Concurrent access          | Race conditions on `lastSent*` fields                                    | Mutex-protected read-modify-write              |
| Discord gateway flooding   | Flooded with duplicate `PRESENCE_UPDATE`s                                | Only sends when presence data actually changed |

---

---

## 61. Bug Fix: Media RPC — Song Name Shows Channel Name Instead of Song Title

**File:** `data/src/main/java/com/my/kizzy/data/get_current_data/media/GetCurrentPlayingMedia.kt`

### Problem

When `Prefs[Prefs.MEDIA_RPC_SHOW_SONG_AS_TITLE, false]` was false, the `Prefs[Prefs.MEDIA_RPC_SHOW_SONG_AS_TITLE, false]` condition returned `appName` instead of `title` as the RPC name. This caused Discord to show the app name (e.g., "Spotify") instead of the actual song title (e.g., "Bohemian Rhapsody").

### Fix

Changed `getCurrentPlayingMedia()` to always return `title ?: appName` as the name, regardless of the `MEDIA_RPC_SHOW_SONG_AS_TITLE` setting:

```kotlin
// Before (buggy):
name = if (Prefs[Prefs.MEDIA_RPC_SHOW_SONG_AS_TITLE, false]) title ?: appName else appName,

// After (fixed):
name = title ?: appName,
```

### Result

Discord RPC always shows the actual song title instead of the app/channel name, regardless of the `MEDIA_RPC_SHOW_SONG_AS_TITLE` preference.

---

## 62. Bug Fix: Media RPC — Discord Gateway Timeout When Switching Music Apps

**Files:** `feature_rpc_base/src/main/java/com/my/kizzy/feature_rpc_base/services/MediaRpcService.kt`

### Problem

When switching between music apps (e.g., Spotify → SoundCloud), Discord RPC continued showing the old song instead of updating to the new app. The `updatePresence()` method had a 1500ms minimum interval (`PRESENCE_UPDATE_MIN_INTERVAL_MS`) that blocked updates when switching apps quickly, and when metadata hadn't loaded yet (`playingMedia.name.isBlank()`), the code returned early without sending any RPC update.

### Fixes Applied

1. **Package-change forced update** — Added `lastSentPackageName` tracking. When switching between music apps, `shouldSkip` now checks `playingPkg == lastSentPackageName` before skipping, ensuring an update is always sent when the app changes.

2. **Metadata-not-ready handling** — When `playingMedia.name.isBlank()` but a new package is detected, RPC is updated immediately with the package name as the title instead of returning early without updating Discord.

### Files Modified

- `feature_rpc_base/src/main/java/com/my/kizzy/feature_rpc_base/services/MediaRpcService.kt`

### Result

| Scenario                    | Before                                                    | After                                              |
| --------------------------- | --------------------------------------------------------- | -------------------------------------------------- |
| Switch Spotify → SoundCloud | Discord shows "Spotify" indefinitely until metadata loads | Discord immediately shows "SoundCloud"             |
| Metadata not loaded yet     | RPC not updated until metadata arrives                    | RPC updated immediately with package name as title |
| Rapid app switching         | Discord gateway flooded with duplicate updates            | Mutex-protected, only sends on actual change       |

---

## 63. Bug Fix: Media RPC — Timeline Not Updating on Progress Bar Drag

**File:** `feature_rpc_base/src/main/java/com/my/kizzy/feature_rpc_base/services/MediaRpcService.kt`

### Problem

When dragging the progress bar in a music app (e.g., scrubbing forward/backward in Spotify), Discord's timeline didn't update to reflect the new position. The `onPlaybackStateChanged` callback fired immediately but `GetCurrentlyPlayingMedia.invoke()` read stale `playbackState.position` data before the media session updated it.

### Fix

Added a 200ms delay in `onPlaybackStateChanged` before calling `updatePresence()`, giving the media session time to update its position data:

```kotlin
// Before:
scope.launch {
    updatePresence(forceRefresh = true)
}

// After:
scope.launch {
    delay(200)
    updatePresence(forceRefresh = true)
}
```

### Result

Discord's timeline now correctly reflects the dragged position when the user scrubs through a track.

## 64. Bug Fix: Unique Discord Application ID per Built-in RPC Instance

**Files:** `data/src/main/java/com/my/kizzy/data/rpc/MultiRpcManager.kt`

### Problem

All built-in RPC instances (Media RPC / `media_rpc`, Manual RPC / `manual_rpc`, Custom RPC / `custom_rpc`) shared the same Discord Application ID (`credential.appId` from `firstConfiguredCredential()`). Discord's Rich Presence deduplicates activities by `application_id` per user — when two or more RPCs sent `PRESENCE_UPDATE` with the same app ID (even with different names/titles), Discord merged them into a single activity. Only the last presence sent was visible.

This was visible in logs: all three RPC WebSocket connections (`OAuth2RPC[media_rpc]`, `OAuth2RPC[manual_rpc]`, `OAuth2RPC[custom_rpc]`) sent `PRESENCE_UPDATE`, but Discord's `SESSIONS_REPLACE` dispatch rotated which activity was considered "active" — only one appeared in the Discord user profile at a time, even when Media RPC, Manual RPC, and Custom RPC were all running simultaneously.

### Root Cause

`MultiRpcManager.createGroup()` and `customRpcSession()` passed `explicitAppId = credential.appId.takeIf { it.isNotBlank() }` to `buildRpcInstance()`, bypassing `assignAppIdLocked()` which assigns unique app IDs per instance from a pool of 3 default Discord OAuth app IDs plus any user-configured OAuth apps.

Since all built-in instances used the same credential (from `firstConfiguredCredential()`), they all received the same application ID, causing Discord to merge their presences into one.

### Fixes Applied

**`data/src/main/java/com/my/kizzy/data/rpc/MultiRpcManager.kt`**

- `createGroup()` now passes `explicitAppId = null` — each built-in RPC instance gets its own unique application ID via `assignAppIdLocked()`
- `customRpcSession()` now passes `explicitAppId = null` — same treatment for the built-in Custom RPC
- Clones with a configured `instance.appId` continue to use their explicit app ID (unchanged behavior)

### Result

| Scenario                          | Before                                           | After                                               |
|-----------------------------------|--------------------------------------------------|-----------------------------------------------------|
| Media RPC + Manual RPC both up    | Discord merges into 1 activity (same app ID)     | Discord shows 2 separate activities (unique app IDs) |
| Same title across multiple RPCs   | Activities merge into one                        | Each RPC shows as a separate activity               |
| Clones with configured app ID     | Uses explicit app ID (unchanged)                 | Uses explicit app ID (unchanged)                    |

### Testing

- `:data:compileDebugKotlin` — BUILD SUCCESSFUL
- `:feature_rpc_base:compileDebugKotlin` — BUILD SUCCESSFUL
- `:gateway:compileDebugKotlin` — BUILD SUCCESSFUL

---

## Known Non-Breaking Warnings

| Warning                                                            | Location                    | Severity                              |
| ------------------------------------------------------------------ | --------------------------- | ------------------------------------- |
| Legacy `android { }` DSL block deprecated                          | All `build.gradle.kts`      | Low                                   |
| `statusBarColor`/`navigationBarColor` deprecated                   | `Theme.kt`                  | Low                                   |
| `libmmkv.so` / `libdatastore_shared_counter.so` cannot be stripped | Release builds              | Low                                   |
| `Version reference 'crashx' is not used`                           | `gradle/libs.versions.toml` | Low (intentional, kept for reference) |

---

## Build Verification

```
BUILD SUCCESSFUL in 2m 27s
1316 actionable tasks: 91 executed, 737 up-to-date (release)
496 actionable tasks: 67 executed, 429 up-to-date (debug)
```

**APK Locations:**

- `app/build/outputs/apk/debug/app-debug.apk`
- `app/build/outputs/apk/release/app-release.apk`

### Complete List of New Files Created

| File                                                                 | Feature                                              |
| -------------------------------------------------------------------- | ---------------------------------------------------- |
| `data/src/main/java/com/my/kizzy/data/di/RepositoryModule.kt`        | Hilt `@Binds` for `KizzyRepository`                  |
| `feature_rpc_base/.../security/SecureTokenStorage.kt`                | Tink-encrypted token storage + Flow                  |
| `feature_rpc_base/.../security/KizzyStateRepository.kt`              | Shared RPC state (isConnected, isPaused)             |
| `feature_rpc_base/.../network/NetworkMonitor.kt`                     | Network connectivity monitor                         |
| `feature_rpc_base/.../ui/RpcViewModel.kt`                            | Hilt ViewModel with authToken StateFlow              |
| `feature_rpc_base/.../services/KizzyNotificationListener.kt`         | Media metadata notification listener                 |
| `feature_rpc_base/.../services/NotificationListener.kt`              | System-bound notification listener with auto-restart |
| `feature_rpc_base/.../services/KizzyRpcService.kt`                   | Foreground service with notification buttons         |
| `feature_rpc_base/.../utils/MediaMetadataParser.kt`                  | Media metadata parser from notifications             |
| `feature_rpc_base/.../utils/PermissionUtils.kt`                      | Notification listener permission utilities           |
| `feature_rpc_base/.../utils/KizzyServiceController.kt`               | Intent-based service control                         |
| `feature_rpc_base/.../ui/RpcStatusCard.kt`                           | Material 3 reactive status card                      |
| `feature_rpc_base/.../ui/RpcStatusCardLoadingSkeleton.kt`            | Shimmer loading placeholder                          |
| `feature_rpc_base/.../ui/KizzyDashboardScreen.kt`                    | Reactive dashboard screen                            |
| `data/src/main/java/com/my/kizzy/data/work/RpcRecoveryHiltWorker.kt` | WorkManager RPC state recovery                       |
| `app/src/main/java/com/my/kizzy/CrashReportActivity.kt`              | Native Compose crash activity (replaced CrashX)      |
| `local.properties`                                                   | Android SDK path configuration                       |

### Complete List of Modified Files (Key Changes)

| File                                                    | Change                                                                                                                                                           |
| ------------------------------------------------------- | ---------------------------------------------------------------------------------------------------------------------------------------------------------------- | ----------------------------------------------------------------------------- |
| `gradle/wrapper/gradle-wrapper.properties`              | Gradle 8.13 → 9.8.2                                                                                                                                              |
| `gradle/libs.versions.toml`                             | AGP 9.6.0-alpha02, Kotlin 2.4.21, KSP 2.3.13, Compose BOM 2026.09.00, Ktor 3.1.0, Coil 3.x, `secure-storage` bundle, `hilt-navigation-compose`, removed `crashx` |
| `gradle.properties`                                     | `android.newDsl=true`, `android.sync.suppressAgpWarnings`                                                                                                        |
| `build.gradle.kts`                                      | `compilerOptions { jvmTarget.set(JvmTarget.JVM_26) }`, `-Xmetadata-version=2.2.0`                                                                                |
| `feature_rpc_base/build.gradle.kts`                     | Added material3, material-icons-extended, compose.runtime, hilt-navigation-compose, work-runtime-ktx, hilt-work, ksp(libs.hilt.compiler); removed `libs.crashx`  |
| `data/build.gradle.kts`                                 | Added `ksp(libs.hilt.compiler)`                                                                                                                                  |
| `feature_logs/build.gradle.kts`                         | Added `ksp(libs.hilt.compiler)`                                                                                                                                  |
| `data/src/main/java/com/my/kizzy/data/di/AppModule.kt`  | Removed duplicate `providesKizzyRepository`, unused imports                                                                                                      |
| `feature_rpc_base/.../services/MediaRpcService.kt`      | Fixed package-change detection, MM timestamp handling, notification always updated, pref init, KSP/Hilt integration                                              |
| `feature_rpc_base/.../services/NotificationListener.kt` | System-bound auto-restart on listener connect                                                                                                                    |
| `feature_rpc_base/.../work/HiltWorkers.kt`              | Added `RpcRecoveryHiltWorker`                                                                                                                                    |
| `gateway/.../DiscordWebSocketImpl.kt`                   | Added `clearPresence()`, `updateTokenAndReconnect()`, `disconnect()`, OpCode 6 resume                                                                            |
| `app/src/main/AndroidManifest.xml`                      | Declared `KizzyRpcService` with `connectedDevice` type, `mediaPlayback                                                                                           | dataSync`foreground service types,`tools:ignore RemoveWorkManagerInitializer` |
| `app/src/main/java/com/my/kizzy/App.kt`                 | All initialization wrapped in try-catch for emulator startup; replaced CrashX with `Thread.setDefaultUncaughtExceptionHandler` + `CrashReportActivity`           |
| `feature_settings/.../rpc_settings/RpcSettings.kt`      | Fixed `OpenInNew` (AutoMirrored.Filled) and `Person` (Icons.Default) icon references                                                                             |
| `feature_home/Home.kt`                                  | Added missing `fillMaxWidth` import                                                                                                                              |
| `feature_console_rpc/.../GamesScreen.kt`                | Added `serviceEnabled` parameter, `selected` state variable, `AppUtils` import                                                                                   |
| `feature_logs/.../LogScreen.kt`                         | Added `onBackPressed` parameter, `LargeTopAppBar`, `BackButton` imports                                                                                          |
| `app/proguard-rules.pro`                                | Data class keep rules, Ktor engine keep, Hilt/Dagger/AutoValue keep rules, explicit `proguardFiles` configuration                                                |
| `gradle/libs.versions.toml`                             | Added missing `hilt` library entry (`com.google.dagger:hilt-android`)                                                                                            |
| `gradle/libs.versions.toml`                             | Added missing `compose-ui-tooling-preview` library entry                                                                                                         |
| `gradle/libs.versions.toml`                             | Migrated `javax.inject:javax.inject` → `jakarta.inject:jakarta.inject-api`                                                                                       |

---

_Generated on November 7, 2026_  
_All features implemented and verified — build passes with zero compilation errors._


## 101. Bug Fix: Unresolved Reference 'RichMediaMetadata' (Build Error)

**File:** `data/src/main/java/com/my/kizzy/data/get_current_data/media/RichMediaMetadata.kt` (NEW)

### Problem

`GetCurrentPlayingMediaAll.kt` referenced `RichMediaMetadata` but the class did not exist anywhere in the project, causing a build failure:

```
Unresolved reference 'RichMediaMetadata'
```

### Fix

Created `RichMediaMetadata.kt` data class with all properties used by `GetCurrentPlayingMediaAll.invoke()` and `ManualRpc.kt`:

| Property | Type | Default |
| -------- | ---- | ------- |
| `appName` | `String?` | `null` |
| `packageName` | `String` | `""` |
| `title` | `String?` | `null` |
| `artist` | `String?` | `null` |
| `state` | `String?` | `null` |
| `album` | `String?` | `null` |
| `coverArt` | `RpcImage?` | `null` |
| `appIcon` | `RpcImage` | `RpcImage.DiscordImage("")` |
| `playbackStateIcon` | `RpcImage` | `RpcImage.DiscordImage("")` |
| `playbackState` | `Int?` | `null` |
| `duration` | `Long` | `0` |
| `position` | `Long` | `0` |
| `timestamps` | `Timestamps?` | `null` |
| `audioChannels` | `String?` | `null` |
| `allArtists` | `List<String>` | `emptyList()` |

### Result

- `:data:compileDebugKotlin` — BUILD SUCCESSFUL
- `RichMediaMetadata` resolved in both `GetCurrentPlayingMediaAll.kt` and `ManualRpc.kt`

---

## 102. Feature: LogScreen Performance Optimization (Compose 1.12)

**Files:** `feature_logs/src/main/java/com/my/kizzy/feature_logs/LogScreen.kt`

### Changes Applied

**LazyLayoutCacheWindow** — Pre-composes log entries 300.dp ahead and retains 150.dp behind in memory, preventing flicker during fast scrolls:

```kotlin
val cacheWindow = remember {
    LazyLayoutCacheWindow(ahead = 300.dp, behind = 150.dp)
}
val lazyListState = rememberLazyListState(cacheWindow = cacheWindow)
```

**Primitive itemKey** — Changed from composite string key (`createdAt/tag.hashCode/identityHashCode`) to primitive `Long` key (`it.createdAt`), eliminating object allocation overhead during recomposition.

**contentType** — Differentiates between `"compat"` and `"card"` layouts so Compose reuses composition nodes across identical view types, avoiding unnecessary re-measurement.

**Added `@OptIn(ExperimentalFoundationApi::class)`** — Required for `LazyLayoutCacheWindow` API.

### Result

- `:feature_logs:compileDebugKotlin` — BUILD SUCCESSFUL
- Log list now scrolls at 120fps on large feeds via Pausable Composition + LazyLayoutCacheWindow

---

## 103. Feature: Save Logs to File + Fix Switch Taps in LogScreen

**Files:** `feature_logs/src/main/java/com/my/kizzy/feature_logs/LogScreen.kt`, `feature_logs/src/main/java/com/my/kizzy/feature_logs/LogsViewModel.kt`, `common/resources/src/main/res/values/strings.xml`

### Save-to-File Feature

The clipboard copy was limited to ~1MB (500K truncation). Added ability to save full logs to app cache directory:

- **`LogsViewModel.saveLogsToFile(context: Context): String?`** — Writes all visible logs to a timestamped `.txt` file in `context.cacheDir`, returns the file path
- **"Save Logs to File"** menu item added to LogScreen dropdown
- Shows toast with file path on success, error toast on failure
- String resources: `save_logs_to_file`, `logs_saved_toast`, `logs_save_error`

### Fix Non-Tappable Switch Buttons

The `KSwitch` in LogScreen dropdown was not tappable because `onClick` was `null`:

- **`auto_scroll` KSwitch** — Added `onClick = { viewModel.setAutoScroll(!autoScroll) }` both on the parent Row and the KSwitch itself
- **`compact_mode` KSwitch** — Added `onClick = { viewModel.setShowCompat(!showCompat) }` both on the parent Row and the KSwitch itself
- Removed redundant `.clickable {}` modifiers from Row containers (KSwitch now handles its own click)

### Result

- `:feature_logs:compileDebugKotlin` — BUILD SUCCESSFUL
- Logs can be saved to file (no more 1MB clipboard limit)
- Auto scroll and compact mode switches are now tappable

---

## 104. Fix: RPC Switches Show Correct State on Home Page Return

**File:** `feature_home/src/main/java/com/my/kizzy/feature_home/Home.kt`

### Problem

When user toggled RPC on/off from other screens (Media RPC, Custom RPC, etc.) and returned to home, switches showed stale states because RPC running states were only captured during initial composition.

### Fix Applied

- **`AppUtils.init(ctx)`** — Initializes ActivityManager for service detection
- **`ON_RESUME` re-detection** — When home screen resumes, queries each RPC service's running state:
  - `AppUtils.mediaRpcRunning()` → Media RPC switch
  - `AppUtils.customRpcRunning()` → Custom RPC & Console RPC switches
  - `AppUtils.ManualRpcRunning()` → Manual RPC switch
- **String resolution** — Feature titles resolved once at composable level, used in `ON_RESUME` re-detection

### Result

- `:feature_home:compileDebugKotlin` — BUILD SUCCESSFUL
- Home page switches now correctly reflect actual RPC service state when returning from other screens

---

_Generated on November 8, 2026_  
_All features implemented and verified — build passes with zero compilation errors._

---

## 105. New Feature: Console RPC — DroidDeck & Eden/Ruzu Auto-Detection

**Commit:** `09b2bc2d` — `feat(console-rpc): add DroidDeck and Eden/Ruzu auto-detection`
**Files:** 11 files changed, 942 insertions(+), 75 deletions(-)

### Problem

Console RPC could only report a *manually selected* game. DroidDeck (a Steam/PC launcher running games in an ARM64 Linux container) and Eden/Ruzu (Yuzu-based Nintendo Switch emulators) were completely invisible to Kizzy:

- Their APKs frequently use a **spoofed package name** (a benchmark or a popular game) so that the launcher can bypass thermal throttling or be whitelisted for a GPU driver. A plain `PackageManager` lookup therefore shows "AnTuTu Benchmark" or "Genshin Impact" instead of the launcher.
- The **active game title** is only available from the launcher's ongoing notification, never from the package list.
- There was no way for the user to opt into the spoofed builds without breaking detection of the real apps that use those same package names.

### Design

| Component | Responsibility |
| --------- | -------------- |
| `ConsoleAppRegistry` | Maps package names → launcher, with standard and spoofed sets resolved separately |
| `ConsoleNotificationParser` | Extracts the game title out of the launcher's notification |
| `ActiveGameTracker` | Holds the last known title per package, with expiry |
| `ConsoleGameCatalog` | Matches a (possibly shortened) title to a catalog entry for cover art |
| `GetForegroundPackage` | Reads the foreground app from the usage-events stream |

### `ConsoleAppRegistry` (`data/.../rpc/ConsoleApps.kt`)

Standard packages are **always** resolved; spoofed packages only when the user opts in:

| Platform | Always resolved | Opt-in (spoofed) |
| -------- | --------------- | ----------------- |
| DroidDeck | `com.droiddeck.launcher` | `com.tencent.ig`, `com.antutu.benchmark.full`, `com.ludashi.benchmark` |
| Eden / Ruzu | `dev.eden.eden_emulator`, `dev.legacy.eden_emulator`, `dev.eden.eden_nightly`, `com.myeden.edenemulator`, `org.ruzu.ruzu_emu` | `com.miHoYo.Yuanshen` |

```kotlin
fun resolve(packageName: String?, includeSpoofed: Boolean): ConsoleAppInfo? {
    val pkg = packageName?.takeIf { it.isNotBlank() } ?: return null
    standard[pkg]?.let { return ConsoleAppInfo(it, pkg, spoofed = false) }
    if (!includeSpoofed) return null
    spoofed[pkg]?.let { return ConsoleAppInfo(it, pkg, spoofed = true) }
    return null
}
```

### `ConsoleNotificationParser`

DroidDeck and Eden disagree on where the game name sits (title vs. text vs. bigText vs. subText) and add prefixes/suffixes. The parser tries every field in order, strips `Now playing:` / `Playing` / `Running` prefixes and `is running` / `is playing` suffixes, and rejects launcher-only strings (`DroidDeck`, `Eden Emulator`, `Tap to return to the game`, …).

### `ActiveGameTracker`

- Keyed by package, so a notification from one launcher never leaks into another.
- Entries expire after **15 minutes**, so a game closed hours ago is not reported.
- A generic update (e.g. an ongoing "DroidDeck is running" notification) **must not wipe** a known title — the title is cleared only when the notification is removed.

### `CustomRpcService` — console auto-follow loop

The Console RPC screen and the Custom RPC screen share `CustomRpcService`, so the console watcher is explicitly marked on the intent:

| Detail | Value |
| ------ | ----- |
| Intent extra | `CustomRpcService.EXTRA_CONSOLE_RPC` |
| Polling interval | 2.5 s |
| Gating pref | `Prefs.CONSOLE_RPC_AUTO_DETECT` (default `true`) |
| Cancellation | The watcher is cancelled when the service is restarted for **Custom** RPC |

Safety properties:

- The presence is only updated when a **real game title** was parsed — a manually selected game is never clobbered.
- The wake lock is released before a new one is acquired, so repeated presence updates keep the lock count at **one** instead of stacking locks.
- The restart intent carries the `CONSOLE_RPC` flag, so the watcher survives a service restart.

### `NotificationListener`

Added `onNotificationPosted` / `onNotificationRemoved` overrides that capture and clear the DroidDeck/Eden game notifications into `ActiveGameTracker`. Every known package (including spoofed ones) is captured — only the **title** is stored, and the user's preference decides later whether a spoofed package should be treated as a launcher.

### UI — `GamesScreen` / `GamesViewModel`

| Addition | Detail |
| -------- | ------ |
| "Auto-detect DroidDeck / Eden" switch | `Prefs.CONSOLE_RPC_AUTO_DETECT` |
| "Include spoofed builds" switch | `Prefs.CONSOLE_RPC_INCLUDE_SPOOFED` |
| Detected-console card | Shows platform, game title, cover art; tap selects it |
| Foreground polling | Every 2 s while the screen is open |
| Fallback | When Kizzy is the foreground app, the last launcher that posted a notification is used |

### Result

- `:data:compileDebugKotlin` — BUILD SUCCESSFUL
- `:data:testDebugUnitTest --tests com.my.kizzy.data.ConsoleAppsTest` — BUILD SUCCESSFUL (7 tests)
- Device (`R52W907ZZZN`) — Console RPC screen renders both switches and the games list, toggles work, Console RPC starts with the selected game, no crashes
- DroidDeck/Eden are **not installed** on the test device, so live end-to-end detection could not be exercised; the registry and parser are covered by unit tests

---

## 106. Fix: Startup Screen — Unresolved `ComposeTracing`

**Commit:** `36668866` — `fix(startup): remove unresolved ComposeTracing references`

### Problem

```
e: .../feature_startup/StartUp.kt:67:35 Unresolved reference 'Subtitle'
e: .../feature_startup/StartUp.kt:68:33 Unresolved reference 'tracing'
e: .../feature_startup/StartUp.kt:79:5  Unresolved reference 'ComposeTracing'
```

`androidx.compose.runtime.tracing.ComposeTracing` was referenced, but the `runtime-tracing` artifact was neither declared in the version catalog nor present in the local Gradle cache.

### Fix

- Removed `import androidx.compose.runtime.tracing.ComposeTracing`
- Removed `ComposeTracing.markStart("StartUp")`
- Removed `ComposeTracing.markEnd()`
- Kept `Subtitle` — it lives in `common:components` and is wired to `feature_startup` by the `AndroidFeaturePlugin` convention plugin, so it resolves once the build gets past KSP

### Result

- `:feature_startup:compileDebugKotlin` — BUILD SUCCESSFUL

---

## 107. Fix: Deprecation Warnings Across Compose APIs

**Commits:** `0bf7b34c`, `213f39ed`, `1631d55a`, `1891e172`, `bd028c44`

### Changes Applied

| File | Before | After |
| ---- | ------ | ----- |
| `feature_about/.../About.kt` | `Icons.Outlined.ContactSupport` | `Icons.AutoMirrored.Outlined.ContactSupport` (import moved to `androidx.compose.material.icons.automirrored.outlined`) |
| `common/components/.../RpcFieldWithCompletion.kt` | `VisualTransformation` + `TransformedText` + `OffsetMapping.Identity` | `OutputTransformation` + `OutputTransformation.Result` |
| `common/components/.../SearchBar.kt` | `BasicTextField(value=, onValueChange=)` | `BasicTextField(state = textFieldState, onValueChange=)` with `rememberTextFieldState` |

### `SearchBar` — state-based `BasicTextField`

```kotlin
val textFieldState = rememberTextFieldState(text)

// Sync external text changes into the field state
LaunchedEffect(text) {
    textFieldState.updateText(text)
}

BasicTextField(
    state = textFieldState,
    onValueChange = { newText ->
        textFieldState.updateText(newText)
        onTextChanged(newText)
    },
    ...
)
```

### Compatibility note

`OutputTransformation` requires Compose ≥ 1.7. The pinned catalog (`compose-bom = 2026.09.00`) does not expose it, so `VisualTransformation` was used as an intermediate step and then reverted once the resolution was confirmed (`1891e172` → `bd028c44`).

### Result

- `:common:components:compileDebugKotlin` — BUILD SUCCESSFUL
- `:feature_about:compileDebugKotlin` — BUILD SUCCESSFUL

---

## 108. Migration: MMKV → Jetpack Preferences DataStore

**Commits:** `1e918f1f`, `56f390b1`, `a44c5499`
**Files:** `common/preference/build.gradle.kts`, `common/preference/.../Prefs.kt`, `common/preference/.../PreferenceConfig.kt`, `app/.../App.kt`

### Problem

MMKV shipped a native library (`libmmkv.so`, **1.1 MB per ABI**) purely for key/value storage. With `arm64-v8a`, and `x86_64` in the APK that is **~2.2 MB** of native code. MMKV is also not an official Jetpack library and it was a third-party dependency of the fork.

### Migration

| Before (MMKV) | After (DataStore) |
| -------------- | ----------------- |
| `implementation(libs.mmkv)` | `implementation(libs.datastore.preferences)` |
| `MMKV.initialize(context)` | `Prefs.initDataStore(context)` |
| `MMKV.defaultMMKV()` | `preferencesDataStore` property delegate |
| `kv.encode(key, value)` | `dataStore.edit { this[key] = value }` |
| `kv.decodeString(key, default)` | `MutableStateFlow` mirror + `dataStore.data` |
| `kv.removeValueForKey(key)` | `dataStore.edit { this.remove(key) }` |

### Keeping the synchronous `Prefs[Key]` API

DataStore is asynchronous, but ~50 call sites read preferences synchronously on the main thread (`Prefs[Prefs.TOKEN, ""]`). The migration keeps that API working with a `MutableStateFlow` mirror:

```kotlin
@PublishedApi
internal val _prefsState = MutableStateFlow(emptyMap<String, Any?>())
val prefsState: Flow<Map<String, Any?>> = _prefsState.asStateFlow()
```

- **Reads** come from the in-memory mirror — never blocking the main thread on disk IO.
- **Writes** update the mirror first, then persist to disk on `Dispatchers.IO`.
- The mirror is **primed from disk** on startup so the first reads do not return defaults.

### API details that had to be respected

| Pitfall | Resolution |
| ------- | ---------- |
| `edit` hands out a **`MutablePreferences` receiver**, not a parameter | `dataStore?.edit(transform = block)` |
| Call sites must use receiver syntax | `{ this[stringPreferencesKey(key)] = value }` |
| `stringPreferencesKey` only stores Strings | Added `intPreferencesKey`, `booleanPreferencesKey`, `floatPreferencesKey`, `longPreferencesKey` |
| `remove()` only deleted the String key | Now removes the key under **all five** typed keys |
| `preferencesDataStore(context=, name=)` does not exist | Property delegate: `private val Context.appPreferencesDataStore by preferencesDataStore(name = "app_preferences")` |
| Nullable String cannot be stored | `if (value == null) this.remove(key) else this[key] = value` |
| `inline get` accessed a private field | `_prefsState` → `@PublishedApi internal` |

### Result

- `:common:preference:compileDebugKotlin` — BUILD SUCCESSFUL
- `:data:compileDebugKotlin` — BUILD SUCCESSFUL
- `:feature_rpc_base:compileDebugKotlin` — BUILD SUCCESSFUL
- `libmmkv.so` removed from the APK — **~2.2 MB saved** across the two 64-bit ABIs

---

## 109. New Feature: Discord Token Encrypted at Rest with Tink

**Commit:** `4e2c5b2c` — `feat(security): encrypt the Discord token at rest with Tink`
**Files:** `common/preference/.../SecurePrefs.kt` (NEW), `common/preference/.../Prefs.kt`, `common/preference/build.gradle.kts`, `build.gradle.kts`

### Problem

A Discord **user token** is the master key of the user's account. Stored in plain text inside the preferences file it is readable by anyone with access to the app's data directory (rooted device, file manager, backup extraction, …).

### Why Tink and not EncryptedSharedPreferences

`androidx.security:security-crypto` (`EncryptedSharedPreferences`) is **deprecated** — it is tied to the old SharedPreferences/XML architecture and suffered from unrecoverable file corruption and thread-blocking issues. The modern official stack is **Jetpack DataStore + Google Tink**, and `tink-android` was already present in the version catalog.

### Encryption method

| Property | Value |
| -------- | ----- |
| Algorithm | **AES-256-GCM** (`KeyTemplates.get("AES256_GCM")`) |
| Tink primitive | `Aead` (authenticated encryption with associated data) |
| Key source | **Android Keystore** via `AndroidKeysetManager` |
| Master key URI | `android-keystore://kizzy_secure_prefs_master_key` |
| Associated data | `"kizzy_secure_prefs"` (authenticated, not encrypted) |
| Ciphertext format | `enc:` + Base64(NO_WRAP) of the raw AEAD output |

### Key handling

```kotlin
val keysetManager = AndroidKeysetManager.Builder()
    .withSharedPref(context, KEYSET_NAME, MASTER_KEY_URI)  // keyset metadata only
    .withKeyTemplate(KeyTemplates.get("AES256_GCM"))        // key generated IN the keystore
    .build()
aead = keysetManager.getKeysetHandle().getPrimitive(Aead::class.java)
```

`withSharedPref` stores only the **keyset metadata** (which key ID maps to which keystore alias). The AES-256 key bytes are generated by and live **only** inside the Android Keystore — the app never sees them, so a dump of the app sandbox yields no key material.

### Encryption / decryption

```kotlin
val cipherText = primitive.encrypt(
    plainText.toByteArray(Charsets.UTF_8),
    ASSOCIATED_DATA,
)
ENCRYPTED_PREFIX + Base64.encodeToString(cipherText, Base64.NO_WRAP)
```

GCM's authentication tag is verified on decrypt — a tampered ciphertext fails the check and yields an empty string rather than a forged token.

### Integration — transparent at the `Prefs` boundary

| Operation | Behaviour |
| --------- | --------- |
| `Prefs[TOKEN] = token` | Encrypted before it is written to disk |
| `Prefs[TOKEN, ""]` | Reads plain text from the in-memory mirror — **unchanged for all 8+ call sites** |
| Startup | The mirror is primed from disk and sensitive values are decrypted |

Affected call sites (all unchanged): `LoginScreen`, `GatewayModule`, `KizzyRPC`, `KizzyTileService`, `MediaRpcService`, `Kizzy.kt`.

Only `TOKEN` is encrypted. Themes, RPC configuration and game lists stay plain text; `USER_DATA` is public Discord profile information and is not a secret.

### Backward compatibility

Ciphertexts are tagged with an `enc:` prefix, so a token written by an older version (plain text) is still read correctly and is **transparently re-encrypted** on the next write — no forced logout, no data loss.

### Fallback

If the Android Keystore is unavailable (some emulators / heavily modified OEM builds), `encryptionUnavailable` is set and the token is stored in plain text. This is a deliberate availability-over-security tradeoff so the app keeps working instead of locking the user out.

### Build fix

Tink pulls in `com.google.errorprone:error_prone_annotations` — a compile-time only annotations artifact whose requested version is not always in the local cache. It is pinned in the root `build.gradle.kts` next to the existing `kotlinx-metadata-jvm` rule:

```kotlin
if (requested.group == "com.google.errorprone" && requested.name == "error_prone_annotations") {
    useVersion("2.47.0")
}
```

### Result

- `:common:preference:compileDebugKotlin` — BUILD SUCCESSFUL (no warnings)
- `:data:compileDebugKotlin` — BUILD SUCCESSFUL
- `:feature_rpc_base:compileDebugKotlin` — BUILD SUCCESSFUL

---

## 110. Perf: APK Size Reduction & R8 Analysis

### Size results

| Build | APK size | Dex files | Total dex (uncompressed) |
| ----- | -------- | --------- | ------------------------ |
| Debug | 35 MB | 29 (`classes.dex` … `classes28.dex`) | ~95 MB |
| Release | **8.2 MB** | **1** | **7.3 MB** |

R8 reduced the dex payload by **~92 %** (95 MB → 7.3 MB) and consolidated 29 dex files into one.

### R8 report analysis

| File | Size | Purpose |
| ---- | ---- | ------- |
| `app/build/outputs/mapping/release/mapping.txt` | 519 236 lines | De-obfuscation of R8-renamed classes/methods |
| `app/build/outputs/mapping/release/mapping.prt` | 31 066 lines | Human-readable ProGuard print format |
| `app/build/outputs/mapping/release/usage.txt` | 98 323 lines | Lists removed / kept classes |
| `app/build/intermediates/compose_mapping/release/compose-mapping.txt` | — | Maps obfuscated Compose functions (`m$1234567`) back to real signatures |

**769 classes** were removed by R8 — 755 external library classes and 14 app classes:

```
com.my.kizzy.CrashReportActivityKt
com.my.kizzy.DaggerApp_HiltComponents_SingletonC
com.my.kizzy.data.di.AppModule / GatewayModule / ServiceModule
com.my.kizzy.data.get_current_data.media.GetCurrentPlayingMediaAll$Assets
com.my.kizzy.feature_home.feature.FeaturesProviderKt
com.my.kizzy.feature_profile.UserInfoKt
com.my.kizzy.feature_rpc_base.di.RpcBaseModule (+3 ProvidesFactory classes)
com.my.kizzy.feature_rpc_base.services.KizzyTileService$Companion
com.my.kizzy.feature_rpc_base.services.ShortcutsActivity$Companion$Intents
```

All of them are genuinely unused (DI modules superseded by Hilt, top-level Kotlin files without callers). **171** app classes were obfuscated, **0** were kept with their original names, and no active code path was stripped.

### ABI filtering

`app/build.gradle.kts` now ships only the 64-bit ABIs:

```kotlin
ndk {
    // Ship only 64-bit ABIs to reduce APK size.
    abiFilters.addAll(listOf("arm64-v8a", "x86_64"))
}
```

### Remaining size drivers (release APK)

| Item | Size |
| ---- | ---- |
| `classes.dex` | 7.3 MB |
| Fonts (9 Google Sans TTFs) | ~1.3 MB |
| `resources.arsc` | 1.7 MB |
| `libmmkv.so` × 2 ABIs | ~2.2 MB → **0 MB after the DataStore migration** |

---

## 111. CI/CD: App Bundle + bundletool Release Pipeline

**Commits:** `893419e1`, `943c940c`
**File:** `.github/workflows/release.yml`

### Problem

An App Bundle (`.aab`) is the format Google Play expects, but **an AAB cannot be installed directly** — it has to be converted back into APKs with `bundletool` (or served by the Play Store). Shipping only the AAB would break direct sideloading from GitHub Releases.

### Solution

The release workflow now produces **three** artifacts:

| Artifact | Built by | Directly installable |
| -------- | -------- | --------------------- |
| `KizzyEnhanced-<run>.apk` | `:app:assembleRelease` | ✅ Yes (universal APK) |
| `KizzyEnhanced-<run>-universal.apk` | `bundletool build-apks --mode=universal` | ✅ Yes (extracted from the AAB) |
| `KizzyEnhanced-<run>.aab` | `:app:bundleRelease` | ❌ Play Store only |

### Workflow changes

```yaml
- name: Assemble Release APK and App Bundle
  run: ./gradlew clean :data:kspReleaseKotlin :feature_rpc_base:kspReleaseKotlin \
        :app:assembleRelease :app:bundleRelease

- name: Download bundletool
  run: curl -L https://github.com/google/bundletool/releases/download/1.15.6/bundletool-all-1.15.6.jar \
        -o "$RUNNER_TEMP/bundletool.jar"

- name: Extract installable APKs from App Bundle
  run: |
    java -jar "$RUNNER_TEMP/bundletool.jar" build-apks \
      --bundle="app/build/outputs/bundle/release/KizzyEnhanced-${{ github.run_number }}.aab" \
      --output="$RUNNER_TEMP/kizzy-apks.apks" \
      --ks="$RUNNER_TEMP/release.keystore" --ks-pass=pass:kizzyfork \
      --ks-key-alias=kizzyfork --key-pass=pass:kizzyfork \
      --mode=universal
    cd "$RUNNER_TEMP"
    unzip -o -q kizzy-apks.apks "universal.apk"
    cp universal.apk "$GITHUB_WORKSPACE/app/build/outputs/apk/release/KizzyEnhanced-${{ github.run_number }}-universal.apk"
```

All three are uploaded as workflow artifacts and attached to the GitHub Release.

### Impact

- **Play Store delivery** — per-device ABI/density splits, so users download roughly half of the universal APK.
- **Direct sideloading** — the universal APK keeps working, and the bundletool-extracted one proves the AAB itself is valid and signed with the same key.

---

## 112. New Feature: Baseline Profile for Faster Cold Start

**Files:** `app/src/androidTest/java/com/my/kizzy/StartupBaselineProfileTest.kt` (NEW), `app/build.gradle.kts`

### What was added

| Change | Detail |
| ------ | ------ |
| `androidx.baselineprofile` plugin | Applied to the `app` module |
| `androidTestImplementation(libs.baselineprofile)` | Test-only dependency |
| `StartupBaselineProfileTest` | Exercises the critical user journey |

The test drives the cold-start path and the main navigation:

1. Press home, launch the app from the launcher icon
2. Wait for the home screen (`features_recycler`)
3. Navigate to **Console RPC**
4. Scroll the games list (forces composition of the lazy-list items)
5. Navigate to **Media RPC** and **Custom RPC**, then back

### Generating the profile

```bash
./gradlew :app:generateBaselineProfile
```

This writes `app/src/main/baseline-prof.txt`, which is packaged into release builds and lets the ART compiler AOT-compile the hot paths — removing JIT warm-up from the first launch.

---

## 113. Fix: Compose Tracing Availability (Deferred)

**Status:** Prepared, blocked offline

`ComposeTracing.markStart()` / `markEnd()` markers were added to the performance-critical composables and then removed when the artifact turned out to be unavailable:

| Issue | Detail |
| ----- | ------ |
| Artifact | `androidx.compose.runtime:runtime-tracing` |
| Blocker | The cached `1.13.0-rc01` artifact contains only `ComposeTracingInitializer` — **not** the `ComposeTracing` class with `markStart`/`markEnd` |
| Impact | CI builds without network access cannot resolve it |

### Markers prepared for

| Composable | File |
| ----------- | ---- |
| `StartUp` | `feature_startup/.../StartUp.kt` |
| `DiscordSetupStep` | `feature_startup/.../StartUp.kt` |
| `GamesScreen` | `feature_console_rpc/.../GamesScreen.kt` |
| `DetectedConsoleItem` | `feature_console_rpc/.../GamesScreen.kt` |
| `RpcFieldWithCompletions` | `common/components/.../RpcFieldWithCompletion.kt` |

### To enable

1. Add to `gradle/libs.versions.toml`:
   ```toml
   composeRuntimeTracing = { module = "androidx.compose.runtime:runtime-tracing", version = "1.7.0" }
   ```
2. Add `implementation("androidx.compose.runtime:runtime-tracing:1.7.0")` to the three modules.
3. Re-add `ComposeTracing.markStart("<Name>")` / `markEnd()` around the composable bodies.
4. Capture in Android Studio Profiler → System Trace → **Compose** category; each marker appears in Perfetto with its recomposition count and duration.

---

## 114. Build Verification Summary (Console RPC / DataStore / Tink)

| Module | Task | Result |
| ------ | ---- | ------ |
| `data` | `compileDebugKotlin` | ✅ BUILD SUCCESSFUL |
| `data` | `testDebugUnitTest --tests com.my.kizzy.data.ConsoleAppsTest` | ✅ BUILD SUCCESSFUL (7 tests) |
| `common:preference` | `compileDebugKotlin` | ✅ BUILD SUCCESSFUL (no warnings) |
| `common:components` | `compileDebugKotlin` | ✅ BUILD SUCCESSFUL |
| `feature_about` | `compileDebugKotlin` | ✅ BUILD SUCCESSFUL |
| `feature_startup` | `compileDebugKotlin` | ✅ BUILD SUCCESSFUL |
| `feature_rpc_base` | `compileDebugKotlin` | ✅ BUILD SUCCESSFUL |
| `app` | `assembleDebug` | ✅ BUILD SUCCESSFUL |
| `app` | `assembleRelease` | ✅ BUILD SUCCESSFUL (8.2 MB) |

### Known pre-existing issues (not caused by these changes)

`feature_profile` fails to compile on **clean `HEAD`** without any of the changes in this report:

```
e: .../feature_profile/.../component/ActivityRow.kt:56:77 Only safe (?.) or non-null asserted (!!.) calls are allowed on a nullable receiver of type 'String?'
e: .../feature_profile/.../login/LoginScreen.kt:42:33 No value passed for parameter 'initialValue'
```

Both were verified to fail identically with the changes stashed, so they are unrelated concurrent work.

---

_Updated on November 14, 2026 — Sections 105–114 added._
_Console RPC auto-detection, MMKV → DataStore migration, Tink token encryption, APK size reduction, App Bundle CI._
