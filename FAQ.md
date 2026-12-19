# Kizzy Enhanced — Complete FAQ, Features & Usage Guide

> **Notice:** Kizzy Enhanced is an open-source, enhanced fork of **Kizzy** (`dead8309/Kizzy`) under the GNU GPL 3.0 License. Because it connects directly to the Discord Gateway, use it at your own risk.

---

## Table of Contents
1. [Core Features](#1-core-features)
2. [How to Use (Setup & Workflows)](#2-how-to-use-setup--workflows)
3. [RPC Artwork, Click-Links & Overrides](#3-rpc-artwork-click-links--overrides)
4. [Security, Privacy & Network Transparency](#4-security-privacy--network-transparency)
5. [Installation & Troubleshooting FAQ](#5-installation--troubleshooting-faq)
6. [Bug Reports & Feature Requests](#6-bug-reports--feature-requests)

---

## 1. Core Features

### Media & App Presence
* **Current Playing Media Detection:** Automatically reads media metadata via Android's Notification Access and displays it as Discord Rich Presence.
* **App & Game Detection:** Uses Usage Access polling (faster 2-second interval) with an error-resilient detection loop so transient network issues no longer halt detection until manual restart.
* **Custom RPC:** Create, preview in-app, save, and load custom presence configurations with your own text, images, timestamps, and click links.
* **Console RPC Spoof & Platform Spoofer:** Spoof platform presence at the Gateway `IDENTIFY` level (Desktop, Web, Android, iOS, Xbox, PlayStation, VR) with live restart-free/auto-restart application.
* **Background Execution:** Continues running reliably even when the screen is off.

### Customization & Formatting
* **Custom Application ID:** Switch between the built-in app identity or your own Discord Application ID so your custom icon and app name appear in the activity card.
* **Template Placeholders (with autocomplete):**
  * `{{media_album}}`, `{{media_album_artist}}`, `{{media_duration}}`, `{{media_writer}}`, `{{media_composer}}`
  * `{{battery}}` (current battery percentage)
  * `{{playback}}` (playback state symbol, e.g., `▶` / `⏸`)
* **Timestamp Mode Selector:**
  * **Media / App (default):** Uses timestamps from the active track or app.
  * **Same as current time of day:** Shows the current clock time as elapsed (similar to Vencord's CustomRPC).
  * **Custom:** Enter raw Start / End timestamps in milliseconds.
* **Material You & Home Screen Redesign:** Full-width feature cards with direct on/off toggles for Media, Custom, and Experimental RPC, plus live preview and translations.

### Reliability & Gateway
* **Auto-Reconnect with Exponential Backoff:** Resumes sessions when possible and falls back to a fresh `IDENTIFY` after 3 failed attempts. Fatal close codes (`4004`, `4010–4014`) stop permanently to avoid loops.
* **60-Second Presence Cap:** Prevents infinite hang states during presence updates.
* **GIF, Gallery & External URL Support:** Display animated GIFs, local gallery images, or external web image URLs.

---

## 2. How to Use (Setup & Workflows)

### Initial Setup
1. **Install the APK** (or join the Google Play closed alpha via the Google Group using the same Google account as your Play Store).
   * Sideloaded package ID: `com.my.kizzy.enhanced` (can install alongside original Kizzy).
2. **Sign in to Discord** via the in-app login flow (tokens are encrypted at rest via AES-256-GCM / Android Keystore).
3. **Grant Required Permissions:**
   * **Notification Access:** Required to read currently playing media metadata.
   * **Usage Access:** Required to detect the currently active app/game.
   * **Storage / Media access:** Only needed if saving/loading custom configs or picking gallery images.
4. **Disable Battery Optimization** (recommended) so Android does not kill the background RPC service while the screen is off.

### Enabling Media RPC
1. Open the **Home** screen.
2. Toggle **Media RPC** on.
3. Play a track in a supported music/video player.
4. *(Optional)* Configure **1-of-3 Small Image** mode (App Icon, Playback State, or Channel Icon) and verify the **Preview** card.

### Creating a Custom RPC
1. Navigate to **Custom RPC**.
2. Fill in the **Name**, **Details**, **State**, and optional **Template Placeholders**.
3. Choose your **Timestamp Mode** (Media/App, Time of Day, or Custom ms).
4. Add **Large/Small Images** (gallery upload, `mp:` asset key, or direct `https://` URL) and separate **Click Links** (`https://` only).
5. Save the config and toggle **Custom RPC** on from the home screen.

### Using Platform Spoofer or Custom App ID
1. Open **Settings** (or the relevant RPC card).
2. Select your desired **Platform** (e.g., Desktop, PlayStation, Xbox, VR) — applies at `IDENTIFY` level.
3. Under **Application ID**, choose **Custom** and paste your Discord Developer Portal Application ID to display your own app name/icon.

---

## 3. RPC Artwork, Click-Links & Overrides

### Large Image & Direct Link Resolution
* **Manual Override (`overrideLargeImage` / `overrideLargeClickUrl`):** Takes top priority. If only the image is overridden without a click URL override, the click URL stays `null` rather than inheriting a stale link from the previous track.
* **Artwork Fallback Order:** Album cover → Playlist cover → Track/video thumbnail (`mp:attachments/...` or CDN asset).
* **Click-Link Fallback Order:** Direct track/video URL → Playlist URL → Album URL → `null`.

### Small Image Resolution (Mutually Exclusive 1-of-3)
1. **Manual Override (`overrideSmallImage` / `overrideRpcClickUrl`):** Always wins first.
2. **Active 1-of-3 Toggle:**
   * **Show App Icon:** Google Play icon CDN URL (or uploaded fallback) + download link (Play Store or GitHub Releases).
   * **Show Playback State:** Play / Pause icon (no click link unless overridden).
   * **Show Channel Icon:** Channel avatar + direct channel URL.
3. **All Toggles Off (no override):** Omits `small_image` and its click link completely.

### How can I use external image links in RPC?
* **Direct `https://` / `http://` URLs:** Paste a standard URL in manual override fields; the app keeps the readable `https://` link in the UI and normalizes it to Discord's `mp:` format when building the payload (e.g., `https://example.com/cover.jpg` → `mp:example.com/cover.jpg`).
* **Existing `mp:` keys:** `mp:attachments/...` and `mp:external/...` pass through unchanged.
* **Click URL separation:** Never put `mp:...` into `largeUrl`, `smallUrl`, or `stateUrl`. Only `https://` URLs should be used for click links.
* **Format defaults:** **PNG** is preferred for transparent logos/icons; **JPEG** is preferred for cover art; uploaded assets use `mp:attachments`.

### Why does my image stay blank even after IPC `ACK`?
* Discord's external image proxy may still be fetching/transcoding the URL.
* The host may block hotlinking, enforce WAF/geo rules, or use expiring signed query parameters.
* Test with a clean, unauthenticated CDN URL or fall back to an `mp:attachments` upload.

---

## 4. Security, Privacy & Network Transparency

### Is Kizzy Enhanced malware?
**No.** Kizzy Enhanced is open-source, contains no token stealers or hidden telemetry, and **never sends your Discord user token or OAuth2 token** to external image/CDN servers.

### Network IP & Host Breakdown
* **Cloudflare, Inc. (AS13335):** `104.21.64.137` — Edge node for `https://kizzy-api.cjjdxhdjd.workers.dev/image` (external image upload host, same base URL as Kizzy v6.2 by `dead8309`; see `gradle.properties` and `ExternalAssetResolverTest.kt`).
* **Google LLC (AS15169):** `172.217.x.x`, `173.194.x.x` — YouTube Music thumbnails, YouTube channel icons, and cover art (`googleusercontent.com`, `ggpht.com`).
* **GitHub, Inc. / Fastly CDN (AS54113):** `185.199.108.133`, `185.199.109.133` — Static assets, preset icons, and raw files (`githubusercontent.com`, `github.io`).
* **VirusTotal Relations:** [View full IP ownership breakdown](https://www.virustotal.com/gui/file/58240689b2dce34da38ef6228336e28f3e1b0e87aadf3442616a986e6ffc54f7/relations)

### Security Status (Source-Verified)
**Implemented:**
* AES-256-GCM encryption for sensitive login tokens at rest (`SecurePrefs.kt`)
* Android Keystore-backed keys (`SecurePrefs.kt`)
* Full DataStore file AEAD encryption (`Prefs.kt`)
* HTTPS-only (`network_security_config.xml` blocks cleartext traffic)
* OAuth2.1 PKCE + state validation + refresh rotation (`OAuthTokenProvider.kt`)
* Backup disabled + secrets excluded from backup/device-transfer
* R8 minify + shrink, strict release signing (`app/build.gradle.kts`)
* Token redaction in logs (`DiagnosticLogStore.kt`)
* Full secret wipe on logout (`UserViewModel.kt`)
* Single-flight OAuth2 + generation fencing (`OAuthSessionManager.kt`)
* SHA-256 APK verification (`ApkVerifier.kt`)
* Targeted package visibility (`AndroidManifest.xml`)
* Boundary memory zeroing (`SecretBytes.kt`, `SecurePrefs.decryptToSecretBytes()`, `OAuthSessionManager.useValidToken()`)

**Not Yet Implemented (Known Gaps):**
1. Local app lock (biometric/passkey to open Kizzy or view tokens)
2. Certificate pinning (commented out in `network_security_config.xml`)
3. `FLAG_SECURE` (no screenshot/screen recording block on token screens)
4. Strict hardware-Keystore-only enforcement (falls back if Keystore fails)
5. Root / emulator detection
6. Play Integrity API / app attestation
7. Auto-lock / inactivity timeout

*(Discord MFA/Passkey is handled directly by Discord's official login, not Kizzy. Realistic baseline: ~70% bank-level.)*

---

## 5. Installation & Troubleshooting FAQ

### What is a Package Parsing Error?
*"There was a problem parsing the package"* means Android's package installer could not read or validate the APK before installing.
* **Common causes:** Truncated/corrupted download, signing key mismatch (installing a different flavor over an existing build without uninstalling first), downgrade below installed `versionCode`, or broken browser/file-manager handoff.
* **Fixes:**
  1. Re-download the APK and verify its SHA-256 checksum.
  2. Uninstall any conflicting flavor (e.g., sideloaded vs. Google Play flavor) before reinstalling.
  3. Install using a session-capable installer such as **InstallerX Revived** (system mode) or **ZArchiver**.
  4. Ensure sufficient free storage and retry.

### What is Experimental RPC?
An opt-in mode for testing newer Rich Presence behaviors (media-session hooks, `RpcPacer` throttling/coalescing, override normalization, or 1-of-3 badge mappings) before they become defaults.
* **Keep OFF** for daily stability and Google Play closed-alpha use.
* **Turn ON** only when reproducing bugs or verifying new PRs/builds.

### Why is Notification Access locked (Restricted Settings) and the `⋮` menu missing?
Installing an APK directly from Chrome or Files by Google triggers Android's **Restricted Settings** lock. On some OEM skins (such as Motorola / Android 15+), the 3-dot menu (`⋮`) is hidden or **Allow restricted settings** is moved to the very bottom of App Info.

**3 Ways to Unlock:**
1. **Reinstall via InstallerX Revived or ZArchiver (Easiest — No Shizuku / No PC):** Uninstall Kizzy Enhanced, install [InstallerX Revived](https://github.com/wxxsfxyzm/InstallerX-Revived/releases) (system mode) or [ZArchiver](https://play.google.com/store/apps/details?id=ru.zdevs.zarchiver), and open the `.apk` through either app.
2. **App-Icon Shortcut (No Reinstall):** Go to **Settings > Notifications > Notification access**, tap **Kizzy Enhanced**, and press **OK** on the warning popup. Then long-press the app icon on your home screen → **`(i)` App info** → tap **`⋮`** (or scroll to the bottom on Android 15+) → **Allow restricted settings**.
3. **PC via ADB (Fallback):**
   ```bash
   adb shell cmd appops set com.himyjan.kizzy.github ACCESS_RESTRICTED_SETTINGS allow
   ```
   *(Force-close **Settings** from recent apps afterward.)*

### Why does Google Groups say "You don't have access" for Play closed alpha?
* Even with **Who can see group** and **Who can join group** set to **Anyone on the web**, visitors **must be signed into a Google account** to join the group and opt into Google Play closed testing.
* Google Groups does not generate a separate invite token; share the static group link:
  `https://groups.google.com/g/kizzy-enhanced-android-alpha-testers`
* Testers must use the **exact same Google account** for both the Google Group and the Google Play Store app.

### Why does RPC stop updating or disconnect after a few hours?
* Ensure **auto-reconnect** is active (check logs for fatal close codes `4004`, `4010–4014`).
* Exclude Kizzy Enhanced from OEM battery killers / aggressive background limits.
* Confirm **Usage Access** and **Notification Access** were not revoked by Android's unused-app hibernation.

---

## 6. Bug Reports & Feature Requests

### Where can I report a bug or request a feature?
Open an issue on the **Kizzy-Enhanced** GitHub repository under **Issues** (`himyjan/Kizzy-Enhanced`).

### Before Submitting an Issue, Include:
* **App details:** Version/tag, flavor (`debug`, `release`, or Google Play closed-alpha), Android version, and device/OEM skin.
* **Configuration:** Active media source, 1-of-3 small-image toggle, manual overrides, Experimental RPC state, and Discord client version.
* **Logs (redacted):** Relevant `DiagnosticLogStore` / IPC logs with **all tokens, cookies, and personal IDs removed**.
* **Visuals:** Screenshots comparing expected vs. actual Discord presence.

### Security Disclosures
Never post live OAuth2 tokens, Discord user tokens, or exploit PoCs in public GitHub issues.