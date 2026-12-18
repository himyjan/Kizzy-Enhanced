## ⋆꙳•❅‧₊⋆‧❆₊⋆𖠰𐂂𖣂𖢔𖠋𓍄𓇥𓋜𓐬ᴍᴇʀʀʏ ᴄʜʀɪsᴛᴍᴀs 
Wham! - Last Christmas(Pentatonix Acapella)  https://youtu.be/fjA3lsHAIqE 
Wham! - Last Christmas(Celine Wanyi Cover) https://youtu.be/nMr3ijQ_Cig
Pentatonix - We Wish You A Merry Christmas  Acapella  https://youtu.be/4bvMv0rKPoQ 
Pentatonix - Jingle Bells  Acapella  https://youtu.be/CE_tdk2RIMo 
Billie Eilish - Have Yourself A Merry Little Christmas  https://youtu.be/6wGcOo7TzcQ?t=23 
Laufey - Santa Claus Is Comin' To Town  https://youtu.be/cZbMjavyHxY 
Pentatonix - Deck The Halls  Acapella  https://youtu.be/UqItlHUSN-4 
Pentatonix - Christmas in the City  Acapella  https://youtu.be/43E-rTi01AY 
MayTree - All i want for Christmas is you  Acapella  https://youtube.com/shorts/_zl89Mb7MkM 

UMI - This Christmas  https://youtu.be/pF3aTWUjx94 

MC HotDog - MC來了  https://youtu.be/e4PLhkjnOOM?t=19 
宇多田ヒカル - Can't Wait 'Til Christmas  Hii cover  https://youtu.be/2KG9s8r9Pl8?t=3 
Nana Kazumi - Snowflakes  https://youtu.be/5atmPtHCLag?t=12 
魏如萱, 孫盛希 - White Christmas  https://youtu.be/LlD2RgcB10M?t=9 
Cynthia - Christmas time with u  https://streetvoice.com/cynthiiia/songs/840096/ 
JVKE, Forrest Frank - this is what christmas feels like  https://youtu.be/OqgamTTJ8jI?t=20 
Forrest Frank, JVKE - CHRISTMAS MORNING  https://youtu.be/8t2H2v1775U?t=13 
陳奕迅 - 聖誕結  彭偲禹 cover  https://youtu.be/lNzy-yKF_AE?t=5  
milet - Christmas Eve Xmas Version  https://youtu.be/7utAHvsq0t4?t=23
Ava Max - Christmas Wonderland  https://youtu.be/w_eCx9lydLc 
LISA - Christmas Came Early  https://youtu.be/DJ4v8fUcTvA 
죠지 - christmas song (with chan)  https://youtu.be/oih6H-AsKHc

---

Just to let you know Kizzy Enhanced 100% guarantee not a mailware. And I dont hack anyting. None user token/ OAuth2 token send to thoese IP server.

[Complete IP Ownership Breakdown](https://www.virustotal.com/gui/file/58240689b2dce34da38ef6228336e28f3e1b0e87aadf3442616a986e6ffc54f7/relations)

• Cloudflare, Inc. (AS13335) see [kizzy v6.2 source code](https://github.com/dead8309/Kizzy/blob/master/gradle.properties) BASE_URL="https://kizzy-api.cjjdxhdjd.workers.dev" see [Kizzy Enhanced sourced code](https://github.com/himyjan/Kizzy-Enhanced/blob/master/data/src/test/kotlin/com/himyjan/kizzy/data/rpc/ExternalAssetResolverTest.kt) https://kizzy-api.cjjdxhdjd.workers.dev/image 
create by Vaibhav Raj aka. dead8309
    • 104.21.64.137
    • Role in Kizzy v6.2 and Kizzy Enhanced: Anycast edge node (104.21.64.0/20) handling Cloudflare WAF/CDN traffic for Kizzy's external image upload host. same url as kizzy v6.2
• Google LLC (AS15169)
    • 172.217.112.4, 172.217.117.4, 172.217.118.4
    • 173.194.193.138, 173.194.193.95, 173.194.194.94, 173.194.206.106
    • Role in Kizzy Enhanced: YouTube Music thumbnails, YouTube channel icons, and cover art) are the most common reasons googleusercontent.com and ggpht.com show up alongside Google APIs.
• GitHub, Inc. / Fastly CDN (AS54113)
    • 185.199.108.133, 185.199.109.133
    • Role in Kizzy Enhanced: Fastly edge nodes serving static assets, preset icons, and raw files from GitHub (https://githubusercontent.com / github.io).
    
**Kizzy Enhanced — Security Status (source-verified)**

**:white_check_mark: Already implemented**
- 🔐AES-256-GCM encrypt all sensitive login tokens at rest (`SecurePrefs.kt`)
- Android Keystore-backed keys (`SecurePrefs.kt`)
- Full DataStore file AEAD encryption (`Prefs.kt`)
- HTTPS only — cleartext traffic blocked (`network_security_config.xml`)
- OAuth2.1 PKCE + state validation + refresh rotation (`OAuthTokenProvider.kt`, delegates to `DiscordOAuth2Auth`)
- Backup disabled + secrets excluded from backup/device-transfer
- R8 minify + shrink, strict release signing (`app/build.gradle.kts`)
- Token redaction in logs (`DiagnosticLogStore.kt`)
- Full secret wipe on logout (`UserViewModel.kt`)
- Single-flight OAuth2 + generation fencing (`OAuthSessionManager.kt`)
- SHA-256 APK verification (`ApkVerifier.kt`)
- Targeted package visibility (`AndroidManifest.xml`)
- Boundary memory zeroing (SecretBytes.kt, SecurePrefs.decryptToSecretBytes(), OAuthSessionManager.useValidToken()) — auto-zeroes transient ByteArray copies around IDENTIFY, REST Authorization, and external-asset/startup call sites (defense-in-depth; immutable String copies in Prefs/StateFlow/HTTP client internals cannot be wiped)

**:x: Missing**
**Critical**
1. Local app lock (biometric/passkey to open Kizzy or view tokens)
2. Certificate pinning (commented out in `network_security_config.xml`)
3. `FLAG_SECURE` (no screenshot/screen recording block on token screens)
4. Hardware keystore enforcement (falls back to plaintext if Keystore fails)
5. Root / emulator detection

**High**
6. Play Integrity API / app attestation
7. Auto-lock / inactivity timeout

**Discord MFA/Passkey** is handled by Discord’s official login, not Kizzy.

**Realistic score: ~70% bank-level.** Strong on encryption-at-rest, HTTPS, and OAuth2.1 PKCE; missing local runtime protections.

---

## Why is the 3-dot menu (`⋮`) missing?
* **System installer:** Installing the APK directly from Chrome or Files by Google triggers Android's Restricted Settings lock and hides the 3-dot menu.
* **Motorola / Android 15+ layout:** Opening App Info from the main Settings list often hides `⋮`, or moves **Allow restricted settings** to the **very bottom** of the page.

## How to Unlock Notification Access (3 Methods)

### 1. Reinstall via InstallerX Revived or ZArchiver (Easiest — No Shizuku+ / No PC)
* **Uninstall** Kizzy Enhanced.
* Install either [InstallerX Revived](https://github.com/wxxsfxyzm/InstallerX-Revived/releases) (open-source, use standard System mode) or [ZArchiver](https://play.google.com/store/apps/details?id=ru.zdevs.zarchiver) (Play Store).
* Open the Kizzy Enhanced `.apk` through either app—both use session-based installs and **only need the "Install unknown apps" permission** (no Shizuku or PC required), bypassing the Restricted Settings block automatically.

### 2. Motorola App-Icon Shortcut (Without Reinstalling)
* Go to **Settings > Notifications > Notification access**, tap **Kizzy Enhanced**, and tap **OK** on the warning popup (required to reveal the setting).
* Go to your home screen or app drawer, **long-press the Kizzy Enhanced icon**, and tap **`(i)` App info**.
* Tap the **3 dots (`⋮`)** in the top-right corner (or scroll **all the way to the bottom** on Android 15+) and select **Allow restricted settings**.

### 3. Unlock via PC with ADB (Fallback)
* Enable **USB Debugging**, connect your phone to your PC, and run:
  ```bash
  adb shell cmd appops set com.himyjan.kizzy.github ACCESS_RESTRICTED_SETTINGS allow
  ```
> [!NOTE]
> Always force-close the **Settings** app from your recent apps before trying again.

---

## 📋 Changelog

### ✨ Features
- **rpc**: multi-application OAuth2 — authenticate up to 3 Discord application IDs independently (slots 1, 2, 3) and open 3 parallel gateway WebSocket sessions simultaneously (each slot shows its own Rich Presence on Discord)
- **rpc_base**: Custom RPC Board — save, switch, and activate custom presence boards with per-board application ID, activity type, details/state, images, buttons, and timestamps; one board active at a time via priority-gated presence
- **settings**: Last.fm API key and secret are now optional editable fields (default to Kizzy's built-in values); user logs in with username + password only
- **settings**: Last.fm / Libre.fm logout button always visible in scrobbling settings popup (clears session key, username, password, and resets API key/secret to defaults)

### 🐛 Bug Fixes
- **rpc**: MultiRpcManager.createGroup() and customRpcSession() now pass `explicitAppId = null` so each built-in RPC instance gets its own unique Discord Application ID — Discord shows 3 separate activities (Media/Custom/Manual) instead of merging them into one, even with identical names/titles
- **rpc_base**: MultiRpcManager.session() recreates dead WebSocket sessions instead of returning stale closed ones — toggling an RPC switch off then on again reconnects properly
- **rpc_base**: clear Discord presence on RPC service destroy (Media/Custom/Manual/App Detection) so old presence no longer lingers on Discord
- **rpc_base**: CustomRpcBoardScreen refreshes board list state after create/edit/delete/toggle so UI reflects DataStore changes immediately
- **rpc_base**: CustomRpcBoardScreen move up/down buttons to reorder board items
- **rpc_base**: board toggle (on/off) restarts CustomRpcService so presence updates Discord immediately
- **profile**: OAuth2 login skips Discord gateway (OAuth2 tokens can't connect) and goes straight to REST /users/@me — logout button shows immediately after login
- **setup**: setup page recognizes DISCORD_OAUTH2_ACCESS_TOKEN (not just `Prefs.TOKEN`) for login state
- **workflow**: restore release note details deleted in chore simplify workflow (5bda9d7d)
- **workflow**: make release notes body self-contained and never empty (6000395b)
- **profile**: remove unnecessary safe call on non-null cfg (8e3c2d19)
- **rpc_base**: clean up compiler warnings
- **data**: use ACTIVITY_RESUMED instead of deprecated MOVE_TO_FOREGROUND (033b9be6)

### ⚡ Performance & Refactoring
_None_

### 📦 Other Changes
- **build**: Kotlin downgraded from pre-release 2.5.0-RC to stable 2.4.21
- **build**: removed jvmToolchain(27) from domain/gateway modules (JVM target mismatch fix)
- **ci**: GitHub Actions — actions/cache@v6, --max-workers=2, --no-daemon to fix Maven Central rate limiting
