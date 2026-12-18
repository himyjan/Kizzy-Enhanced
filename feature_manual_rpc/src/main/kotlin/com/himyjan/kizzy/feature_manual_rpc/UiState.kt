package com.himyjan.kizzy.feature_manual_rpc

import androidx.compose.runtime.Immutable
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.collectAsState
import com.himyjan.kizzy.feature_rpc_base.RpcManager
import com.himyjan.kizzy.feature_rpc_base.RpcManager.RpcType
import com.himyjan.kizzy.ui.components.RpcField
import com.himyjan.kizzy.ui.components.RpcFieldWithCompletions
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.res.vectorResource
import com.himyjan.kizzy.data.utils.AppsInfo
import com.himyjan.kizzy.domain.model.Game
import com.himyjan.kizzy.resources.R

/*
 *
 *  ******************************************************************
 *  *  * Copyright (C) 2022
 *  *  * UiState.kt is part of Kizzy
 *  *  *  and can not be copied and/or distributed without the express
 *  *  * permission of yzziK(Vaibhav)
 *  *  *****************************************************************
 *
 *
 */

/*
 *
 *  ******************************************************************
 *  *  * Copyright (C) 2022
 *  *  * UiState.kt is part of Kizzy
 *  *  *  and can not be copied and/or distributed without the express
 *  *  * permission of yzziK(Vaibhav)
 *  *  *****************************************************************
 *
 *
 */

/*
 *
 *  ******************************************************************
 *  *  * Copyright (C) 2022
 *  *  * UiState.kt is part of Kizzy
 *  *  *  and can not be copied and/or distributed without the express
 *  *  * permission of yzziK(Vaibhav)
 *  *  *****************************************************************
 *
 *
 */



@Immutable
data class UiState(
    val instanceId: String? = null,
    val isLoading: Boolean = false,
    val error: String? = null,
    val isMediaRpcPartEnabled: Boolean = true,
    /**
     * Whether the activity type of an app is detected automatically. The switch
     * is shared with the Media RPC.
     */
    val isAutoActivityTypeEnabled: Boolean = true,
    val templateName: String = "",
    val templateDetails: String = "",
    val templateState: String = "",

    // Live media snapshot for the editor preview, refreshed while the screen is open so
    // {{media_*}} tokens and artwork reflect the song actually playing (not a fixed sample).
    val previewMediaTitle: String = "",
    val previewMediaArtist: String = "",
    val previewMediaAlbum: String = "",
    val previewAppName: String = "",
    val previewCoverArtUrl: String? = null,
    val previewSmallImageUrl: String? = null,
    val installedApps: List<AppsInfo> = emptyList(),
    val enabledApps: Map<String, Boolean> = emptyMap(), // pkg -> enabled
    val appActivityTypes: Map<String, Int> = emptyMap(), // pkg -> activity type
    val isAppsLoading: Boolean = false,
    val showCoverArt: Boolean = true,
    val showAppIcon: Boolean = false,
    val showArtistName: Boolean = true,
    val showAlbumName: Boolean = true,
    val showPlaybackState: Boolean = true,
    val enableTimestamps: Boolean = true,
    val hideOnPause: Boolean = false,
    val platform: String = "",
    val platformIsExpanded: Boolean = false,
    val buttonsEnabled: Boolean = false,
    val button1Text: String = "",
    val button1Url: String = "",
    val button2Text: String = "",
    val button2Url: String = "",
    val useCustomAppId: Boolean = false,
    val applicationId: String = "",
    val timestampMode: String = "default",
    val timestampModeExpanded: Boolean = false,
    val customTimestampStart: String = "",
    val customTimestampEnd: String = "",
    val showStartDateTimePickerDialog: Boolean = false,
    val showStopDateTimePickerDialog: Boolean = false,
    val showSongAsTitle: Boolean = false,
    val showAppNameInDetails: Boolean = false,
    val showChannelIcon: Boolean = false,
    val showLyrics: Boolean = false,
    val titleSource: String = "title", // "title" = song name, "artist" = artist name
    val titleSourceExpanded: Boolean = false,

    // Advanced settings (matching Custom RPC / RpcConfig fields)
    val activityType: String = "",       // Activity type: Playing, Listening, Watching, etc.
    val status: String = "online",       // Status: online, idle, dnd, etc.
    val largeImage: String = "",         // Large image URL
    val smallImage: String = "",         // Small image URL
    val albumName: String = "",          // Large image hover text
    val playbackStatusText: String = "", // Small image hover text
    val streamUrl: String = "",          // Stream URL (for type 1 / Streaming)
    val partyCurrentSize: String = "",   // Party current size
    val partyMaxSize: String = "",       // Party max size

    // RPC link fields (details_url, state_url, large_url, small_url)
    val detailsUrl: String = "",         // Details URL (button / link under details line)
    val stateUrl: String = "",           // State URL (button / link under state line)
    val largeUrl: String = "",           // Large URL (clickable link on large image)
    val smallUrl: String = "",           // Small URL (clickable link on small image)

    // Dropdown expansion states
    val activityTypeIsExpanded: Boolean = false,
    val statusIsExpanded: Boolean = false,

    // Game preset picker. Every selection writes ONLY this instance's scoped prefs.
    val showGamePresetDialog: Boolean = false,
    val gamePresets: List<Game> = emptyList(),
    val gamePresetsLoading: Boolean = false,
)
