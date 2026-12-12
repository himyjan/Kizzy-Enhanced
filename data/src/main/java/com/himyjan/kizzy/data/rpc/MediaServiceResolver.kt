/*
 *
 *  ******************************************************************
 *  *  * Copyright (C) 2022
 *  *  * MediaServiceResolver.kt is part of Kizzy
 *  *  *  and can not be copied and/or distributed without the express
 *  *  * permission of yzziK(Vaibhav)
 *  *  *****************************************************************
 *
 *
 */

package com.himyjan.kizzy.data.rpc

import java.net.URLEncoder
import java.nio.charset.StandardCharsets

/**
 * Resolves media services, search/download URLs, browser names, and RPC button labels
 * from Android package names and media activity metadata.
 */
object MediaServiceResolver {

    /**
     * High-level media category used to pick default button labels and fallback links.
     */
    enum class Kind {
        MUSIC,
        VIDEO,
        LIVE,
    }

    /**
     * Metadata descriptor for a recognized media player or streaming platform.
     */
    data class Service(
        val name: String,
        val kind: Kind,
        /** URL template containing a single `%s` placeholder for the encoded track title. */
        val mediaUrlTemplate: String?,
        /** URL template containing a single `%s` placeholder for the encoded artist name. */
        val artistUrlTemplate: String?,
    )

    private const val YOUTUBE_SEARCH = "https://www.youtube.com/results?search_query=%s"
    private const val YOUTUBE_ARTIST_SEARCH = "https://www.youtube.com/results?search_query=%s"
    private const val SPOTIFY_SEARCH = "https://open.spotify.com/search/%s"
    private const val APPLE_MUSIC_SEARCH = "https://music.apple.com/search?term=%s"
    private const val DEEZER_SEARCH = "https://www.deezer.com/search/%s"
    private const val SOUNDCLOUD_SEARCH = "https://soundcloud.com/search/%s"
    private const val STREETVOICE_SEARCH = "https://streetvoice.com/search?q=%s"
    private const val NETFLIX_SEARCH = "https://www.netflix.com/search?q=%s"
    private const val TWITCH_SEARCH = "https://www.twitch.tv/search?query=%s"
    private const val KICK_SEARCH = "https://kick.com/search?q=%s"
    private const val PANDORA_SEARCH = "https://www.pandora.com/search?q=%s"
    private const val TIDAL_SEARCH = "https://tidal.com/search?q=%s"
    private const val BANDCAMP_SEARCH = "https://bandcamp.com/search?q=%s"
    private const val QOBUZ_SEARCH = "https://www.qobuz.com/us-en/search?q=%s"
    private const val MIXCLOUD_SEARCH = "https://www.mixcloud.com/search/?q=%s"
    private const val JOOX_SEARCH = "https://www.joox.com/search?q=%s"
    private const val KUGOU_SEARCH = "https://www.kugou.com/search.html?keyword=%s"
    private const val QQ_SEARCH = "https://y.qq.com/n/ryqq/search?searchword=%s"
    private const val DOUYIN_SEARCH = "https://www.douyin.com/search/%s"
    private const val NETEASE_SEARCH = "https://music.163.com/#/search/m/?s=%s&type=1"
    private const val KUWO_SEARCH = "https://kuwo.cn/search/list?key=%s"
    private const val JIOSAAVN_SEARCH = "https://www.jiosaavn.com/search/%s"
    private const val GAANA_SEARCH = "https://gaana.com/search/%s"
    private const val WYNK_SEARCH = "https://wynk.in/music/search/%s"
    private const val BOOMPLAY_SEARCH = "https://www.boomplay.com/search/songs/%s"
    private const val AUDIOMACK_SEARCH = "https://www.audiomack.com/search?q=%s"
    private const val YANDEX_SEARCH = "https://music.yandex.ru/search?text=%s"
    private const val VK_SEARCH = "https://vk.com/audio?section=search&q=%s"
    private const val ANGHAMI_SEARCH = "https://anghami.com/search/%s"
    private const val AWA_SEARCH = "https://awa.fm/search?q=%s"
    private const val RECOCHOKU_SEARCH = "https://recochoku.jp/search?q=%s"
    private const val MELON_SEARCH = "https://www.melon.com/search/tab/index.htm?q=%s"
    private const val GENIE_SEARCH = "https://www.genie.co.kr/search/searchMain?kwd=%s"
    private const val BEATPORT_SEARCH = "https://www.beatport.com/search?q=%s"

    // Open-source and modded clients that stream YouTube/YouTube Music content without
    // necessarily carrying "youtube" in their Android package name.
    private val YOUTUBE_WRAPPER_SIGNATURES = listOf(
        // InnerTune / OuterTune / Metrolist ecosystem
        "metrolist", "archivetune", "natune", "intertune", "astertune", "metrofuse",
        "innertune", "outertune", "mist", "meld", "bitchord", "bitcord",
        "lastwave", "convx", "vivimusic", "dollbloom", "limusic",
        "sekaitune", "lunartune", "smusic", "simpletube",

        // ViMusic / RiMusic ecosystem & YT Music clients
        "kreate", "vitune", "simpmusic", "ymusic", "ymusicapp", "harmony", "harmonymusic",
        "gyawun", "musify", "namida", "bloomee", "vimusic", "spotube",

        // Morphe / AndDea / ReVanced clients
        "morphe", "anddea", "revanced",

        // Full YouTube video / extractor clients
        "newpipe", "pipepipe", "tubular", "libretube", "clipious", "skytube",
        "grayjay", "noutube", "freetube", "bravepipe",
    )

    private data class Entry(
        val signatures: List<String>,
        val service: Service,
    )

    // Ordered from most specific to broader matches so specialized packages (such as
    // YouTube Music or YMusic wrappers) are matched before generic package substrings.
    private val entries = listOf(
        Entry(listOf("youtube.music"), Service("YouTube Music", Kind.MUSIC, YOUTUBE_SEARCH, YOUTUBE_ARTIST_SEARCH)),
        Entry(listOf("kapp.youtube", "ymusicapp"), Service("YouTube Music", Kind.MUSIC, YOUTUBE_SEARCH, YOUTUBE_ARTIST_SEARCH)),
        Entry(YOUTUBE_WRAPPER_SIGNATURES, Service("YouTube Music", Kind.MUSIC, YOUTUBE_SEARCH, YOUTUBE_ARTIST_SEARCH)),
        Entry(listOf("youtube"), Service("YouTube", Kind.VIDEO, YOUTUBE_SEARCH, YOUTUBE_ARTIST_SEARCH)),
        Entry(listOf("spotify"), Service("Spotify", Kind.MUSIC, SPOTIFY_SEARCH, SPOTIFY_SEARCH)),
        Entry(listOf("apple.android.music", "itunes"), Service("Apple Music", Kind.MUSIC, APPLE_MUSIC_SEARCH, APPLE_MUSIC_SEARCH)),
        Entry(listOf("deezer"), Service("Deezer", Kind.MUSIC, DEEZER_SEARCH, DEEZER_SEARCH)),
        Entry(listOf("soundcloud"), Service("SoundCloud", Kind.MUSIC, SOUNDCLOUD_SEARCH, SOUNDCLOUD_SEARCH)),
        Entry(listOf("streetvoice"), Service("StreetVoice", Kind.MUSIC, STREETVOICE_SEARCH, STREETVOICE_SEARCH)),
        Entry(listOf("nicobox"), Service("Nicobox", Kind.MUSIC, null, null)),
        Entry(listOf("netflix"), Service("Netflix", Kind.VIDEO, NETFLIX_SEARCH, null)),
        Entry(listOf("twitch"), Service("Twitch", Kind.LIVE, TWITCH_SEARCH, TWITCH_SEARCH)),
        Entry(listOf("kick.mobile", "kick.android"), Service("Kick", Kind.LIVE, KICK_SEARCH, KICK_SEARCH)),
        Entry(listOf("pandora"), Service("Pandora", Kind.MUSIC, PANDORA_SEARCH, PANDORA_SEARCH)),
        Entry(listOf("tidal"), Service("Tidal", Kind.MUSIC, TIDAL_SEARCH, TIDAL_SEARCH)),
        Entry(listOf("joox"), Service("Joox", Kind.MUSIC, JOOX_SEARCH, JOOX_SEARCH)),
        Entry(listOf("kugou", "kugoumusic"), Service("Kugou Music", Kind.MUSIC, KUGOU_SEARCH, KUGOU_SEARCH)),
        Entry(listOf("qqmusic", "qq.com", "y.qq.com"), Service("QQ Music", Kind.MUSIC, QQ_SEARCH, QQ_SEARCH)),
        Entry(listOf("douyin", "snapvideo"), Service("Douyin Music", Kind.MUSIC, DOUYIN_SEARCH, DOUYIN_SEARCH)),
        Entry(listOf("163", "netease", "cloudmusic"), Service("NetEase Cloud Music", Kind.MUSIC, NETEASE_SEARCH, NETEASE_SEARCH)),
        Entry(listOf("kuwo"), Service("Kuwo Music", Kind.MUSIC, KUWO_SEARCH, KUWO_SEARCH)),
        Entry(listOf("jiosaavn"), Service("JioSaavn", Kind.MUSIC, JIOSAAVN_SEARCH, JIOSAAVN_SEARCH)),
        Entry(listOf("gaana"), Service("Gaana", Kind.MUSIC, GAANA_SEARCH, GAANA_SEARCH)),
        Entry(listOf("wynk"), Service("Wynk Music", Kind.MUSIC, WYNK_SEARCH, WYNK_SEARCH)),
        Entry(listOf("boomplay"), Service("Boomplay", Kind.MUSIC, BOOMPLAY_SEARCH, BOOMPLAY_SEARCH)),
        Entry(listOf("audiomack"), Service("Audiomack", Kind.MUSIC, AUDIOMACK_SEARCH, AUDIOMACK_SEARCH)),
        Entry(listOf("yandex"), Service("Yandex Music", Kind.MUSIC, YANDEX_SEARCH, YANDEX_SEARCH)),
        Entry(listOf("vk.com", "vkontakte"), Service("VK Music", Kind.MUSIC, VK_SEARCH, VK_SEARCH)),
        Entry(listOf("anghami"), Service("Anghami", Kind.MUSIC, ANGHAMI_SEARCH, ANGHAMI_SEARCH)),
        Entry(listOf("awa"), Service("AWA", Kind.MUSIC, AWA_SEARCH, AWA_SEARCH)),
        Entry(listOf("recochoku"), Service("Recochoku", Kind.MUSIC, RECOCHOKU_SEARCH, RECOCHOKU_SEARCH)),
        Entry(listOf("melon"), Service("Melon", Kind.MUSIC, MELON_SEARCH, MELON_SEARCH)),
        Entry(listOf("genie"), Service("Genie Music", Kind.MUSIC, GENIE_SEARCH, GENIE_SEARCH)),
        Entry(listOf("beatport"), Service("Beatport", Kind.MUSIC, BEATPORT_SEARCH, BEATPORT_SEARCH)),
        Entry(listOf("bandcamp"), Service("Bandcamp", Kind.MUSIC, BANDCAMP_SEARCH, BANDCAMP_SEARCH)),
        Entry(listOf("qobuz"), Service("Qobuz", Kind.MUSIC, QOBUZ_SEARCH, QOBUZ_SEARCH)),
        Entry(listOf("mixcloud"), Service("Mixcloud", Kind.MUSIC, MIXCLOUD_SEARCH, MIXCLOUD_SEARCH)),
        Entry(listOf("poweramp"), Service("Poweramp", Kind.MUSIC, null, null)),
        Entry(listOf("musicolet"), Service("Musicolet", Kind.MUSIC, null, null)),
        Entry(listOf("vimusic"), Service("ViMusic", Kind.MUSIC, null, null)),
    )

    /**
     * Returns the known [Service] descriptor for [packageName], or `null` when unrecognized.
     */
    fun service(packageName: String?): Service? {
        if (packageName.isNullOrBlank()) return null
        val pkg = packageName.lowercase()
        return entries.firstOrNull { entry -> entry.signatures.any { pkg.contains(it) } }?.service
    }

    /**
     * Returns `true` when [packageName] represents YouTube or a known YouTube wrapper client.
     */
    fun isYouTube(packageName: String?): Boolean {
        if (packageName.isNullOrBlank()) return false
        val pkg = packageName.lowercase()
        return pkg.contains("youtube") || YOUTUBE_WRAPPER_SIGNATURES.any { pkg.contains(it) }
    }

    /**
     * Returns `true` when [packageName] represents StreetVoice.
     */
    fun isStreetVoice(packageName: String?): Boolean {
        if (packageName.isNullOrBlank()) return false
        return packageName.lowercase().contains("streetvoice")
    }

    /**
     * Returns `true` when [packageName] represents SoundCloud.
     */
    fun isSoundCloud(packageName: String?): Boolean {
        if (packageName.isNullOrBlank()) return false
        return packageName.lowercase().contains("soundcloud")
    }

    /**
     * Returns `true` when [packageName] represents Spotify (official client, Spotube,
     * or any Spotify-based wrapper).
     */
    fun isSpotify(packageName: String?): Boolean {
        if (packageName.isNullOrBlank()) return false
        return packageName.lowercase().contains("spotify")
    }

    /**
     * Returns `true` when [packageName] or any metadata URL represents Apple Music.
     * Checks both the package name and metadata URLs (e.g. when playing Apple Music
     * through Edge browser, packageName is com.microsoft.emmx but sourceUrl contains
     * music.apple.com).
     */
    fun isAppleMusic(packageName: String?, sourceUrl: String?): Boolean {
        if (packageName?.lowercase()?.contains("apple") == true ||
            packageName?.lowercase()?.contains("music.apple") == true) return true
        if (sourceUrl?.contains("music.apple.com", ignoreCase = true) == true) return true
        return false
    }

    /**
     * Returns `true` when [packageName] or any metadata URL represents Deezer.
     */
    fun isDeezer(packageName: String?, sourceUrl: String?): Boolean {
        if (packageName?.lowercase()?.contains("deezer") == true) return true
        if (sourceUrl?.contains("deezer.com", ignoreCase = true) == true) return true
        return false
    }

    /**
     * Returns `true` when [packageName] or any metadata URL represents Tidal.
     */
    fun isTidal(packageName: String?, sourceUrl: String?): Boolean {
        if (packageName?.lowercase()?.contains("tidal") == true) return true
        if (sourceUrl?.contains("tidal.com", ignoreCase = true) == true) return true
        return false
    }

    /**
     * Returns `true` when [packageName] or any metadata URL represents Amazon Music.
     */
    fun isAmazonMusic(packageName: String?, sourceUrl: String?): Boolean {
        if (packageName?.lowercase()?.contains("amazon") == true ||
            packageName?.lowercase()?.contains("music.amazon") == true) return true
        if (sourceUrl?.contains("music.amazon.com", ignoreCase = true) == true) return true
        return false
    }

    /**
     * Returns `true` when [packageName] or any metadata URL represents Qobuz.
     */
    fun isQobuz(packageName: String?, sourceUrl: String?): Boolean {
        if (packageName?.lowercase()?.contains("qobuz") == true) return true
        if (sourceUrl?.contains("qobuz.com", ignoreCase = true) == true) return true
        return false
    }

    /**
     * Returns `true` when [packageName] or any metadata URL represents KKbox.
     */
    fun isKkbox(packageName: String?, sourceUrl: String?): Boolean {
        if (packageName?.lowercase()?.contains("kkbox") == true) return true
        if (sourceUrl?.contains("kkbox.com", ignoreCase = true) == true) return true
        return false
    }

    /**
     * Returns `true` when [packageName] or any metadata URL represents Line Music.
     */
    fun isLineMusic(packageName: String?, sourceUrl: String?): Boolean {
        if (packageName?.lowercase()?.contains("line") == true) return true
        if (sourceUrl?.contains("music.line.me", ignoreCase = true) == true) return true
        return false
    }

    /**
     * Returns `true` when [packageName] or any metadata URL represents Anghami.
     */
    fun isAnghami(packageName: String?, sourceUrl: String?): Boolean {
        if (packageName?.lowercase()?.contains("anghami") == true) return true
        if (sourceUrl?.contains("anghami.com", ignoreCase = true) == true) return true
        return false
    }

    /**
     * Returns `true` when [packageName] or any metadata URL represents Melon.
     */
    fun isMelon(packageName: String?, sourceUrl: String?): Boolean {
        if (packageName?.lowercase()?.contains("melon") == true) return true
        if (sourceUrl?.contains("melon.com", ignoreCase = true) == true) return true
        return false
    }

    /**
     * Returns `true` when [packageName] or any metadata URL represents Genie.
     */
    fun isGenie(packageName: String?, sourceUrl: String?): Boolean {
        if (packageName?.lowercase()?.contains("genie") == true) return true
        if (sourceUrl?.contains("genie.co.kr", ignoreCase = true) == true) return true
        return false
    }

    /**
     * Returns `true` when [packageName] or any metadata URL represents Flo.
     */
    fun isFlo(packageName: String?, sourceUrl: String?): Boolean {
        if (packageName?.lowercase()?.contains("flo") == true) return true
        if (sourceUrl?.contains("music-flo", ignoreCase = true) == true ||
            sourceUrl?.contains("flo-music.co.kr", ignoreCase = true) == true) return true
        return false
    }

    /**
     * Returns `true` when [packageName] or any metadata URL represents Bugs.
     */
    fun isBugs(packageName: String?, sourceUrl: String?): Boolean {
        if (packageName?.lowercase()?.contains("bugs") == true) return true
        if (sourceUrl?.contains("bugs.co.kr", ignoreCase = true) == true) return true
        return false
    }

    /**
     * Returns `true` when [packageName] or any metadata URL represents Vibe.
     */
    fun isVibe(packageName: String?, sourceUrl: String?): Boolean {
        if (packageName?.lowercase()?.contains("vibe") == true) return true
        if (sourceUrl?.contains("vibe.naver.com", ignoreCase = true) == true) return true
        return false
    }

    /**
     * Returns `true` when [packageName] or any metadata URL represents AWA.
     */
    fun isAwa(packageName: String?, sourceUrl: String?): Boolean {
        if (packageName?.lowercase()?.contains("awa") == true) return true
        if (sourceUrl?.contains("awa.fm", ignoreCase = true) == true) return true
        return false
    }

    /**
     * Returns `true` when [packageName] or any metadata URL represents Zing MP3.
     */
    fun isZingMp3(packageName: String?, sourceUrl: String?): Boolean {
        if (packageName?.lowercase()?.contains("zing") == true) return true
        if (sourceUrl?.contains("zingmp3.vn", ignoreCase = true) == true ||
            sourceUrl?.contains("zing.mp3", ignoreCase = true) == true) return true
        return false
    }

    /**
     * Returns `true` when [packageName] or any metadata URL represents Nhaccuatui.
     */
    fun isNhaccuatui(packageName: String?, sourceUrl: String?): Boolean {
        if (packageName?.lowercase()?.contains("nhaccuatui") == true) return true
        if (sourceUrl?.contains("nhaccuatui.com", ignoreCase = true) == true) return true
        return false
    }

    /**
     * Returns `true` when [packageName] or any metadata URL represents Langit Musik.
     */
    fun isLangitMusik(packageName: String?, sourceUrl: String?): Boolean {
        if (packageName?.lowercase()?.contains("langit") == true) return true
        if (sourceUrl?.contains("langitmusik", ignoreCase = true) == true) return true
        return false
    }

    /**
     * Returns `true` when [packageName] or any metadata URL represents Trebel.
     */
    fun isTrebel(packageName: String?, sourceUrl: String?): Boolean {
        if (packageName?.lowercase()?.contains("trebel") == true) return true
        if (sourceUrl?.contains("trebel", ignoreCase = true) == true) return true
        return false
    }

    /**
     * Returns `true` when [packageName] or any metadata URL represents JioSaavn.
     */
    fun isJioSaavn(packageName: String?, sourceUrl: String?): Boolean {
        if (packageName?.lowercase()?.contains("jiosaavn") == true ||
            packageName?.lowercase()?.contains("saavn") == true) return true
        if (sourceUrl?.contains("jiosaavn.com", ignoreCase = true) == true) return true
        return false
    }

    /**
     * Returns `true` when [packageName] or any metadata URL represents any supported
     * music streaming service with channel avatar support.
     */
    fun isMusicServiceWithAvatarSupport(packageName: String?, sourceUrl: String?): Boolean {
        return isSpotify(packageName) ||
            isAppleMusic(packageName, sourceUrl) ||
            isDeezer(packageName, sourceUrl) ||
            isTidal(packageName, sourceUrl) ||
            isAmazonMusic(packageName, sourceUrl) ||
            isQobuz(packageName, sourceUrl) ||
            isKkbox(packageName, sourceUrl) ||
            isLineMusic(packageName, sourceUrl) ||
            isAnghami(packageName, sourceUrl) ||
            isMelon(packageName, sourceUrl) ||
            isGenie(packageName, sourceUrl) ||
            isFlo(packageName, sourceUrl) ||
            isBugs(packageName, sourceUrl) ||
            isVibe(packageName, sourceUrl) ||
            isAwa(packageName, sourceUrl) ||
            isZingMp3(packageName, sourceUrl) ||
            isNhaccuatui(packageName, sourceUrl) ||
            isLangitMusik(packageName, sourceUrl) ||
            isTrebel(packageName, sourceUrl) ||
            isJioSaavn(packageName, sourceUrl)
    }

    /**
     * Returns `true` when [packageName] matches a third-party or modded YouTube wrapper client.
     */
    fun isYouTubeWrapper(packageName: String?): Boolean {
        if (packageName.isNullOrBlank()) return false
        val pkg = packageName.lowercase()
        return YOUTUBE_WRAPPER_SIGNATURES.any { pkg.contains(it) }
    }

    private val BROWSER_SIGNATURES = listOf(
        "chrome", "chromium", "cromite", "bromite", "vanadium",
        "microsoft.emmx", "edge",
        "firefox", "fennec", "fenix", "focus", "klar", "mozilla",
        "vivaldi", "brave", "opera", "kiwi",
        "duckduckgo", "ecosia", "qwant",
        "sbrowser", "samsung.android.internet",
        "android.browser", "miui.browser", "huawei.browser", "heytap.browser",
        "uc.browser", "ucmobile", "via.gp", "aloha", "ghostery",
        "org.chromium",
    )

    /**
     * Returns `true` when [packageName] matches a known mobile browser package.
     */
    fun isBrowser(packageName: String?): Boolean {
        if (packageName.isNullOrBlank()) return false
        val pkg = packageName.lowercase()
        return BROWSER_SIGNATURES.any { sig -> pkg.contains(sig) }
    }

    /**
     * Returns a display-friendly browser name for [packageName].
     */
    fun browserName(packageName: String?): String {
        if (packageName.isNullOrBlank()) return "Browser"
        val pkg = packageName.lowercase()
        return when {
            "vivaldi" in pkg -> "Vivaldi"
            "microsoft.emmx" in pkg || "edge" in pkg -> "Edge"
            "firefox" in pkg || "fennec" in pkg || "fenix" in pkg -> "Firefox"
            "brave" in pkg -> "Brave"
            "opera" in pkg -> "Opera"
            "duckduckgo" in pkg -> "DuckDuckGo"
            "sbrowser" in pkg -> "Samsung Internet"
            "kiwi" in pkg -> "Kiwi"
            "cromite" in pkg -> "Cromite"
            "bromite" in pkg -> "Bromite"
            "chromium" in pkg -> "Chromium"
            "chrome" in pkg -> "Chrome"
            else -> "Browser"
        }
    }

    private fun encode(value: String): String =
        URLEncoder.encode(value, StandardCharsets.UTF_8.name())

    /**
     * Builds a fallback track search URL for [packageName] and [title].
     */
    fun mediaSearchUrl(packageName: String?, title: String?): String? {
        val service = service(packageName) ?: return null
        val template = service.mediaUrlTemplate ?: return null
        if (title.isNullOrBlank()) return null
        return template.replace("%s", encode(title))
    }

    /**
     * Builds a fallback artist search URL for [packageName] and [artist].
     */
    fun artistUrl(packageName: String?, artist: String?): String? {
        val service = service(packageName) ?: return null
        val template = service.artistUrlTemplate ?: return null
        if (artist.isNullOrBlank()) return null
        return template.replace("%s", encode(artist))
    }

    /**
     * Builds a generic web search fallback URL for browser media sessions.
     */
    fun browserSearchUrl(title: String?): String? {
        if (title.isNullOrBlank()) return null
        return "https://www.google.com/search?q=" + encode(title)
    }

    /**
     * Returns the action button label for opening the current media item.
     */
    fun mediaButtonLabel(packageName: String?, activityType: Int = ActivityTypeResolver.DEFAULT_TYPE): String {
        val service = service(packageName)
        if (service != null) {
            return when (service.kind) {
                Kind.MUSIC -> "Listen on ${service.name}"
                Kind.VIDEO -> "Watch on ${service.name}"
                Kind.LIVE -> "Watch ${service.name}"
            }
        }
        return when (activityType) {
            ActivityTypeResolver.LISTENING -> "Listen to this track"
            ActivityTypeResolver.WATCHING -> "Watch this video"
            ActivityTypeResolver.STREAMING -> "Watch this stream"
            else -> "Open Media Link"
        }
    }

    /**
     * Returns the action button label for opening the artist or channel link.
     */
    fun artistButtonLabel(packageName: String?): String {
        val service = service(packageName)
        return if (service != null) "Artist on ${service.name}" else "Artist Channel"
    }

    /**
     * Returns a release or store download URL for [packageName], or `null` if blank.
     */
    fun appDownloadUrl(packageName: String?): String? {
        if (packageName.isNullOrBlank()) return null
        val pkg = packageName.lowercase()

        val gitHubRelease = when {
            "morphe" in pkg -> "https://github.com/MorpheApp/morphe-patches"
            "anddea" in pkg -> "https://github.com/anddea/revanced-patches"
            "metrolist" in pkg -> "https://github.com/MetrolistGroup/Metrolist/releases"
            "innertubex" in pkg || "intertubex" in pkg ->
                "https://github.com/MetrolistGroup/InnertubeX/releases"
            "innertune" in pkg || "intertune" in pkg ->
                "https://github.com/z-huang/InnerTune/releases"
            "outertune" in pkg -> "https://github.com/OuterTune/OuterTune/releases"
            "vimusic" in pkg -> "https://github.com/vfsfitvnm/ViMusic/releases"
            "rimusic" in pkg -> "https://github.com/fast4x/RiMusic/releases"
            "simpmusic" in pkg -> "https://github.com/maxrave-dev/SimpMusic/releases"
            "vitune" in pkg -> "https://github.com/25huizengek1/ViTune/releases"
            "spotube" in pkg -> "https://github.com/KRTirtho/spotube/releases"
            "newpipe" in pkg -> "https://github.com/TeamNewPipe/NewPipe/releases"
            "pipepipe" in pkg -> "https://github.com/InfinityLoop1308/PipePipe/releases"
            "libretube" in pkg -> "https://github.com/libre-tube/LibreTube/releases"
            "skytube" in pkg -> "https://github.com/SkyTubeTeam/SkyTube/releases"
            "grayjay" in pkg -> "https://github.com/futo-org/grayjay-android/releases"
            "musify" in pkg -> "https://github.com/gokadzev/Musify/releases"
            "namida" in pkg -> "https://github.com/namidaco/namida/releases"
            "bloomee" in pkg -> "https://github.com/HemantKArya/BloomeeTunes/releases"

            // Community and local players
            "mpv" in pkg || "xyz.mpv" in pkg -> "https://github.com/mpv-android/mpv-android/releases"
            "retromusic" in pkg || "monkey" in pkg -> "https://github.com/RetroMusicPlayer/RetroMusicPlayer/releases"
            "brouken" in pkg -> "https://github.com/moneytoo/Player/releases"
            "auxio" in pkg || "oxycblt" in pkg -> "https://github.com/OxygenCobalt/Auxio/releases"
            "gramophone" in pkg || "akanework" in pkg -> "https://github.com/FoedusProgramme/Gramophone/releases"
            "nextplayer" in pkg || "anilbeesetti" in pkg -> "https://github.com/anilbeesetti/nextplayer/releases"

            else -> null
        }
        if (gitHubRelease != null) return gitHubRelease

        val closedSourceRelease = when {
            "foobar2000" in pkg -> "https://www.foobar2000.org/android"
            "videolan" in pkg || "vlc" in pkg || "org.videolan" in pkg ->
                "https://www.videolan.org/vlc/download-android.html"
            "poweramp" in pkg || "maxmpz" in pkg ->
                "https://forum.powerampapp.com/files/category/2-poweramp-v3-latest-releases"
            "musicolet" in pkg || "krosbits" in pkg ->
                "https://krosbits.in/musicolet/download"
            "aimp" in pkg -> "https://aimp.ru/?do=download&os=android"
            "mxtech" in pkg || "mxplayer" in pkg ->
                "https://mx.j2inter.com/download"
            "kodi" in pkg || "xbmc" in pkg -> "https://kodi.tv/download/android"
            else -> null
        }
        if (closedSourceRelease != null) return closedSourceRelease

        if ("ymusicapp" in pkg || "kapp.youtube" in pkg || "ymusicv4" in pkg) {
            return "https://github.com/ymusic-io/YMusicV4"
        }

        val storePackage = when {
            "youtube.music" in pkg -> "com.google.android.apps.youtube.music"
            "youtube" in pkg -> "com.google.android.youtube"
            "spotify" in pkg -> "com.spotify.music"
            "apple.android.music" in pkg -> "com.apple.android.music"
            "deezer" in pkg -> "deezer.android.app"
            "soundcloud" in pkg -> "com.soundcloud.android"
            "tidal" in pkg -> "com.aspiro.tidal"
            "amazon" in pkg -> "com.amazon.mp3"
            "netease" in pkg || "cloudmusic" in pkg -> "com.netease.cloudmusic"
            else -> packageName
        }
        return "https://play.google.com/store/apps/details?id=$storePackage"
    }

    /**
     * Builds a specific button label describing what [url] targets (Playlist, Channel, Video, etc.).
     */
    fun mediaLinkLabel(url: String?, packageName: String?, activityType: Int = ActivityTypeResolver.DEFAULT_TYPE): String {
        val service = service(packageName)
        val serviceName = if (isBrowser(packageName)) {
            browserName(packageName)
        } else {
            service?.name
        }
        val prefix = when {
            url?.contains("playlist?list=") == true ||
                url?.contains("/album/") == true ||
                url?.contains("/playlist/") == true -> "Playlist"

            url?.contains("/channel/") == true -> "Channel"
            url?.contains("youtu.be/") == true || url?.contains("/watch?v=") == true -> "Video"
            service?.kind == Kind.LIVE -> "Stream"
            service?.kind == Kind.VIDEO -> "Video"
            activityType == ActivityTypeResolver.WATCHING -> "Video"
            activityType == ActivityTypeResolver.LISTENING -> "Track"
            else -> "Media"
        }
        return if (serviceName != null) "$prefix on $serviceName" else prefix
    }
}