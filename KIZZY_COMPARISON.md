# Kizzy Forks Comparison

This document compares the three Kizzy-related repositories found in `~/Downloads/`:

| | **Kizzy-Enhanced** | **Kizzy** | **Kizzey** |
|---|---|---|---|
| **Path** | `/Users/user/Downloads/Kizzy-Enhanced` | `/Users/user/Downloads/Kizzy` | `/Users/user/Downloads/Kizzey` |
| **Git Remote (origin)** | `https://github.com/himyjan/Kizzy-Enhanced.git` | `https://github.com/dead8309/Kizzy.git` | `https://codeberg.org/UnpackedX/Kizzey.git` |
| **Additional Remote** | `upstream: https://github.com/milliarderr/Kizzy-Enhanced.git` | — | — |
| **Branch** | `master` | `master` | `main` |
| **Last Commit** | `3630a473` fix: profile page bio section header and nitro icon not showing | `de25f2a` chore(i18n): complete the Japanese translation (#524) | `9ebba99` chore(l10n): update Portuguese (Brazil) translation |
| **Base Project** | Fork of milliarderr/Kizzy-Enhanced (which forks dead8309/Kizzy) | Original Kizzy by dead8309 | Fork of Kizzy by UnpackedX |
| **Last Activity** | Dec 2, 2026 | Nov 9, 2026 | Nov 9, 2026 |

---

## Build System & Toolchain

| Component | Kizzy-Enhanced | Kizzy | Kizzey |
|---|---|---|---|
| **Gradle Wrapper** | 9.9.2 | 8.13.2 | Not specified (likely 8.x) |
| **AGP** | 9.6.0-alpha07 | 8.13.2 | 9.x |
| **Kotlin** | 2.5.0-RC2 | 1.9.23 | 2.x |
| **KSP / Kapt** | KSP 2.3.14 | Kapt | Kapt |
| **DI** | `jakarta.inject` | `javax.inject` | `javax.inject` |
| **Build Logic** | Custom convention plugins (`build-logic/`) | Custom convention plugins | Custom convention plugins |
| **Version Catalog** | Yes (`gradle/libs.versions.toml`) | Yes | Yes |
| **Compose BOM** | 2026.11.01 (alpha) | 2025.06.01 | Not specified |
| **Ktor** | 3.6.2 | 2.3.0 | 2.3.0 |
| **Coil** | 3.6.3 (Coil3) | 2.1.0 | Not specified |
| **Hilt** | 2.60.1 | 2.51.1 | Not specified |
| **Compose Multiplatform** | No | No | No |

### Build System Highlights

**Kizzy-Enhanced** — Most modern toolchain:
- Uses **KSP** (Kotlin Symbol Processing) instead of Kapt for faster annotation processing
- **Custom convention plugins** in `build-logic/` with version catalog update plugin
- **TYPESAFE_PROJECT_ACCESSORS** enabled
- Strict repository content filtering (`includeGroupByRegex`)
- **Baseline Profile** + **MacroBenchmark** modules included
- **Ktor 3.x** + **Coil 3.x** (with `coil-network-ktor3` split)
- Multi-module architecture with clear separation

**Kizzy** — Base reference:
- Uses **Kapt** (slower annotation processing)
- **Kotlin 1.9.23** (stable, older)
- **Ktor 2.3.0** + **Coil 2.x**
- Simpler build-logic setup

**Kizzey** — Feature-rich fork:
- **AGP 9** + **Kotlin 2** compilerOptions (typed DSL)
- Includes **Wear OS** module (`:wear`)
- **Gamification system** (see `gamification-design.md`)
- Version **8.4.5 stable** with extensive changelog

---

## Module Structure

### Common Modules (All Three)
| Module | Kizzy-Enhanced | Kizzy | Kizzey |
|---|---|---|---|
| `:app` | ✅ | ✅ | ✅ |
| `:gateway` | ✅ | ✅ | ✅ |
| `:color` | ✅ | ✅ | ✅ |
| `:common` (preference, resources, components, navigation) | ✅ | ✅ | ✅ |
| `:domain` | ✅ | ✅ | ✅ |
| `:data` | ✅ | ✅ | ✅ |
| `:theme` | ✅ | ✅ | ✅ |

### Feature Modules

| Feature | Kizzy-Enhanced | Kizzy | Kizzey |
|---|---|---|---|
| `feature_about` | ✅ | ✅ | ✅ |
| `feature_apps_rpc` | ✅ | ✅ | ✅ |
| `feature_crash_handler` | ✅ | ✅ | ✅ |
| `feature_custom_rpc` | ✅ | ✅ | ✅ |
| `feature_home` | ✅ | ✅ | ✅ |
| `feature_logs` | ✅ | ✅ | ✅ |
| `feature_media_rpc` | ✅ | ✅ | ✅ |
| `feature_console_rpc` | ✅ | ✅ | ✅ |
| `feature_custom_rpc` | ✅ | ✅ | ✅ |
| `feature_rpc_base` | ✅ | ✅ | ✅ |
| `feature_settings` | ✅ | ✅ | ✅ |
| `feature_startup` | ✅ | ✅ | ✅ |
| `feature_manual_rpc` | ✅ | ❌ (experimental_rpc) | ✅ |
| `feature_experimental_rpc` | ❌ | ✅ | ✅ |
| `feature_chat` | ❌ | ❌ | ✅ |
| `feature_voice` | ❌ | ❌ | ✅ |
| `feature_live` | ❌ | ❌ | ✅ |
| `feature_widgets` | ❌ | ❌ | ✅ |
| `:wear` (Wear OS) | ❌ | ❌ | ✅ |

### Unique to Kizzy-Enhanced
- `:macrobenchmark` — Performance benchmarking module

### Unique to Kizzey
- `:feature_chat` — Chat/social features
- `:feature_voice` — Voice features
- `:feature_live` — Live streaming features
- `:feature_widgets` — Home screen widgets (8.4.5)
- `:wear` — Wear OS companion app

---

## Key Differences

### 1. Kizzy-Enhanced (This Repository — Active Development)

**Pros:**
- ✅ Most actively maintained (last commit Dec 2, 2026)
- ✅ Most modern toolchain (Gradle 9.9.2, AGP 9.6, Kotlin 2.5-RC2)
- ✅ Multi-RPC simultaneous support (Media + Manual + Custom can run at once)
- ✅ Unique Discord Application ID per RPC instance (Discord shows multiple activities)
- ✅ 87 locale translations (fully localized)
- ✅ Jetpack DataStore + Tink AES-256-GCM encryption for tokens
- ✅ Multi-module with macrobenchmark for performance testing
- ✅ Profile page with bio, nitro badges, RPC configs display
- ✅ One-click download all APKs in release notes
- ✅ Hilt + Jakarta Inject (modern DI)

**Cons:**
- ❌ No chat/voice/live/social features
- ❌ No Wear OS support
- ❌ No widgets module

### 2. Kizzy (Base Reference — dead8309/Kizzy)

**Pros:**
- ✅ Original/base project — cleanest architecture
- ✅ Simpler dependency tree (no KSP, no macrobenchmark)
- ✅ Stable Kotlin 1.9.23
- ✅ Actively maintained (last commit Nov 9, 2026)
- ✅ Feature_experimental_rpc module

**Cons:**
- ❌ Older toolchain (Gradle 8.13.2, AGP 8.13.2, Kotlin 1.9.23)
- ❌ Uses Kapt (slower builds)
- ❌ Uses javax.inject (legacy DI)
- ❌ Ktor 2.x + Coil 2.x (older HTTP/image loading)
- ❌ Only one RPC active at a time (mutually exclusive)
- ❌ No chat/voice/live/widgets/wear
- ❌ Fewer locale completeness

### 3. Kizzey (Feature-Rich Fork — UnpackedX/Kizzey)

**Pros:**
- ✅ Most features (chat, voice, live, widgets, wear OS)
- ✅ Gamification system (reputation, stickers, relationships)
- ✅ Version 8.4.5 stable with extensive release history
- ✅ AGP 9 + Kotlin 2 (modern build system)
- ✅ Wear OS companion app
- ✅ Home screen widgets

**Cons:**
- ❌ Uses Kapt (slower builds)
- ❌ Uses javax.inject (legacy DI)
- ❌ Ktor 2.x + Coil 2.x (older HTTP/image loading)
- ❌ Last activity Nov 9, 2026 (less recent than Kizzy-Enhanced)
- ❌ No macrobenchmark module
- ❌ More complex (more modules = larger build times)

---

## Recommendation

| Use Case | Recommended Repository |
|---|---|
| **Modern Android development** (Gradle 9, Kotlin 2, KSP) | **Kizzy-Enhanced** |
| **Most features** (chat, voice, widgets, wear) | **Kizzey** |
| **Cleanest base architecture** for learning/customization | **Kizzy** |
| **Multi-RPC Discord presence** (multiple activities simultaneously) | **Kizzy-Enhanced** |
| **Production release** (stable versioned) | **Kizzey** (8.4.5 stable) |

---

## Files in `~/Downloads/`

| File | Description |
|---|---|
| `KizzyEnhanced-109-arm64-v8a.apk` | Old APK build (Nov 22) |
| `KizzyEnhanced-2026113002-arm64-v8a.apk` | Recent APK build (Nov 30) |
| `KizzyEnhanced-2026113002-armeabi-v7a.apk` | 32-bit ARM APK build |
| `Kizzy_Log.txt` | Application log file (8.4 KB) |

---

*Generated: December 2, 2026*
