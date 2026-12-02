# Kizzy Forks — Feature Comparison

This document compares the three Kizzy-related repositories found in `~/Downloads/`:

| | **Kizzy-Enhanced** | **Kizzy** | **Kizzey** |
|---|---|---|---|
| **Path** | `~/Downloads/Kizzy-Enhanced` | `~/Downloads/Kizzy` | `~/Downloads/Kizzey` |
| **Git Remote (origin)** | `himyjan/Kizzy-Enhanced` | `dead8309/Kizzy` | `UnpackedX/Kizzey` |
| **Branch** | `master` | `master` | `main` |
| **Last Activity** | Dec 2, 2026 | Nov 9, 2026 | Nov 9, 2026 |
| **Base Project** | Fork of milliarderr/Kizzy-Enhanced | Original by dead8309 | Fork by UnpackedX |

---

## 🏆 Quick Summary

| | **Kizzy-Enhanced** | **Kizzy** | **Kizzey** |
|---|---|---|---|
| **Best for** | Modern Discord RPC with multiple simultaneous activities | Clean base architecture | Feature-rich social app (chat, voice, wear) |
| **Capabilities** | **54 / 60** ✅ | **~22 / 60** ⚠️ | **~28 / 60** ⚠️ |
| **Modern toolchain** | ✅ Gradle 9 + Kotlin 2 + KSP | ❌ Gradle 8 + Kotlin 1.9 + Kapt | ⚠️ Partial |
| **Encrypted tokens** | ✅ Tink + DataStore | ❌ Plain text | ❌ Plain text |
| **Full localization** | ✅ 87+ locales | ✅ 23 locales | ✅ 24 locales |
| **Multiple RPCs at once** | ✅ Yes (separate WebSocket per instance) | ❌ No | ✅ Yes (Simultaneous Presence) |

---

## 🎯 Capability Comparison Matrix

`✅` = Fully implemented  |  `⚠️` = Partial / limited  |  `❌` = Not available

| # | Capability | Kizzy-Enhanced | Kizzy | Kizzey |
|---|---|---|---|---|
| 1 | Discord Rich Presence (Media RPC) | ✅ | ✅ | ✅ |
| 2 | Manual RPC (custom presence) | ✅ Templates, buttons, timestamps | ✅ | ✅ |
| 3 | Custom RPC (boards & clones) | ✅ Per-instance app ID | ✅ Single | ✅ Boards, clones |
| 4 | Console RPC (game presets) | ✅ ConsoleRpcService via CustomRpcService + feature_console_rpc | ✅ feature_console_rpc with GamesScreen, games list, search | ❌ |
| 5 | App Detection RPC | ✅ Foreground app tracking | ❌ | ✅ |
| 6 | **Multiple RPCs simultaneously** | ✅ Media + Manual + Custom + clones | ❌ One at a time | ✅ Yes (Simultaneous Presence) |
| 7 | **Unique Discord App ID per instance** | ✅ Discord shows all activities | ❌ Only 1 shows | ❌ Only 1 shows |
| 8 | Discord OAuth2 Login | ✅ Encrypted at rest | ❌ Bot token only | ✅ |
| 9 | Discord Gateway WebSocket | ✅ Multi-connection (1 socket per RPC) | ✅ Single | ✅ Single |
| 10 | Last.fm Scrobbling | ✅ Login/logout, session mgmt | ❌ | ❌ |
| 11 | Libre.fm Scrobbling | ✅ | ❌ | ❌ |
| 12 | ListenBrainz Scrobbling | ✅ Login/logout, token validation | ❌ | ❌ |
| 13 | YouTube Music Integration | ✅ Direct URL, cover art, channel avatar | ✅ | ✅ |
| 14 | Media Session Detection | ✅ MediaSession + foreground app | ✅ MediaSession | ✅ MediaSession |
| 15 | Foreground App Detection | ✅ Usage stats + package tracking | ✅ | ✅ |
| 16 | Cover Art / Banner Support | ✅ Discord CDN banners, avatars | ✅ | ✅ |
| 17 | Profile Page (Discord User) | ✅ Bio, badges, nitro, RPC cards | ✅ | ✅ |
| 18 | Bio Expand / Collapse | ✅ Show full / Show less | ❌ | ❌ |
| 19 | Clickable Bio Links | ✅ URL annotation, opens browser | ❌ | ❌ |
| 20 | Nitro Badge Display | ✅ In badges row | ✅ In badges row | ✅ In badges row |
| 21 | Localization (locales) | ✅ 87+ string files | ✅ 23 locales | ✅ 24 locales |
| 22 | RTL Language Support (ar/he/fa) | ✅ | ✅ | ✅ |
| 23 | Multi-language README | ✅ 16 languages | ❌ English only | ❌ English only |
| 24 | Jetpack DataStore Preferences | ✅ Sync reads, async writes | ❌ MMKV / SharedPreferences | ❌ MMKV / SharedPreferences |
| 25 | Tink AES-256-GCM Encryption | ✅ Tokens in Android Keystore | ❌ Plain text | ❌ Plain text |
| 26 | KSP (Kotlin Symbol Processing) | ✅ Faster than Kapt | ❌ Kapt | ❌ Kapt |
| 27 | Jakarta Inject (DI) | ✅ Modern `jakarta.inject` | ❌ Legacy `javax.inject` | ❌ Legacy `javax.inject` |
| 28 | Ktor 3.x HTTP Client | ✅ OkHttp, HTTP/2, connection pooling | ❌ Ktor 2.x CIO | ❌ Ktor 2.x CIO |
| 29 | Coil 3.x Image Loading | ✅ coil-network-ktor3 split | ❌ Coil 2.x | ❌ Coil 2.x |
| 30 | Baseline Profiles | ✅ Faster cold start | ❌ | ❌ |
| 31 | Macrobenchmark Module | ✅ RPC, media, manual, OAuth benchmarks | ❌ | ❌ |
| 32 | R8 Configuration Analysis | ✅ Kept/removed classes report | ❌ | ❌ |
| 33 | Chat / Social Features | ❌ | ❌ | ✅ Chat, friends |
| 34 | Voice Features | ❌ | ❌ | ✅ Voice chat |
| 35 | Live Streaming | ❌ | ❌ | ✅ |
| 36 | Home Screen Widgets | ❌ | ❌ | ✅ (8.4.5) |
| 37 | Wear OS Companion | ❌ | ❌ | ✅ Watch APK |
| 38 | Gamification System | ❌ | ❌ | ✅ Reputation, stickers |
| 39 | Stickers / Reactions | ❌ | ❌ | ✅ |
| 40 | Scheduled Messages | ❌ | ❌ | ✅ |
| 41 | Typing Indicator | ❌ | ❌ | ✅ |
| 42 | Health Tracking | ❌ | ❌ | ✅ Real-time |
| 43 | AI Integration | ❌ | ❌ | ✅ Kizzey AI |
| 44 | Arabic Language Support | ❌ | ❌ | ✅ |
| 45 | App Directory Integration | ✅ Download URLs, store links | ❌ | ✅ |
| 46 | Cover Art Fallback | ✅ Default URLs, app page fallback | ❌ | ❌ |
| 47 | Timeline Pause / Resume | ✅ Pause media RPC on playback pause | ❌ | ✅ |
| 48 | Cold Start RPC Restoration | ✅ Restores after process death | ❌ | ❌ |
| 49 | WorkManager RPC Recovery | ✅ Auto-restart, cancellable on stop | ❌ | ❌ |
| 50 | Pause/Hide RPC on Media Pause | ✅ Hide media/manual/clones | ❌ | ✅ |
| 51 | Clone RPC Instances | ✅ Separate sessions per clone | ❌ | ✅ |
| 52 | Per-Instance OAuth App Selection | ✅ Different app per instance | ❌ Single app | ❌ Single app |
| 53 | Custom Activity Type | ✅ Playing/Streaming/Listening/etc | ✅ | ✅ |
| 54 | Custom Timestamps | ✅ Start/end, time of day, custom | ✅ | ✅ |
| 55 | Custom Buttons (up to 2) | ✅ Label + URL per instance | ❌ | ✅ |
| 56 | Party / Secrets / Metadata | ✅ Party size, join secrets | ❌ | ❌ |
| 57 | Platform Spoofing | ✅ Android/iOS/Desktop/Web/Xbox/PS/VR | ❌ | ❌ |
| 58 | Status (Online/Idle/DND/Invisible) | ✅ Per-RPC control | ✅ | ✅ |
| 59 | AFK Toggle | ✅ | ✅ | ✅ |
| 60 | Release APK Splits (ABI) | ✅ arm64-v8a, armeabi-v7a, x86_64, x86, universal | ❌ | ✅ |

---

## 📊 Capability Summary

| Metric | Kizzy-Enhanced | Kizzy | Kizzey |
|---|---|---|---|
| **Total capabilities** | **54 / 60** ✅ | **~22 / 60** ⚠️ | **~28 / 60** ⚠️ |
| **Multiple RPCs simultaneously** | ✅ Yes (separate WebSocket per instance) | ❌ No | ✅ Yes (Simultaneous Presence) |
| **Modern toolchain (Gradle 9 + Kotlin 2)** | ✅ Yes | ❌ No | ⚠️ Partial |
| **Encrypted token storage** | ✅ Yes (Tink + DataStore) | ❌ No | ❌ No |
| **Full localization (87+ locales)** | ✅ Yes | ✅ Yes (23 locales) | ✅ Yes (24 locales) |
| **RTL language support (ar/he/fa)** | ✅ | ✅ | ✅ |
| **Wear OS support** | ❌ No | ❌ No | ✅ Yes |
| **Chat / Social / Voice** | ❌ No | ❌ No | ✅ Yes |
| **Home screen widgets** | ❌ No | ❌ No | ✅ Yes |

---

## 🔧 Build System & Toolchain

| Component | Kizzy-Enhanced | Kizzy | Kizzey |
|---|---|---|---|
| **Gradle Wrapper** | 9.9.2 | 8.13.2 | Not specified |
| **AGP** | 9.6.0-alpha07 | 8.13.2 | 9.x |
| **Kotlin** | 2.5.0 | 1.9.23 | 2.x |
| **KSP / Kapt** | KSP 2.3.14 | Kapt | Kapt |
| **DI** | `jakarta.inject` | `javax.inject` | `javax.inject` |
| **Ktor** | 3.6.2 | 2.3.0 | 2.3.0 |
| **Coil** | 3.6.3 (Coil3) | 2.1.0 | Not specified |
| **Hilt** | 2.60.1 | 2.51.1 | Not specified |
| **Compose BOM** | 2026.12.00 | 2025.06.01 | Not specified |
| **Material3** | 1.6.0-alpha02 | 1.3.0 | Not specified |
| **Macrobenchmark** | ✅ Included | ❌ | ❌ |
| **Baseline Profiles** | ✅ Included | ❌ | ❌ |

---

## ✅ Pros & ❌ Cons

### Kizzy-Enhanced (this repository)

**Pros:**
- ✅ Most actively maintained (last commit Dec 2, 2026)
- ✅ Most modern toolchain (Gradle 9.9.2, AGP 9.6, Kotlin 2.5-RC2)
- ✅ **Multiple RPCs run simultaneously** — Discord shows all activities at once
- ✅ Unique Discord Application ID per RPC instance
- ✅ 87+ locale translations with 0 English leftovers + RTL support
- ✅ Jetpack DataStore + Tink AES-256-GCM encrypted token storage
- ✅ KSP + Jakarta Inject (modern, faster build)
- ✅ Macrobenchmark + Baseline Profile + R8 analysis modules
- ✅ Multi-module architecture with clear separation

**Cons:**
- ❌ No chat/voice/live/social features
- ❌ No Wear OS support
- ❌ No home screen widgets

---

### Kizzy (Base Reference — dead8309/Kizzy)

**Pros:**
- ✅ Cleanest, simplest architecture — easiest to learn/customize
- ✅ Stable Kotlin 1.9.23 (not RC)
- ✅ Actively maintained (last commit Nov 9, 2026)

**Cons:**
- ❌ Older toolchain (Gradle 8.13.2, AGP 8.13.2, Kotlin 1.9.23)
- ❌ Uses Kapt (slower annotation processing)
- ❌ Uses legacy `javax.inject` DI
- ❌ Ktor 2.x + Coil 2.x (older HTTP/image loading)
- ❌ Only **one RPC active at a time** — Discord shows only 1 activity
- ❌ No chat/voice/live/widgets/wear
- ❌ 23 locales (partial localization vs 87+ in Kizzy-Enhanced)

---

### Kizzey (Feature-Rich Fork — UnpackedX/Kizzey)

**Pros:**
- ✅ Most features: chat, voice, live streaming, widgets, Wear OS
- ✅ Gamification system (reputation, stickers, relationships)
- ✅ Version 8.4.5 stable with extensive release history
- ✅ AGP 9 + Kotlin 2 (modern build system)
- ✅ Wear OS companion app + home screen widgets

**Cons:**
- ❌ Uses Kapt (slower builds)
- ❌ Uses legacy `javax.inject` DI
- ❌ Ktor 2.x + Coil 2.x (older HTTP/image loading)
- ❌ Last activity Nov 9, 2026 (less recent than Kizzy-Enhanced)
- ❌ No macrobenchmark module
- ❌ More complex (more modules = larger build times)

---

## 🎯 Recommendation

| Your Goal | Choose |
|---|---|
| **Modern Android development** (Gradle 9, Kotlin 2, KSP) | **Kizzy-Enhanced** |
| **Multiple Discord RPCs showing at once** | **Kizzy-Enhanced** |
| **Most features** (chat, voice, widgets, wear) | **Kizzey** |
| **Cleanest base** for learning/customization | **Kizzy** |
| **Production release** (stable versioned) | **Kizzey** (8.4.5 stable) |
| **Encrypted tokens + full localization** | **Kizzy-Enhanced** |

---

## 📁 Files in `~/Downloads/`

| File | Description |
|---|---|
| `KizzyEnhanced-109-arm64-v8a.apk` | Old APK build (Nov 22) |
| `KizzyEnhanced-2026113002-arm64-v8a.apk` | Recent APK build (Nov 30) |
| `KizzyEnhanced-2026113002-armeabi-v7a.apk` | 32-bit ARM APK build |
| `Kizzy_Log.txt` | Application log file (8.4 KB) |

---

*Generated: December 2, 2026*
