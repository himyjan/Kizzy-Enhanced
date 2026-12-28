package com.himyjan.kizzy.feature_settings.rpc_settings

import com.himyjan.kizzy.ui.theme.screenTopAppBarColors

import android.app.Activity
import android.content.Context
import android.content.ContextWrapper
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.util.Log
import android.widget.Toast
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.ActivityResultLauncher
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts
import com.himyjan.kizzy.ui.components.rememberPhotoPickerWithCamera
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.text.KeyboardOptions
import com.himyjan.kizzy.ui.frosted.components.FrostedAlertDialog
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LargeTopAppBar
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalResources
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.res.vectorResource
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.Alignment
import androidx.compose.material3.Checkbox
import androidx.compose.ui.unit.dp
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.vector.rememberVectorPainter
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.window.DialogProperties
import androidx.compose.foundation.shape.RoundedCornerShape
import coil3.compose.AsyncImage
import androidx.core.net.toUri
import androidx.core.util.size
import androidx.hilt.lifecycle.viewmodel.compose.hiltViewModel
import com.himyjan.kizzy.data.BuildConfig.ENABLE_GATEWAY_RPC
import com.himyjan.kizzy.data.rpc.Constants
import com.himyjan.kizzy.data.utils.uriToFile
import com.himyjan.kizzy.domain.interfaces.LogTags
import com.himyjan.kizzy.domain.model.rpc.RpcButtons
import com.himyjan.kizzy.domain.repository.KizzyRepository
import com.himyjan.kizzy.feature_rpc_base.RpcManager
import com.himyjan.kizzy.feature_rpc_base.services.ScrobblerService
import com.himyjan.kizzy.feature_rpc_base.services.lastfm.DEFAULT_LASTFM_API_KEY
import com.himyjan.kizzy.feature_rpc_base.services.lastfm.DEFAULT_LASTFM_SECRET
import com.himyjan.kizzy.feature_rpc_base.services.lastfm.DEFAULT_LIBREFM_API_KEY
import com.himyjan.kizzy.feature_rpc_base.services.lastfm.DEFAULT_LIBREFM_SECRET
import com.himyjan.kizzy.feature_rpc_base.services.lastfm.LastFMandLibreFM
import com.himyjan.kizzy.feature_rpc_base.services.lastfm.LibreFMandLibreFM
import com.himyjan.kizzy.feature_rpc_base.services.listenbrainz.ListenBrainz
import com.himyjan.kizzy.preference.Prefs
import com.himyjan.kizzy.resources.R
import com.himyjan.kizzy.ui.components.RpcField
import com.himyjan.kizzy.ui.components.SettingItem
import com.himyjan.kizzy.ui.components.Subtitle
import com.himyjan.kizzy.ui.components.dialog.SingleChoiceItem
import com.himyjan.kizzy.ui.components.preference.PreferenceSwitch
import dagger.hilt.android.EntryPointAccessors
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json

private tailrec fun Context.findActivity(): Activity? = when (this) {
    is Activity -> this
    is ContextWrapper -> baseContext.findActivity()
    else -> null
}

private val rpcJson = Json {
    ignoreUnknownKeys = true
    coerceInputValues = true
}

/** Timeout waiting for Discord's local Binder RPC handshake/READY during login. */
private const val LOCAL_LOGIN_TIMEOUT_MS = 15_000L

/**
 * RPC settings screen managing connection transport (OAuth2, Local Binder IPC, or Gateway),
 * multi-session app slots, cover art defaults, buttons, and Last.fm / Libre.fm / ListenBrainz
 * scrobbler integrations.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun RpcSettings(
    onBackPressed: () -> Unit,
    authTabLauncher: ActivityResultLauncher<Intent>? = null,
    onBindAuthTabCallback: (((Int, Intent?) -> Unit) -> Unit)? = null,
    navigateToProfileWidgetBoardScreen: (() -> Unit)? = null,
    navigateToLeaderboardScreen: (() -> Unit)? = null,
) {
    val context = LocalContext.current
    val activity = remember(context) { context.findActivity() }
    val resources = LocalResources.current
    val authorizationFailedMessage = stringResource(R.string.authorization_failed)
    val applicationIdInvalidMessage = stringResource(R.string.application_id_invalid)
    val rpcAppAuthorizedToast2 = stringResource(R.string.rpc_app_authorized_toast, "2")
    val rpcAppAuthorizedToast3 = stringResource(R.string.rpc_app_authorized_toast, "3")
    val scope = rememberCoroutineScope()

    fun dropStaleSessions(forceRemoteReset: Boolean) {
        EntryPointAccessors.fromApplication(
            context.applicationContext,
            LocalRpcEntryPoint::class.java,
        ).multiRpcManager().dropSessionsForStaleTransport(forceRemoteReset = forceRemoteReset)
    }

    var isAuthorizingOAuth by remember { mutableStateOf(false) }
    var isLowResIconsEnabled by remember { mutableStateOf(Prefs[Prefs.RPC_USE_LOW_RES_ICON, false]) }
    var autoCheckUpdateEnabled by remember { mutableStateOf(Prefs[Prefs.AUTO_CHECK_UPDATE, true]) }
    var useImgur by remember { mutableStateOf(Prefs[Prefs.USE_IMGUR, false]) }
    var configsDir by remember { mutableStateOf(Prefs[Prefs.CONFIGS_DIRECTORY, ""]) }
    var showDirConfigDialog by remember { mutableStateOf(false) }
    var showConnectionMethodDialog by remember { mutableStateOf(false) }
    var oauth2Error by remember { mutableStateOf("") }
    var discordOAuth2ClientId by remember {
        mutableStateOf(Prefs[Prefs.DISCORD_OAUTH2_APPLICATION_CLIENT_ID, ""])
    }
    var showClientIdDialog by remember { mutableStateOf(false) }
    var showClientIdDialog2 by remember { mutableStateOf(false) }
    var editingClientId2 by remember { mutableStateOf("") }
    var showClientIdDialog3 by remember { mutableStateOf(false) }
    var editingClientId3 by remember { mutableStateOf("") }
    var showDynamicSlotDialog by remember { mutableStateOf(false) }
    var editingDynamicSlot by remember { mutableStateOf("4") }
    var editingDynamicClientId by remember { mutableStateOf("") }
    var dynamicSlotValidationError by remember { mutableStateOf("") }
    var showUserLogin by remember { mutableStateOf(false) }
    var gatewayTokenMode by remember { mutableStateOf(false) }

    val prefsMap by Prefs.prefsState.collectAsState(initial = emptyMap())
    var connectionMethod by remember(prefsMap) {
        mutableStateOf(
            prefsMap[Prefs.RPC_CONNECTION_METHOD] as? String ?: Prefs.RPC_CONNECTION_METHOD_OAUTH2,
        )
    }

    val kizzyRepository: KizzyRepository = remember {
        EntryPointAccessors.fromApplication(
            context.applicationContext,
            KizzyRepositoryEntryPoint::class.java,
        ).repository()
    }

    val discordAuth = remember(context, scope, authTabLauncher) {
        DiscordOAuth2Auth(
            context = context,
            scope = scope,
            authTabLauncher = authTabLauncher,
        )
    }

    DisposableEffect(discordAuth, onBindAuthTabCallback) {
        onBindAuthTabCallback?.invoke { resultCode, callbackIntent ->
            discordAuth.onActivityResult(resultCode, callbackIntent)
        }
        onDispose {
            onBindAuthTabCallback?.invoke { _, _ -> }
        }
    }

    var defaultButton1Label by remember { mutableStateOf(Prefs[Prefs.RPC_DEFAULT_BUTTON1_LABEL, ""]) }
    var defaultButton1Url by remember { mutableStateOf(Prefs[Prefs.RPC_DEFAULT_BUTTON1_URL, ""]) }
    var defaultButton2Label by remember { mutableStateOf(Prefs[Prefs.RPC_DEFAULT_BUTTON2_LABEL, ""]) }
    var defaultButton2Url by remember { mutableStateOf(Prefs[Prefs.RPC_DEFAULT_BUTTON2_URL, ""]) }
    var showMediaLyrics by remember { mutableStateOf(Prefs[Prefs.MEDIA_RPC_SHOW_LYRICS, false]) }
    var showButtonsConfigDialog by remember { mutableStateOf(false) }
    var rpcButtons by remember {
        mutableStateOf(
            runCatching {
                rpcJson.decodeFromString<RpcButtons>(Prefs[Prefs.RPC_BUTTONS_DATA, "{}"])
            }.getOrDefault(RpcButtons()),
        )
    }
    var customActivityStatus by remember {
        mutableStateOf(Prefs[Prefs.CUSTOM_ACTIVITY_STATUS, "dnd"])
    }
    var customActivityType by remember {
        mutableStateOf(Prefs[Prefs.CUSTOM_ACTIVITY_TYPE, 0].toString())
    }
    var showActivityTypeDialog by remember { mutableStateOf(false) }
    var showActivityStatusDialog by remember { mutableStateOf(false) }
    var showApplicationIdDialog by remember { mutableStateOf(false) }
    var showImgurClientIdDialog by remember { mutableStateOf(false) }
    var setLastRunRpcConfigOption by remember {
        mutableStateOf(Prefs[Prefs.APPLY_FIELDS_FROM_LAST_RUN_RPC, false])
    }
    var customApplicationId by remember { mutableStateOf(Prefs[Prefs.CUSTOM_ACTIVITY_APPLICATION_ID, ""]) }
    var imgurClientId by remember { mutableStateOf(Prefs[Prefs.IMGUR_CLIENT_ID, Constants.IMGUR_CLIENT_ID]) }

    var showLastFmDialog by remember { mutableStateOf(false) }
    var lastfmApiKey by remember { mutableStateOf(Prefs[Prefs.LASTFM_API_KEY, DEFAULT_LASTFM_API_KEY]) }
    var lastfmSecret by remember { mutableStateOf(Prefs[Prefs.LASTFM_SECRET, DEFAULT_LASTFM_SECRET]) }
    var lastfmUsername by remember { mutableStateOf(Prefs[Prefs.LASTFM_USERNAME, ""]) }
    var lastfmPassword by remember { mutableStateOf(Prefs[Prefs.LASTFM_PASSWORD, ""]) }
    var lastfmPendingToken by remember { mutableStateOf<String?>(null) }
    var lastfmPasswordVisible by remember { mutableStateOf(false) }
    var isLastFmEnabled by remember { mutableStateOf(Prefs[Prefs.LASTFM_ENABLED, false]) }

    var showLibreFmDialog by remember { mutableStateOf(false) }
    var librefmApiKey by remember { mutableStateOf(Prefs[Prefs.LIBREFM_API_KEY, DEFAULT_LIBREFM_API_KEY]) }
    var librefmSecret by remember { mutableStateOf(Prefs[Prefs.LIBREFM_SECRET, DEFAULT_LIBREFM_SECRET]) }
    var librefmUsername by remember { mutableStateOf(Prefs[Prefs.LIBREFM_USERNAME, ""]) }
    var librefmPassword by remember { mutableStateOf(Prefs[Prefs.LIBREFM_PASSWORD, ""]) }
    var librefmPasswordVisible by remember { mutableStateOf(false) }
    var isLibreFmEnabled by remember { mutableStateOf(Prefs[Prefs.LIBREFM_ENABLED, false]) }

    var showListenBrainzDialog by remember { mutableStateOf(false) }
    var listenbrainzUserToken by remember { mutableStateOf(Prefs[Prefs.LISTENBRAINZ_USER_TOKEN, ""]) }
    var listenbrainzEnabled by remember { mutableStateOf(Prefs[Prefs.LISTENBRAINZ_ENABLED, false]) }
    var listenbrainzAuthenticated by remember { mutableStateOf(Prefs[Prefs.LISTENBRAINZ_USER_TOKEN, ""].isNotBlank()) }

    // Teal.fm (AT Protocol) state
    var showTealFmDialog by remember { mutableStateOf(false) }
    var tealfmHandle by remember { mutableStateOf(Prefs[Prefs.TEALFM_HANDLE, ""]) }
    var tealfmAppPassword by remember { mutableStateOf("") }
    var tealfmEnabled by remember { mutableStateOf(Prefs[Prefs.TEALFM_ENABLED, false]) }
    var tealfmAuthenticated by remember { mutableStateOf(Prefs[Prefs.TEALFM_DID, ""].isNotBlank() && Prefs[Prefs.TEALFM_SESSION_TOKEN, ""].isNotBlank()) }

    // Koito state
    var showKoitoDialog by remember { mutableStateOf(false) }
    var koitoBaseUrl by remember { mutableStateOf(Prefs[Prefs.KOITO_BASE_URL, ""]) }
    var koitoApiKey by remember { mutableStateOf(Prefs[Prefs.KOITO_API_KEY, ""]) }
    var koitoEnabled by remember { mutableStateOf(Prefs[Prefs.KOITO_ENABLED, false]) }
    var koitoAuthenticated by remember { mutableStateOf(Prefs[Prefs.KOITO_API_KEY, ""].isNotBlank()) }

    // Rocksky state
    var showRockskyDialog by remember { mutableStateOf(false) }
    var rockskyHandle by remember { mutableStateOf(Prefs[Prefs.ROCKSKY_HANDLE, ""]) }
    var rockskyAppPassword by remember { mutableStateOf("") }
    var rockskyEnabled by remember { mutableStateOf(Prefs[Prefs.ROCKSKY_ENABLED, false]) }
    var rockskyAuthenticated by remember { mutableStateOf(Prefs[Prefs.ROCKSKY_DID, ""].isNotBlank() && Prefs[Prefs.ROCKSKY_SESSION_TOKEN, ""].isNotBlank()) }

    // Maloja state
    var showMalojaDialog by remember { mutableStateOf(false) }
    var malojaBaseUrl by remember { mutableStateOf(Prefs[Prefs.MALOJA_BASE_URL, ""]) }
    var malojaApiKey by remember { mutableStateOf(Prefs[Prefs.MALOJA_API_KEY, ""]) }
    var malojaEnabled by remember { mutableStateOf(Prefs[Prefs.MALOJA_ENABLED, false]) }
    var malojaAuthenticated by remember { mutableStateOf(Prefs[Prefs.MALOJA_API_KEY, ""].isNotBlank()) }

    // Pleroma state
    var showPleromaDialog by remember { mutableStateOf(false) }
    var pleromaBaseUrl by remember { mutableStateOf(Prefs[Prefs.PLEROMA_BASE_URL, ""]) }
    var pleromaOAuthToken by remember { mutableStateOf(Prefs[Prefs.PLEROMA_OAUTH_TOKEN, ""]) }
    var pleromaEnabled by remember { mutableStateOf(Prefs[Prefs.PLEROMA_ENABLED, false]) }
    var pleromaAuthenticated by remember { mutableStateOf(Prefs[Prefs.PLEROMA_OAUTH_TOKEN, ""].isNotBlank()) }

    val scrobblerClientsEntryPoint = EntryPointAccessors.fromApplication(
        context.applicationContext,
        ScrobblerClientsEntryPoint::class.java,
    )
    val tealScrobbleClient = scrobblerClientsEntryPoint.tealScrobbleClient()
    val rockskyScrobbleClient = scrobblerClientsEntryPoint.rockskyScrobbleClient()

    val listenBrainzViewModel = hiltViewModel<ListenBrainzViewModel>()
    val oauthNoActivityErrorText = stringResource(R.string.oauth_no_activity_error)
    val oauthAuthorizedToastText = stringResource(R.string.oauth_authorized_toast)
    val toastDoneText = stringResource(R.string.toast_done)
    val gatewayTokenSavedToastText = stringResource(R.string.gateway_token_saved_toast)
    val discordAccountConnectedToastText = stringResource(R.string.discord_account_connected_toast)
    val enterApiKeySecretFirstText = stringResource(R.string.enter_api_key_secret_first)
    val enterLibreFmCredentialsFirstText = stringResource(R.string.enter_librefm_credentials_first)
    val libreFmLoggedInText = stringResource(R.string.librefm_logged_in)
    val libreFmLoginFailedText = stringResource(R.string.librefm_login_failed)
    val lastfmGetTokenFailedPattern = stringResource(R.string.lastfm_get_token_failed, "__ERR__")
    val libreFmLoginFailedDetailPattern = stringResource(R.string.librefm_login_failed_detail, "__ERR__")
    // Resolve AT Protocol login toast strings in composable scope so they stay
    // configuration-aware (LocalContext.current.getString would return stale locales).
    val tealfmEnterCredentialsText = stringResource(R.string.tealfm_enter_credentials)
    val tealfmLoginFailedText = stringResource(R.string.tealfm_login_failed)
    val tealfmLoggedInText = stringResource(R.string.tealfm_logged_in)
    val rockskyEnterCredentialsText = stringResource(R.string.rocksky_enter_credentials)
    val rockskyLoginFailedText = stringResource(R.string.rocksky_login_failed)
    val rockskyLoggedInText = stringResource(R.string.rocksky_logged_in)
    val scrobblerEnterCredentialsText = stringResource(R.string.scrobbler_enter_credentials)

    fun launchOAuthSlot(slot: String, onSuccessToast: (() -> Unit)? = null) {
        if (isAuthorizingOAuth) return
        val currentActivity = activity
        if (currentActivity == null) {
            oauth2Error = oauthNoActivityErrorText
            return
        }
        isAuthorizingOAuth = true
        oauth2Error = ""
        scope.launch {
            try {
                val result = discordAuth.authorize(currentActivity, slot)
                Log.d(
                    LogTags.SETTINGS,
                    "OAuth2 slot $slot authorized: access_len=${result.accessToken.length}, refresh_len=${result.refreshToken.length}, expires_in=${result.expiresInSec}s",
                )
                oauth2Error = ""
                onSuccessToast?.invoke()
            } catch (e: CancellationException) {
                throw e
            } catch (e: DiscordOAuth2Auth.DiscordOAuth2Exception) {
                oauth2Error = e.message ?: authorizationFailedMessage
                Log.e(LogTags.SETTINGS, "OAuth2 authorization failed for slot $slot", e)
            } catch (e: Exception) {
                oauth2Error = resources.getString(R.string.unexpected_error, e.message ?: "")
                Log.e(LogTags.SETTINGS, "OAuth2 unexpected failure for slot $slot", e)
            } finally {
                isAuthorizingOAuth = false
            }
        }
    }

    Scaffold(
        modifier = Modifier.fillMaxSize(),
        topBar = {
            LargeTopAppBar(
                colors = screenTopAppBarColors(),
                title = {
                    Text(
                        text = stringResource(id = R.string.settings),
                        style = MaterialTheme.typography.headlineMedium,
                    )
                },
                navigationIcon = {
                    IconButton(onClick = onBackPressed) {
                        Icon(
                            imageVector = ImageVector.vectorResource(R.drawable.ic_arrow_back),
                            contentDescription = null,
                        )
                    }
                },
            )
        },
    ) { paddingValues ->
        LazyColumn(modifier = Modifier.padding(paddingValues)) {
            item(key = "general_settings") {
                Subtitle(text = stringResource(id = R.string.general_settings))
            }
            if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) {
                item(key = "configs_directory") {
                    SettingItem(
                        title = stringResource(id = R.string.configs_directory),
                        description = configsDir.ifEmpty { stringResource(id = R.string.custom_rpc_directory) },
                        icon = ImageVector.vectorResource(R.drawable.ic_storage),
                    ) {
                        showDirConfigDialog = true
                    }
                }
            }
            item(key = "connection_method") {
                val currentMethod = when (connectionMethod) {
                    Prefs.RPC_CONNECTION_METHOD_OAUTH2 -> stringResource(R.string.rpc_connection_method_oauth2)
                    Prefs.RPC_CONNECTION_METHOD_LOCAL -> stringResource(R.string.rpc_connection_method_local)
                    else -> stringResource(R.string.rpc_connection_method_gateway)
                }
                SettingItem(
                    title = stringResource(id = R.string.rpc_connection_method),
                    description = stringResource(id = R.string.rpc_connection_method_desc) +
                            "  •  " + stringResource(R.string.currently_using, currentMethod),
                    icon = ImageVector.vectorResource(R.drawable.ic_info),
                ) {
                    showConnectionMethodDialog = true
                }
            }
            item(key = "oauth2_client_id") {
                SettingItem(
                    title = stringResource(id = R.string.discord_oauth2_client_id),
                    description = stringResource(id = R.string.discord_oauth2_client_id_desc) +
                            (if (discordOAuth2ClientId.isNotEmpty()) "  •  $discordOAuth2ClientId" else "  •  (" + stringResource(R.string.optional) + ")"),
                    icon = ImageVector.vectorResource(R.drawable.ic_person),
                ) {
                    discordOAuth2ClientId = Prefs[Prefs.DISCORD_OAUTH2_APPLICATION_CLIENT_ID, ""]
                    showClientIdDialog = true
                }
            }
            item(key = "oauth2_authorize") {
                val oauthStatus = when {
                    discordAuth.hasValidToken() -> stringResource(id = R.string.oauth_status_authorized)
                    Prefs[Prefs.DISCORD_OAUTH2_ACCESS_TOKEN, ""].isNotEmpty() ->
                        stringResource(id = R.string.oauth_status_token_only)
                    else -> stringResource(id = R.string.oauth_status_not_authorized)
                }
                AnimatedVisibility(visible = connectionMethod == Prefs.RPC_CONNECTION_METHOD_OAUTH2) {
                    SettingItem(
                        title = stringResource(id = R.string.discord_oauth2_authorize),
                        description = stringResource(id = R.string.discord_oauth2_authorize_desc) +
                                if (oauth2Error.isNotEmpty()) "  •  ${stringResource(id = R.string.error_label)}: $oauth2Error" else "  •  $oauthStatus",
                        icon = ImageVector.vectorResource(R.drawable.ic_info),
                    ) {
                        launchOAuthSlot(slot = "1") {
                            gatewayTokenMode = true
                            showUserLogin = true
                            Toast.makeText(
                                context,
                                oauthAuthorizedToastText,
                                Toast.LENGTH_SHORT,
                            ).show()
                        }
                    }
                }
            }
            item(key = "oauth2_client_id_slot2") {
                val appId2 = Prefs[Prefs.DISCORD_OAUTH2_APPLICATION_CLIENT_ID_2, ""]
                SettingItem(
                    title = stringResource(id = R.string.discord_oauth2_client_id),
                    description = stringResource(id = R.string.discord_oauth2_client_id_desc) +
                            (if (appId2.isNotEmpty()) "  •  $appId2" else "  •  (" + stringResource(R.string.optional) + ")"),
                    icon = ImageVector.vectorResource(R.drawable.ic_person),
                ) {
                    editingClientId2 = appId2
                    showClientIdDialog2 = true
                }
            }
            item(key = "oauth2_client_id_slot3") {
                val appId3 = Prefs[Prefs.DISCORD_OAUTH2_APPLICATION_CLIENT_ID_3, ""]
                SettingItem(
                    title = stringResource(id = R.string.discord_oauth2_client_id),
                    description = stringResource(id = R.string.discord_oauth2_client_id_desc) +
                            (if (appId3.isNotEmpty()) "  •  $appId3" else "  •  (" + stringResource(R.string.optional) + ")"),
                    icon = ImageVector.vectorResource(R.drawable.ic_person),
                ) {
                    editingClientId3 = appId3
                    showClientIdDialog3 = true
                }
            }
            item(key = "multi_rpc_header") {
                Subtitle(text = stringResource(id = R.string.multiple_rpc_applications))
            }
            item(key = "profile_widget_board_section") {
                Subtitle(text = stringResource(id = R.string.profile_widget_board))
            }
            item(key = "profile_widget_board_open") {
                SettingItem(
                    title = stringResource(id = R.string.profile_widget_board_open),
                    description = stringResource(id = R.string.profile_widget_board_open_desc),
                    icon = ImageVector.vectorResource(R.drawable.ic_custom_rpc),
                ) {
                    navigateToProfileWidgetBoardScreen?.invoke()
                }
            }
            item(key = "discord_leaderboard_section") {
                Subtitle(text = stringResource(id = R.string.discord_leaderboard))
            }
            item(key = "discord_leaderboard_open") {
                SettingItem(
                    title = stringResource(id = R.string.discord_leaderboard),
                    description = stringResource(id = R.string.discord_leaderboard_desc),
                    icon = ImageVector.vectorResource(R.drawable.ic_info),
                ) {
                    navigateToLeaderboardScreen?.invoke()
                }
            }
            item(key = "oauth2_authorize_slot2") {
                val token2 = Prefs[Prefs.DISCORD_OAUTH2_ACCESS_TOKEN_2, ""]
                val appId2 = Prefs[Prefs.DISCORD_OAUTH2_APPLICATION_CLIENT_ID_2, "1573725984845201438"]
                val enabled2 = Prefs[Prefs.RPC_SESSION_2_ENABLED, false]
                SettingItem(
                    title = stringResource(id = R.string.rpc_app_title, "2") +
                            (if (enabled2) "  (" + stringResource(R.string.state_on) + ")" else ""),
                    description = if (token2.isNotEmpty()) {
                        stringResource(R.string.authorized_app, appId2)
                    } else {
                        stringResource(R.string.tap_to_authorize_app, appId2)
                    },
                    icon = ImageVector.vectorResource(R.drawable.ic_info),
                ) {
                    launchOAuthSlot(slot = "2") {
                        Toast.makeText(context, rpcAppAuthorizedToast2, Toast.LENGTH_SHORT).show()
                    }
                }
            }
            item(key = "oauth2_dynamic_slots_4_plus") {
                val dynamicSlots = remember(prefsMap) {
                    Prefs.getOAuthApps().filter { it.index in 4..16 }.sortedBy { it.index }
                }
                Column {
                    SettingItem(
                        title = "OAuth2 Slots (4–16)",
                        description = if (dynamicSlots.isEmpty()) "Add extra OAuth2 app slots (4–16) with validated Client IDs" else "Configured extra slots: " + dynamicSlots.joinToString { "#${it.index}" },
                        icon = ImageVector.vectorResource(R.drawable.ic_person),
                    ) {
                        val nextSlot = ((dynamicSlots.maxOfOrNull { it.index } ?: 3) + 1).coerceIn(4, 16)
                        editingDynamicSlot = nextSlot.toString()
                        editingDynamicClientId = Prefs.getOAuthApps().firstOrNull { it.index == nextSlot }?.clientId.orEmpty()
                        dynamicSlotValidationError = ""
                        showDynamicSlotDialog = true
                    }
                    dynamicSlots.forEach { app ->
                        SettingItem(
                            title = "Slot #${app.index} (${app.label.ifBlank { "App ${app.index}" }})",
                            description = "Client ID: ${app.clientId.ifBlank { "(none)" }}  •  " + if (app.token.isNotBlank()) "Token ready" else "Tap to authorize",
                            icon = ImageVector.vectorResource(R.drawable.ic_info),
                        ) {
                            if (app.clientId.isBlank()) {
                                editingDynamicSlot = app.index.toString()
                                editingDynamicClientId = ""
                                dynamicSlotValidationError = ""
                                showDynamicSlotDialog = true
                            } else {
                                launchOAuthSlot(slot = app.index.toString()) {
                                    Toast.makeText(context, oauthAuthorizedToastText, Toast.LENGTH_SHORT).show()
                                }
                            }
                        }
                    }
                }
            }
            item(key = "oauth2_authorize_slot3") {
                val token3 = Prefs[Prefs.DISCORD_OAUTH2_ACCESS_TOKEN_3, ""]
                val appId3 = Prefs[Prefs.DISCORD_OAUTH2_APPLICATION_CLIENT_ID_3, "1573728208854065293"]
                val enabled3 = Prefs[Prefs.RPC_SESSION_3_ENABLED, false]
                SettingItem(
                    title = stringResource(id = R.string.rpc_app_title, "3") +
                            (if (enabled3) "  (" + stringResource(R.string.state_on) + ")" else ""),
                    description = if (token3.isNotEmpty()) {
                        stringResource(R.string.authorized_app, appId3)
                    } else {
                        stringResource(R.string.tap_to_authorize_app, appId3)
                    },
                    icon = ImageVector.vectorResource(R.drawable.ic_info),
                ) {
                    launchOAuthSlot(slot = "3") {
                        Toast.makeText(context, rpcAppAuthorizedToast3, Toast.LENGTH_SHORT).show()
                    }
                }
            }
            item(key = "rpc_hide_cover_art") {
                val hideCoverArt = prefsMap[Prefs.RPC_HIDE_COVER_ART] as? Boolean ?: false
                PreferenceSwitch(
                    title = stringResource(id = R.string.rpc_hide_cover_art),
                    description = stringResource(id = R.string.rpc_hide_cover_art_desc),
                    icon = ImageVector.vectorResource(R.drawable.ic_remove_red_eye),
                    isChecked = hideCoverArt,
                ) {
                    Prefs[Prefs.RPC_HIDE_COVER_ART] = !hideCoverArt
                }
            }
            item(key = "rpc_default_cover_art_large") {
                var defaultLargeCoverArt by remember { mutableStateOf(Prefs[Prefs.RPC_DEFAULT_COVER_ART_LARGE, ""]) }
                val photoPickerLarge = rememberPhotoPickerWithCamera { pickedUri ->
                    scope.launch {
                        val file = withContext(Dispatchers.IO) { context.uriToFile(pickedUri) }
                        try {
                            val uploaded = file?.let { f -> kizzyRepository.uploadImage(f) }
                            if (!uploaded.isNullOrBlank()) {
                                defaultLargeCoverArt = uploaded
                                Prefs[Prefs.RPC_DEFAULT_COVER_ART_LARGE] = uploaded
                                Toast.makeText(
                                    context,
                                    R.string.default_cover_art_uploaded,
                                    Toast.LENGTH_SHORT,
                                ).show()
                            } else {
                                Toast.makeText(
                                    context,
                                    R.string.default_cover_art_upload_failed,
                                    Toast.LENGTH_SHORT,
                                ).show()
                            }
                        } catch (e: CancellationException) {
                            throw e
                        } finally {
                            file?.delete()
                        }
                    }
                }
                RpcField(
                    value = defaultLargeCoverArt,
                    label = R.string.rpc_default_cover_art_large,
                    trailingIcon = {
                        IconButton(
                            onClick = {
                                photoPickerLarge.launchGallery()
                            },
                        ) {
                            Icon(
                                imageVector = ImageVector.vectorResource(R.drawable.ic_image),
                                contentDescription = "Pick image",
                            )
                        }
                    },
                ) {
                    defaultLargeCoverArt = it
                    Prefs[Prefs.RPC_DEFAULT_COVER_ART_LARGE] = defaultLargeCoverArt
                }
                CoverArtPreview(value = defaultLargeCoverArt, testTag = "default_large_cover_preview")
            }
            item(key = "rpc_default_cover_art_small") {
                var defaultSmallCoverArt by remember { mutableStateOf(Prefs[Prefs.RPC_DEFAULT_COVER_ART_SMALL, ""]) }
                val photoPickerSmall = rememberPhotoPickerWithCamera { pickedUri ->
                    scope.launch {
                        val file = withContext(Dispatchers.IO) { context.uriToFile(pickedUri) }
                        try {
                            val uploaded = file?.let { f -> kizzyRepository.uploadImage(f) }
                            if (!uploaded.isNullOrBlank()) {
                                defaultSmallCoverArt = uploaded
                                Prefs[Prefs.RPC_DEFAULT_COVER_ART_SMALL] = uploaded
                                Toast.makeText(
                                    context,
                                    R.string.default_cover_art_uploaded,
                                    Toast.LENGTH_SHORT,
                                ).show()
                            } else {
                                Toast.makeText(
                                    context,
                                    R.string.default_cover_art_upload_failed,
                                    Toast.LENGTH_SHORT,
                                ).show()
                            }
                        } catch (e: CancellationException) {
                            throw e
                        } finally {
                            file?.delete()
                        }
                    }
                }
                RpcField(
                    value = defaultSmallCoverArt,
                    label = R.string.rpc_default_cover_art_small,
                    trailingIcon = {
                        IconButton(
                            onClick = {
                                photoPickerSmall.launchGallery()
                            },
                        ) {
                            Icon(
                                imageVector = ImageVector.vectorResource(R.drawable.ic_image),
                                contentDescription = "Pick image",
                            )
                        }
                    },
                ) {
                    defaultSmallCoverArt = it
                    Prefs[Prefs.RPC_DEFAULT_COVER_ART_SMALL] = defaultSmallCoverArt
                }
                CoverArtPreview(value = defaultSmallCoverArt, testTag = "default_small_cover_preview")
            }
            item(key = "default_button1_label") {
                RpcField(
                    value = defaultButton1Label,
                    label = R.string.default_button1_label,
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Text),
                ) {
                    defaultButton1Label = it
                    Prefs[Prefs.RPC_DEFAULT_BUTTON1_LABEL] = defaultButton1Label
                }
            }
            item(key = "default_button1_url") {
                RpcField(
                    value = defaultButton1Url,
                    label = R.string.default_button1_url,
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Text),
                ) {
                    defaultButton1Url = it
                    Prefs[Prefs.RPC_DEFAULT_BUTTON1_URL] = defaultButton1Url
                }
            }
            item(key = "default_button2_label") {
                RpcField(
                    value = defaultButton2Label,
                    label = R.string.default_button2_label,
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Text),
                ) {
                    defaultButton2Label = it
                    Prefs[Prefs.RPC_DEFAULT_BUTTON2_LABEL] = defaultButton2Label
                }
            }
            item(key = "default_button2_url") {
                RpcField(
                    value = defaultButton2Url,
                    label = R.string.default_button2_url,
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Text),
                ) {
                    defaultButton2Url = it
                    Prefs[Prefs.RPC_DEFAULT_BUTTON2_URL] = defaultButton2Url
                }
            }
            item(key = "show_media_lyrics") {
                PreferenceSwitch(
                    title = stringResource(id = R.string.show_lyrics),
                    description = stringResource(id = R.string.show_lyrics_desc),
                    icon = ImageVector.vectorResource(R.drawable.ic_audiotrack),
                    isChecked = showMediaLyrics,
                ) {
                    showMediaLyrics = !showMediaLyrics
                    Prefs[Prefs.MEDIA_RPC_SHOW_LYRICS] = showMediaLyrics
                }
            }
            item(key = "rpc_buttons") {
                SettingItem(
                    title = stringResource(R.string.rpc_buttons),
                    description = stringResource(R.string.rpc_settings_button_configs),
                    icon = ImageVector.vectorResource(R.drawable.ic_smart_button),
                ) {
                    showButtonsConfigDialog = true
                }
            }
            item(key = "custom_activity_type") {
                SettingItem(
                    title = stringResource(id = R.string.activity_type_label),
                    description = stringResource(id = R.string.custom_activity_type_desc),
                    icon = ImageVector.vectorResource(R.drawable.ic_code),
                ) {
                    showActivityTypeDialog = true
                }
            }
            item(key = "custom_activity_status") {
                SettingItem(
                    title = stringResource(id = R.string.custom_activity_status),
                    description = stringResource(id = R.string.custom_activity_status_desc),
                    icon = ImageVector.vectorResource(R.drawable.ic_do_not_disturb_on),
                ) {
                    showActivityStatusDialog = true
                }
            }
            item(key = "set_previous_run_config") {
                PreferenceSwitch(
                    title = stringResource(id = R.string.set_previous_run_config_in_custom_rpc),
                    description = stringResource(id = R.string.set_previous_run_config_in_custom_rpc_desc),
                    icon = ImageVector.vectorResource(R.drawable.ic_cached),
                    isChecked = setLastRunRpcConfigOption,
                ) {
                    setLastRunRpcConfigOption = !setLastRunRpcConfigOption
                    Prefs[Prefs.APPLY_FIELDS_FROM_LAST_RUN_RPC] = setLastRunRpcConfigOption
                }
            }
            item(key = "custom_application_id") {
                SettingItem(
                    title = stringResource(id = R.string.custom_application_id),
                    description = stringResource(id = R.string.custom_application_id_desc),
                    icon = ImageVector.vectorResource(R.drawable.ic_pin),
                ) {
                    showApplicationIdDialog = true
                }
            }
            item(key = "advanced_settings_subtitle") {
                Subtitle(text = stringResource(id = R.string.advanced_settings))
            }
            item(key = "use_imgur") {
                PreferenceSwitch(
                    title = stringResource(id = R.string.use_imgur),
                    description = stringResource(id = R.string.use_imgur_desc),
                    icon = ImageVector.vectorResource(R.drawable.ic_image),
                    isChecked = useImgur,
                ) {
                    useImgur = !useImgur
                    Prefs[Prefs.USE_IMGUR] = useImgur
                }
            }
            item(key = "imgur_client_id_setting") {
                AnimatedVisibility(visible = useImgur) {
                    SettingItem(
                        title = stringResource(id = R.string.set_imgur_client_id),
                        description = stringResource(id = R.string.set_imgur_client_id_desc),
                        icon = ImageVector.vectorResource(R.drawable.ic_code),
                    ) {
                        showImgurClientIdDialog = true
                    }
                }
            }
            item(key = "use_low_res_icon") {
                PreferenceSwitch(
                    title = stringResource(id = R.string.use_low_res_icon),
                    description = stringResource(id = R.string.use_low_res_icon_desc),
                    icon = ImageVector.vectorResource(R.drawable.ic_high_quality),
                    isChecked = isLowResIconsEnabled,
                ) {
                    isLowResIconsEnabled = !isLowResIconsEnabled
                    Prefs[Prefs.RPC_USE_LOW_RES_ICON] = isLowResIconsEnabled
                }
            }
            item(key = "auto_check_update") {
                PreferenceSwitch(
                    title = stringResource(id = R.string.auto_check_update),
                    description = stringResource(id = R.string.auto_check_update_desc),
                    icon = ImageVector.vectorResource(R.drawable.ic_update),
                    isChecked = autoCheckUpdateEnabled,
                ) {
                    autoCheckUpdateEnabled = !autoCheckUpdateEnabled
                    Prefs[Prefs.AUTO_CHECK_UPDATE] = autoCheckUpdateEnabled
                }
            }
            item(key = "delete_saved_icon_urls") {
                SettingItem(
                    title = stringResource(id = R.string.delete_saved_icon_urls),
                    description = stringResource(id = R.string.delete_saved_icon_urls_desc),
                    icon = ImageVector.vectorResource(R.drawable.ic_delete_forever),
                ) {
                    Prefs.removeAsync(Prefs.SAVED_IMAGES)
                    Prefs.removeAsync(Prefs.SAVED_ARTWORK)
                    Toast.makeText(context, toastDoneText, Toast.LENGTH_SHORT).show()
                }
            }
            item(key = "lastfm_settings") {
                val sessionKey = Prefs[Prefs.LASTFM_SESSION_KEY, ""]
                val lastFmAuthStatus = if (sessionKey.isNotBlank()) {
                    stringResource(id = R.string.lastfm_authenticated)
                } else {
                    stringResource(id = R.string.lastfm_not_authenticated)
                }
                val lastFmStatus = if (isLastFmEnabled) {
                    "${stringResource(id = R.string.status_enabled)}  •  $lastFmAuthStatus"
                } else {
                    stringResource(id = R.string.status_disabled)
                }
                SettingItem(
                    title = stringResource(id = R.string.lastfm_settings_title),
                    description = stringResource(id = R.string.lastfm_enabled) + "  •  $lastFmStatus",
                    icon = ImageVector.vectorResource(R.drawable.ic_audiotrack),
                ) {
                    lastfmUsername = Prefs[Prefs.LASTFM_USERNAME, ""]
                    lastfmPassword = Prefs[Prefs.LASTFM_PASSWORD, ""]
                    isLastFmEnabled = Prefs[Prefs.LASTFM_ENABLED, false]
                    showLastFmDialog = true
                }
            }
            item(key = "librefm_settings") {
                val sessionKey = Prefs[Prefs.LIBREFM_SESSION_KEY, ""]
                val libreFmAuthStatus = if (sessionKey.isNotBlank()) {
                    stringResource(id = R.string.lastfm_authenticated)
                } else {
                    stringResource(id = R.string.lastfm_not_authenticated)
                }
                val libreFmStatus = if (isLibreFmEnabled) {
                    "${stringResource(id = R.string.status_enabled)}  •  $libreFmAuthStatus"
                } else {
                    stringResource(id = R.string.status_disabled)
                }
                SettingItem(
                    title = stringResource(id = R.string.librefm_settings_title),
                    description = stringResource(id = R.string.librefm_enabled) + "  •  $libreFmStatus",
                    icon = ImageVector.vectorResource(R.drawable.ic_audiotrack),
                ) {
                    librefmApiKey = Prefs[Prefs.LIBREFM_API_KEY, DEFAULT_LIBREFM_API_KEY]
                    librefmSecret = Prefs[Prefs.LIBREFM_SECRET, DEFAULT_LIBREFM_SECRET]
                    librefmUsername = Prefs[Prefs.LIBREFM_USERNAME, ""]
                    librefmPassword = Prefs[Prefs.LIBREFM_PASSWORD, ""]
                    isLibreFmEnabled = Prefs[Prefs.LIBREFM_ENABLED, false]
                    showLibreFmDialog = true
                }
            }
            item(key = "listenbrainz_settings") {
                val listenbrainzToken = Prefs[Prefs.LISTENBRAINZ_USER_TOKEN, ""]
                val listenbrainzAuthStatus = if (listenbrainzToken.isNotBlank()) {
                    stringResource(id = R.string.lastfm_authenticated)
                } else {
                    stringResource(id = R.string.lastfm_not_authenticated)
                }
                val listenbrainzStatus = if (listenbrainzEnabled) {
                    "${stringResource(id = R.string.status_enabled)}  •  $listenbrainzAuthStatus"
                } else {
                    stringResource(id = R.string.status_disabled)
                }
                SettingItem(
                    title = stringResource(id = R.string.listenbrainz_settings_title),
                    description = stringResource(id = R.string.listenbrainz_enabled) + "  •  $listenbrainzStatus",
                    icon = ImageVector.vectorResource(R.drawable.ic_audiotrack),
                ) {
                    listenbrainzUserToken = Prefs[Prefs.LISTENBRAINZ_USER_TOKEN, ""]
                    listenbrainzEnabled = Prefs[Prefs.LISTENBRAINZ_ENABLED, false]
                    listenbrainzAuthenticated = listenbrainzUserToken.isNotBlank()
                    showListenBrainzDialog = true
                }
            }
            item(key = "tealfm_settings") {
                val tealfmToken = Prefs[Prefs.TEALFM_SESSION_TOKEN, ""]
                val tealfmAuthStatus = if (tealfmToken.isNotBlank()) {
                    stringResource(id = R.string.tealfm_authenticated)
                } else {
                    stringResource(id = R.string.tealfm_not_authenticated)
                }
                val tealfmStatus = if (tealfmEnabled) {
                    "${stringResource(id = R.string.status_enabled)}  •  $tealfmAuthStatus"
                } else {
                    stringResource(id = R.string.status_disabled)
                }
                SettingItem(
                    title = stringResource(id = R.string.tealfm_settings_title),
                    description = stringResource(id = R.string.tealfm_enabled) + "  •  $tealfmStatus",
                    icon = ImageVector.vectorResource(R.drawable.ic_audiotrack),
                ) {
                    tealfmHandle = Prefs[Prefs.TEALFM_HANDLE, ""]
                    // Never prefill the app-password field with the stored session JWT.
                    tealfmAppPassword = ""
                    tealfmEnabled = Prefs[Prefs.TEALFM_ENABLED, false]
                    tealfmAuthenticated = Prefs[Prefs.TEALFM_SESSION_TOKEN, ""].isNotBlank()
                    showTealFmDialog = true
                }
            }
            item(key = "koito_settings") {
                val koitoApiKeyVal = Prefs[Prefs.KOITO_API_KEY, ""]
                val koitoAuthStatus = if (koitoApiKeyVal.isNotBlank()) {
                    stringResource(id = R.string.koito_authenticated)
                } else {
                    stringResource(id = R.string.koito_not_authenticated)
                }
                val koitoStatus = if (koitoEnabled) {
                    "${stringResource(id = R.string.status_enabled)}  •  $koitoAuthStatus"
                } else {
                    stringResource(id = R.string.status_disabled)
                }
                SettingItem(
                    title = stringResource(id = R.string.koito_settings_title),
                    description = stringResource(id = R.string.koito_enabled) + "  •  $koitoStatus",
                    icon = ImageVector.vectorResource(R.drawable.ic_audiotrack),
                ) {
                    koitoBaseUrl = Prefs[Prefs.KOITO_BASE_URL, ""]
                    koitoApiKey = Prefs[Prefs.KOITO_API_KEY, ""]
                    koitoEnabled = Prefs[Prefs.KOITO_ENABLED, false]
                    koitoAuthenticated = koitoApiKey.isNotBlank()
                    showKoitoDialog = true
                }
            }
            item(key = "rocksky_settings") {
                val rockskyToken = Prefs[Prefs.ROCKSKY_SESSION_TOKEN, ""]
                val rockskyAuthStatus = if (rockskyToken.isNotBlank()) {
                    stringResource(id = R.string.rocksky_authenticated)
                } else {
                    stringResource(id = R.string.rocksky_not_authenticated)
                }
                val rockskyStatus = if (rockskyEnabled) {
                    "${stringResource(id = R.string.status_enabled)}  •  $rockskyAuthStatus"
                } else {
                    stringResource(id = R.string.status_disabled)
                }
                SettingItem(
                    title = stringResource(id = R.string.rocksky_settings_title),
                    description = stringResource(id = R.string.rocksky_enabled) + "  •  $rockskyStatus",
                    icon = ImageVector.vectorResource(R.drawable.ic_audiotrack),
                ) {
                    rockskyHandle = Prefs[Prefs.ROCKSKY_HANDLE, ""]
                    // Never prefill the app-password field with the stored session JWT.
                    rockskyAppPassword = ""
                    rockskyEnabled = Prefs[Prefs.ROCKSKY_ENABLED, false]
                    rockskyAuthenticated = Prefs[Prefs.ROCKSKY_SESSION_TOKEN, ""].isNotBlank()
                    showRockskyDialog = true
                }
            }
            item(key = "maloja_settings") {
                val malojaApiKeyVal = Prefs[Prefs.MALOJA_API_KEY, ""]
                val malojaAuthStatus = if (malojaApiKeyVal.isNotBlank()) {
                    stringResource(id = R.string.maloja_authenticated)
                } else {
                    stringResource(id = R.string.maloja_not_authenticated)
                }
                val malojaStatus = if (malojaEnabled) {
                    "${stringResource(id = R.string.status_enabled)}  •  $malojaAuthStatus"
                } else {
                    stringResource(id = R.string.status_disabled)
                }
                SettingItem(
                    title = stringResource(id = R.string.maloja_settings_title),
                    description = stringResource(id = R.string.maloja_enabled) + "  •  $malojaStatus",
                    icon = ImageVector.vectorResource(R.drawable.ic_audiotrack),
                ) {
                    malojaBaseUrl = Prefs[Prefs.MALOJA_BASE_URL, ""]
                    malojaApiKey = Prefs[Prefs.MALOJA_API_KEY, ""]
                    malojaEnabled = Prefs[Prefs.MALOJA_ENABLED, false]
                    malojaAuthenticated = malojaApiKey.isNotBlank()
                    showMalojaDialog = true
                }
            }
            item(key = "pleroma_settings") {
                val pleromaToken = Prefs[Prefs.PLEROMA_OAUTH_TOKEN, ""]
                val pleromaAuthStatus = if (pleromaToken.isNotBlank()) {
                    stringResource(id = R.string.pleroma_authenticated)
                } else {
                    stringResource(id = R.string.pleroma_not_authenticated)
                }
                val pleromaStatus = if (pleromaEnabled) {
                    "${stringResource(id = R.string.status_enabled)}  •  $pleromaAuthStatus"
                } else {
                    stringResource(id = R.string.status_disabled)
                }
                SettingItem(
                    title = stringResource(id = R.string.pleroma_settings_title),
                    description = stringResource(id = R.string.pleroma_enabled) + "  •  $pleromaStatus",
                    icon = ImageVector.vectorResource(R.drawable.ic_audiotrack),
                ) {
                    pleromaBaseUrl = Prefs[Prefs.PLEROMA_BASE_URL, ""]
                    pleromaOAuthToken = Prefs[Prefs.PLEROMA_OAUTH_TOKEN, ""]
                    pleromaEnabled = Prefs[Prefs.PLEROMA_ENABLED, false]
                    pleromaAuthenticated = pleromaOAuthToken.isNotBlank()
                    showPleromaDialog = true
                }
            }
        }

        if (showDirConfigDialog) {
            FrostedAlertDialog(
                onDismissRequest = { showDirConfigDialog = false },
                confirmButton = {},
                icon = {
                    Icon(imageVector = ImageVector.vectorResource(R.drawable.ic_storage), contentDescription = null)
                },
                title = { Text(stringResource(R.string.select_directory)) },
                text = {
                    Column {
                        SingleChoiceItem(
                            text = Constants.APP_DIRECTORY,
                            selected = configsDir == Constants.APP_DIRECTORY,
                        ) {
                            configsDir = Constants.APP_DIRECTORY
                            Prefs[Prefs.CONFIGS_DIRECTORY] = configsDir
                            showDirConfigDialog = false
                        }
                        SingleChoiceItem(
                            text = Constants.DOWNLOADS_DIRECTORY,
                            selected = configsDir == Constants.DOWNLOADS_DIRECTORY,
                        ) {
                            configsDir = Constants.DOWNLOADS_DIRECTORY
                            Prefs[Prefs.CONFIGS_DIRECTORY] = configsDir
                            showDirConfigDialog = false
                        }
                    }
                },
            )
        }

        if (showConnectionMethodDialog) {
            FrostedAlertDialog(
                onDismissRequest = { showConnectionMethodDialog = false },
                confirmButton = {},
                title = { Text(stringResource(R.string.rpc_connection_method)) },
                text = {
                    Column {
                        if (ENABLE_GATEWAY_RPC) {
                            SingleChoiceItem(
                                text = stringResource(R.string.rpc_connection_method_gateway),
                                selected = connectionMethod == Prefs.RPC_CONNECTION_METHOD_GATEWAY,
                            ) {
                                connectionMethod = Prefs.RPC_CONNECTION_METHOD_GATEWAY
                                Prefs[Prefs.RPC_CONNECTION_METHOD] = Prefs.RPC_CONNECTION_METHOD_GATEWAY
                                dropStaleSessions(forceRemoteReset = true)
                                showConnectionMethodDialog = false
                                // Only force a fresh login when no gateway credential is stored.
                                // Re-switching after a prior login must reuse the saved token,
                                // otherwise it bounces back to the login WebView every time.
                                val hasGatewayToken = (prefsMap[Prefs.GATEWAY_USER_TOKEN] as? String)
                                        ?.isNotBlank() == true ||
                                    (prefsMap[Prefs.TOKEN] as? String)?.isNotBlank() == true
                                if (!hasGatewayToken) {
                                    gatewayTokenMode = true
                                    showUserLogin = true
                                    activity?.let { discordAuth.launchGatewayLogin(it) }
                                } else {
                                    // Reuse the stored credential: rebuild active RPCs on the
                                    // newly selected Gateway transport without a fresh login.
                                    RpcManager.getInstance(context.applicationContext)
                                        .rebuildActiveRpcSessions()
                                }
                            }
                        }
                        SingleChoiceItem(
                            text = stringResource(id = R.string.rpc_connection_method_oauth2),
                            selected = connectionMethod == Prefs.RPC_CONNECTION_METHOD_OAUTH2,
                        ) {
                            connectionMethod = Prefs.RPC_CONNECTION_METHOD_OAUTH2
                            Prefs[Prefs.RPC_CONNECTION_METHOD] = Prefs.RPC_CONNECTION_METHOD_OAUTH2
                            dropStaleSessions(forceRemoteReset = true)
                            showConnectionMethodDialog = false
                            // Restart active RPCs on the OAuth2 transport so the switch applies
                            // immediately instead of leaving cached sessions on the old method.
                            RpcManager.getInstance(context.applicationContext)
                                .rebuildActiveRpcSessions()
                        }
                        SingleChoiceItem(
                            text = stringResource(id = R.string.rpc_connection_method_local),
                            selected = connectionMethod == Prefs.RPC_CONNECTION_METHOD_LOCAL,
                        ) {
                            connectionMethod = Prefs.RPC_CONNECTION_METHOD_LOCAL
                            Prefs[Prefs.RPC_CONNECTION_METHOD] = Prefs.RPC_CONNECTION_METHOD_LOCAL
                            dropStaleSessions(forceRemoteReset = false)
                            showConnectionMethodDialog = false

                            // Tear down stale transports first so switching to Local Binder IPC
                            // starts a clean session with the installed Discord app.
                            scope.launch {
                                val multiRpc = EntryPointAccessors.fromApplication(
                                    context.applicationContext,
                                    LocalRpcEntryPoint::class.java,
                                ).multiRpcManager()

                                val alreadyLoggedIn = Prefs[Prefs.LOCAL_DISCORD_LOGGED_IN, false] &&
                                        multiRpc.sessionWithoutBuiltIn("1")?.isRpcRunning() == true
                                if (alreadyLoggedIn) {
                                    Toast.makeText(
                                        context,
                                        R.string.local_discord_already_connected,
                                        Toast.LENGTH_SHORT,
                                    ).show()
                                    return@launch
                                }

                                multiRpc.stopAllSessions()
                                val session = multiRpc.session("1")
                                val connected = session?.ensureConnected(LOCAL_LOGIN_TIMEOUT_MS) == true
                                if (connected) {
                                    Prefs[Prefs.LOCAL_DISCORD_LOGGED_IN] = true
                                    Toast.makeText(
                                        context,
                                        R.string.local_discord_connected,
                                        Toast.LENGTH_SHORT,
                                    ).show()
                                } else {
                                    Prefs.remove(Prefs.LOCAL_DISCORD_LOGGED_IN)
                                    Prefs[Prefs.RPC_CONNECTION_METHOD] = Prefs.RPC_CONNECTION_METHOD_OAUTH2
                                    dropStaleSessions(forceRemoteReset = true)
                                    connectionMethod = Prefs.RPC_CONNECTION_METHOD_OAUTH2
                                    Toast.makeText(
                                        context,
                                        R.string.local_discord_connect_failed,
                                        Toast.LENGTH_LONG,
                                    ).show()
                                }

                                // Manual/Custom/Media services cache their KizzyRPC instance.
                                // Recreate them so they use the newly selected transport instead
                                // of the stale OAuth2 socket that stopped sending presence.
                                RpcManager.getInstance(context.applicationContext)
                                    .rebuildActiveRpcSessions()
                            }
                        }
                    }
                },
            )
        }

        if (showButtonsConfigDialog) {
            FrostedAlertDialog(
                properties = DialogProperties(usePlatformDefaultWidth = false),
                modifier = Modifier.padding(20.dp),
                onDismissRequest = { showButtonsConfigDialog = false },
                confirmButton = {
                    TextButton(onClick = {
                        Prefs[Prefs.RPC_BUTTONS_DATA] = rpcJson.encodeToString(rpcButtons)
                        showButtonsConfigDialog = false
                    }) {
                        Text(stringResource(R.string.save))
                    }
                },
                icon = {
                    Icon(imageVector = ImageVector.vectorResource(R.drawable.ic_storage), contentDescription = null)
                },
                title = { Text(stringResource(R.string.enter_details)) },
                text = {
                    Column {
                        RpcField(
                            value = rpcButtons.button1,
                            label = R.string.button1_label,
                            isError = rpcButtons.button1.length >= Constants.MAX_ALLOWED_CHARACTER_LENGTH,
                            errorMessage = stringResource(R.string.activity_button_max_character),
                        ) {
                            rpcButtons = rpcButtons.copy(button1 = it)
                        }
                        AnimatedVisibility(visible = rpcButtons.button1.isNotEmpty()) {
                            RpcField(
                                value = rpcButtons.button1Url,
                                label = R.string.button1_url,
                            ) {
                                rpcButtons = rpcButtons.copy(button1Url = it)
                            }
                        }
                        RpcField(
                            value = rpcButtons.button2,
                            label = R.string.button2_label,
                            isError = rpcButtons.button2.length >= Constants.MAX_ALLOWED_CHARACTER_LENGTH,
                            errorMessage = stringResource(R.string.activity_button_max_character),
                        ) {
                            rpcButtons = rpcButtons.copy(button2 = it)
                        }
                        AnimatedVisibility(visible = rpcButtons.button2.isNotEmpty()) {
                            RpcField(
                                value = rpcButtons.button2Url,
                                label = R.string.button2_url,
                            ) {
                                rpcButtons = rpcButtons.copy(button2Url = it)
                            }
                        }
                    }
                },
            )
        }

        if (showActivityTypeDialog) {
            FrostedAlertDialog(
                onDismissRequest = { showActivityTypeDialog = false },
                text = {
                    var activityTypeExpanded by remember { mutableStateOf(false) }
                    val arrowIcon = if (activityTypeExpanded) {
                        ImageVector.vectorResource(R.drawable.ic_keyboard_arrow_up)
                    } else {
                        ImageVector.vectorResource(R.drawable.ic_keyboard_arrow_down)
                    }
                    Column {
                        RpcField(
                            value = customActivityType,
                            label = R.string.activity_type_label,
                            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                            trailingIcon = {
                                Icon(
                                    imageVector = arrowIcon,
                                    contentDescription = null,
                                    modifier = Modifier.clickable {
                                        activityTypeExpanded = !activityTypeExpanded
                                    },
                                )
                            },
                        ) {
                            customActivityType = it
                        }
                        DropdownMenu(
                            expanded = activityTypeExpanded,
                            onDismissRequest = { activityTypeExpanded = false },
                            modifier = Modifier.fillMaxWidth(),
                        ) {
                            Constants.ACTIVITY_TYPE.forEach { (label, value) ->
                                DropdownMenuItem(
                                    text = { Text(text = label) },
                                    onClick = {
                                        customActivityType = value.toString()
                                        activityTypeExpanded = false
                                    },
                                )
                            }
                        }
                    }
                },
                confirmButton = {
                    TextButton(onClick = {
                        val parsed = customActivityType.toIntOrNull()
                        if (parsed != null && parsed in Constants.KNOWN_ACTIVITY_TYPES) {
                            Prefs[Prefs.CUSTOM_ACTIVITY_TYPE] = parsed
                            showActivityTypeDialog = false
                        }
                    }) {
                        Text(text = stringResource(R.string.save))
                    }
                },
            )
        }

        if (showActivityStatusDialog) {
            FrostedAlertDialog(
                onDismissRequest = { showActivityStatusDialog = false },
                confirmButton = {},
                text = {
                    Column {
                        (0 until Constants.ACTIVITY_STATUS.size).forEach { i ->
                            val resId = Constants.ACTIVITY_STATUS.keyAt(i)
                            val value = Constants.ACTIVITY_STATUS.valueAt(i)
                            SingleChoiceItem(
                                text = stringResource(resId),
                                selected = value == customActivityStatus,
                            ) {
                                customActivityStatus = value
                                Prefs[Prefs.CUSTOM_ACTIVITY_STATUS] = value
                                showActivityStatusDialog = false
                            }
                        }
                    }
                },
            )
        }

        if (showApplicationIdDialog) {
            FrostedAlertDialog(
                onDismissRequest = { showApplicationIdDialog = false },
                title = { Text(stringResource(R.string.application_id)) },
                text = {
                    Column {
                        Spacer(modifier = Modifier.height(8.dp))
                        RpcField(
                            value = customApplicationId,
                            label = R.string.application_id,
                            isError = customApplicationId.length !in Constants.MAX_APPLICATION_ID_LENGTH_RANGE ||
                                    !customApplicationId.all { it.isDigit() },
                            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                            onValueChange = { newText ->
                                if (newText.length <= Constants.MAX_APPLICATION_ID_LENGTH_RANGE.last &&
                                    newText.all { it.isDigit() }
                                ) {
                                    customApplicationId = newText
                                }
                            },
                        )
                    }
                },
                confirmButton = {
                    TextButton(
                        onClick = {
                            if (customApplicationId.length !in Constants.MAX_APPLICATION_ID_LENGTH_RANGE ||
                                !customApplicationId.all { it.isDigit() }
                            ) {
                                Toast.makeText(
                                    context,
                                    applicationIdInvalidMessage,
                                    Toast.LENGTH_SHORT,
                                ).show()
                            } else {
                                Prefs[Prefs.CUSTOM_ACTIVITY_APPLICATION_ID] = customApplicationId
                                showApplicationIdDialog = false
                            }
                        },
                    ) {
                        Text(stringResource(R.string.save))
                    }
                },
            )
        }

        if (showImgurClientIdDialog) {
            FrostedAlertDialog(
                onDismissRequest = {
                    imgurClientId = Prefs[Prefs.IMGUR_CLIENT_ID, Constants.IMGUR_CLIENT_ID]
                    showImgurClientIdDialog = false
                },
                title = { Text(stringResource(R.string.set_imgur_client_id)) },
                text = {
                    Column {
                        Spacer(modifier = Modifier.height(8.dp))
                        RpcField(
                            value = imgurClientId,
                            label = R.string.imgur_client_id,
                            onValueChange = { imgurClientId = it },
                        )
                    }
                },
                confirmButton = {
                    TextButton(
                        onClick = {
                            val normalizedId = imgurClientId.trim().ifBlank { Constants.IMGUR_CLIENT_ID }
                            imgurClientId = normalizedId
                            Prefs[Prefs.IMGUR_CLIENT_ID] = normalizedId
                            showImgurClientIdDialog = false
                        },
                    ) {
                        Text(stringResource(R.string.save))
                    }
                },
            )
        }

        if (showClientIdDialog) {
            FrostedAlertDialog(
                onDismissRequest = { showClientIdDialog = false },
                title = { Text(stringResource(R.string.discord_oauth2_client_id)) },
                text = {
                    Column {
                        Spacer(modifier = Modifier.height(8.dp))
                        RpcField(
                            value = discordOAuth2ClientId,
                            label = R.string.discord_oauth2_client_id,
                            onValueChange = { discordOAuth2ClientId = it },
                        )
                    }
                },
                confirmButton = {
                    TextButton(
                        onClick = {
                            Prefs[Prefs.DISCORD_OAUTH2_APPLICATION_CLIENT_ID] = discordOAuth2ClientId.trim()
                            showClientIdDialog = false
                        },
                    ) {
                        Text(stringResource(R.string.save))
                    }
                },
            )
        }

        if (showClientIdDialog2) {
            FrostedAlertDialog(
                onDismissRequest = { showClientIdDialog2 = false },
                title = { Text(stringResource(R.string.discord_oauth2_client_id)) },
                text = {
                    Column {
                        Spacer(modifier = Modifier.height(8.dp))
                        RpcField(
                            value = editingClientId2,
                            label = R.string.discord_oauth2_client_id,
                            onValueChange = { editingClientId2 = it },
                        )
                    }
                },
                confirmButton = {
                    TextButton(
                        onClick = {
                            Prefs[Prefs.DISCORD_OAUTH2_APPLICATION_CLIENT_ID_2] = editingClientId2.trim()
                            showClientIdDialog2 = false
                        },
                    ) {
                        Text(stringResource(R.string.save))
                    }
                },
            )
        }

        if (showDynamicSlotDialog) {
            FrostedAlertDialog(
                onDismissRequest = { showDynamicSlotDialog = false },
                title = { Text("Configure OAuth2 Slot (4–16)") },
                text = {
                    Column {
                        Spacer(modifier = Modifier.height(8.dp))
                        RpcField(
                            value = editingDynamicSlot,
                            label = R.string.discord_oauth2_client_id,
                            onValueChange = {
                                editingDynamicSlot = it.filter(Char::isDigit).take(2)
                                dynamicSlotValidationError = ""
                            },
                        )
                        Spacer(modifier = Modifier.height(8.dp))
                        RpcField(
                            value = editingDynamicClientId,
                            label = R.string.discord_oauth2_client_id,
                            onValueChange = {
                                editingDynamicClientId = it.trim()
                                dynamicSlotValidationError = ""
                            },
                        )
                        if (dynamicSlotValidationError.isNotEmpty()) {
                            Spacer(modifier = Modifier.height(6.dp))
                            Text(dynamicSlotValidationError, color = MaterialTheme.colorScheme.error)
                        }
                    }
                },
                confirmButton = {
                    TextButton(
                        onClick = {
                            val slotNum = editingDynamicSlot.trim().toIntOrNull()
                            val cleanClientId = editingDynamicClientId.trim()
                            val validClientId = cleanClientId.isEmpty() || (cleanClientId.all(Char::isDigit) && cleanClientId.length in 17..21)
                            if (slotNum == null || slotNum !in 4..16) {
                                dynamicSlotValidationError = "Slot must be between 4 and 16"
                                return@TextButton
                            }
                            if (!validClientId) {
                                dynamicSlotValidationError = "Client ID must be 17–21 digits or blank"
                                return@TextButton
                            }
                            val apps = Prefs.getOAuthApps().toMutableList()
                            val idx = apps.indexOfFirst { it.index == slotNum }
                            if (idx >= 0) {
                                apps[idx] = apps[idx].copy(clientId = cleanClientId)
                            } else {
                                apps.add(
                                    com.himyjan.kizzy.preference.OAuthApp(
                                        id = com.himyjan.kizzy.preference.OAuthApp.newId(),
                                        index = slotNum,
                                        label = "App $slotNum",
                                        clientId = cleanClientId,
                                    )
                                )
                            }
                            Prefs.saveOAuthApps(apps)
                            showDynamicSlotDialog = false
                            if (cleanClientId.isNotEmpty()) {
                                launchOAuthSlot(slot = slotNum.toString()) {
                                    Toast.makeText(context, oauthAuthorizedToastText, Toast.LENGTH_SHORT).show()
                                }
                            }
                        },
                    ) {
                        Text(stringResource(R.string.save))
                    }
                },
            )
        }

        if (showClientIdDialog3) {
            FrostedAlertDialog(
                onDismissRequest = { showClientIdDialog3 = false },
                title = { Text(stringResource(R.string.discord_oauth2_client_id)) },
                text = {
                    Column {
                        Spacer(modifier = Modifier.height(8.dp))
                        RpcField(
                            value = editingClientId3,
                            label = R.string.discord_oauth2_client_id,
                            onValueChange = { editingClientId3 = it },
                        )
                    }
                },
                confirmButton = {
                    TextButton(
                        onClick = {
                            Prefs[Prefs.DISCORD_OAUTH2_APPLICATION_CLIENT_ID_3] = editingClientId3.trim()
                            showClientIdDialog3 = false
                        },
                    ) {
                        Text(stringResource(R.string.save))
                    }
                },
            )
        }

        if (showUserLogin) {
            DiscordUserLoginDialog(
                token = "",
                onDismiss = {
                    showUserLogin = false
                    gatewayTokenMode = false
                },
                onConfirm = { token ->
                    if (ENABLE_GATEWAY_RPC && gatewayTokenMode) {
                        Prefs[Prefs.TOKEN] = token
                        Prefs[Prefs.RPC_CONNECTION_METHOD] = Prefs.RPC_CONNECTION_METHOD_GATEWAY
                        connectionMethod = Prefs.RPC_CONNECTION_METHOD_GATEWAY
                        dropStaleSessions(forceRemoteReset = true)
                        Toast.makeText(context, gatewayTokenSavedToastText, Toast.LENGTH_SHORT).show()
                    } else {
                        Prefs[Prefs.DISCORD_OAUTH2_ACCESS_TOKEN] = token
                        Prefs[Prefs.RPC_CONNECTION_METHOD] = Prefs.RPC_CONNECTION_METHOD_OAUTH2
                        connectionMethod = Prefs.RPC_CONNECTION_METHOD_OAUTH2
                        dropStaleSessions(forceRemoteReset = true)
                        Toast.makeText(context, discordAccountConnectedToastText, Toast.LENGTH_SHORT).show()
                    }
                    showUserLogin = false
                    gatewayTokenMode = false
                    oauth2Error = ""
                    Log.d(
                        LogTags.SETTINGS,
                        "Account token saved (len=${token.length}, parts=${token.count { it == '.' } + 1})",
                    )
                },
            )
        }

        if (showLastFmDialog) {
            FrostedAlertDialog(
                onDismissRequest = { showLastFmDialog = false },
                confirmButton = {
                    TextButton(onClick = {
                        Prefs[Prefs.LASTFM_API_KEY] = lastfmApiKey
                        Prefs[Prefs.LASTFM_SECRET] = lastfmSecret
                        Prefs[Prefs.LASTFM_USERNAME] = lastfmUsername
                        Prefs[Prefs.LASTFM_PASSWORD] = lastfmPassword
                        Prefs[Prefs.LASTFM_ENABLED] = isLastFmEnabled
                        ScrobblerService.enableAndStart(context)
                        showLastFmDialog = false
                    }) {
                        Text(stringResource(R.string.save))
                    }
                },
                title = { Text(stringResource(R.string.lastfm_settings_title)) },
                text = {
                    Column {
                        Spacer(modifier = Modifier.height(8.dp))

                        PreferenceSwitch(
                            title = stringResource(id = R.string.lastfm_enabled),
                            isChecked = isLastFmEnabled,
                        ) {
                            isLastFmEnabled = !isLastFmEnabled
                        }

                        RpcField(
                            value = lastfmApiKey,
                            label = R.string.lastfm_api_key,
                        ) {
                            lastfmApiKey = it
                        }

                        RpcField(
                            value = lastfmSecret,
                            label = R.string.lastfm_secret,
                        ) {
                            lastfmSecret = it
                        }

                        RpcField(
                            value = lastfmUsername,
                            label = R.string.lastfm_username,
                        ) {
                            lastfmUsername = it
                        }

                        RpcField(
                            value = lastfmPassword,
                            label = R.string.lastfm_password,
                            keyboardOptions = KeyboardOptions(
                                keyboardType = KeyboardType.Text,
                                imeAction = ImeAction.Done,
                            ),
                            password = !lastfmPasswordVisible,
                            trailingIcon = {
                                IconButton(onClick = { lastfmPasswordVisible = !lastfmPasswordVisible }) {
                                    Icon(
                                        imageVector = ImageVector.vectorResource(R.drawable.ic_remove_red_eye),
                                        contentDescription = stringResource(
                                            if (lastfmPasswordVisible) R.string.lastfm_hide_password else R.string.lastfm_show_password,
                                        ),
                                    )
                                }
                            },
                        ) {
                            lastfmPassword = it
                        }

                        Column(
                            modifier = Modifier.fillMaxWidth().padding(horizontal = 10.dp, vertical = 8.dp),
                        ) {
                            val lastFmSessionKey = Prefs[Prefs.LASTFM_SESSION_KEY, ""]
                            val isAuthenticated = lastFmSessionKey.isNotBlank()
                            Text(
                                text = stringResource(
                                    if (isAuthenticated) R.string.lastfm_authenticated else R.string.lastfm_not_authenticated,
                                ),
                                style = MaterialTheme.typography.bodySmall,
                                color = if (isAuthenticated) {
                                    MaterialTheme.colorScheme.onSurfaceVariant
                                } else {
                                    MaterialTheme.colorScheme.error
                                },
                                modifier = Modifier.fillMaxWidth().padding(bottom = 4.dp),
                            )
                            TextButton(
                                onClick = {
                                    scope.launch {
                                        Prefs[Prefs.LASTFM_SESSION_KEY] = ""
                                        Prefs[Prefs.LASTFM_ENABLED] = false
                                        Prefs[Prefs.LASTFM_PASSWORD] = ""
                                        Prefs[Prefs.LASTFM_USERNAME] = ""
                                        Prefs[Prefs.LASTFM_API_KEY] = DEFAULT_LASTFM_API_KEY
                                        Prefs[Prefs.LASTFM_SECRET] = DEFAULT_LASTFM_SECRET
                                        lastfmPassword = ""
                                        lastfmUsername = ""
                                        lastfmApiKey = DEFAULT_LASTFM_API_KEY
                                        lastfmSecret = DEFAULT_LASTFM_SECRET
                                        lastfmPendingToken = null
                                        isLastFmEnabled = false
                                    }
                                },
                            ) {
                                Text(text = stringResource(R.string.lastfm_logout))
                            }
                            if (!isAuthenticated) {
                                Column {
                                    TextButton(
                                        onClick = {
                                            if (lastfmApiKey.isBlank() || lastfmSecret.isBlank()) {
                                                Toast.makeText(
                                                    context,
                                                    enterApiKeySecretFirstText,
                                                    Toast.LENGTH_SHORT,
                                                ).show()
                                            } else {
                                                scope.launch {
                                                    LastFMandLibreFM.init(lastfmApiKey, lastfmSecret)
                                                    val token = try {
                                                        LastFMandLibreFM.getToken()
                                                    } catch (e: CancellationException) {
                                                        throw e
                                                    } catch (e: Exception) {
                                                        Toast.makeText(
                                                            context,
                                                            lastfmGetTokenFailedPattern.replace("__ERR__", e.message.orEmpty()),
                                                            Toast.LENGTH_LONG,
                                                        ).show()
                                                        null
                                                    }
                                                    if (token?.token?.isNotEmpty() == true) {
                                                        lastfmPendingToken = token.token
                                                        val authUrl =
                                                            "https://www.last.fm/api/auth/?api_key=${Uri.encode(lastfmApiKey)}&token=${Uri.encode(token.token)}"
                                                        context.startActivity(Intent(Intent.ACTION_VIEW, authUrl.toUri()))
                                                        Toast.makeText(
                                                            context,
                                                            resources.getString(R.string.lastfm_authorize_toast),
                                                            Toast.LENGTH_LONG,
                                                        ).show()
                                                    }
                                                }
                                            }
                                        },
                                    ) {
                                        Text(text = stringResource(R.string.lastfm_get_token))
                                    }

                                    val pendingToken = lastfmPendingToken
                                    if (pendingToken != null) {
                                        TextButton(
                                            onClick = {
                                                scope.launch {
                                                    LastFMandLibreFM.init(lastfmApiKey, lastfmSecret)
                                                    val session = try {
                                                        LastFMandLibreFM.getSession(pendingToken)
                                                    } catch (e: CancellationException) {
                                                        throw e
                                                    } catch (e: Exception) {
                                                        Toast.makeText(
                                                            context,
                                                            resources.getString(
                                                                R.string.lastfm_get_session_failed,
                                                                e.message ?: "",
                                                            ),
                                                            Toast.LENGTH_LONG,
                                                        ).show()
                                                        null
                                                    }
                                                    if (session != null && session.key.isNotEmpty()) {
                                                        LastFMandLibreFM.sessionKey = session.key
                                                        Prefs[Prefs.LASTFM_SESSION_KEY] = session.key
                                                        Prefs[Prefs.LASTFM_ENABLED] = true
                                                        ScrobblerService.enableAndStart(context)
                                                        isLastFmEnabled = true
                                                        lastfmPendingToken = null
                                                        Toast.makeText(
                                                            context,
                                                            resources.getString(R.string.lastfm_logged_in),
                                                            Toast.LENGTH_SHORT,
                                                        ).show()
                                                    } else {
                                                        Toast.makeText(
                                                            context,
                                                            resources.getString(R.string.lastfm_login_failed),
                                                            Toast.LENGTH_SHORT,
                                                        ).show()
                                                    }
                                                }
                                            },
                                        ) {
                                            Text(text = stringResource(R.string.lastfm_get_session))
                                        }
                                    }

                                    TextButton(
                                        onClick = {
                                            if (lastfmUsername.isBlank() || lastfmPassword.isBlank()) {
                                                Toast.makeText(
                                                    context,
                                                    resources.getString(R.string.lastfm_enter_credentials),
                                                    Toast.LENGTH_SHORT,
                                                ).show()
                                            } else {
                                                scope.launch {
                                                    LastFMandLibreFM.init(lastfmApiKey, lastfmSecret)
                                                    val session = try {
                                                        LastFMandLibreFM.getMobileSession(lastfmUsername, lastfmPassword)
                                                    } catch (e: CancellationException) {
                                                        throw e
                                                    } catch (e: Exception) {
                                                        Toast.makeText(
                                                            context,
                                                            resources.getString(
                                                                R.string.lastfm_login_failed_detail,
                                                                e.message ?: "",
                                                            ),
                                                            Toast.LENGTH_LONG,
                                                        ).show()
                                                        null
                                                    }
                                                    if (session != null && session.key.isNotEmpty()) {
                                                        Prefs[Prefs.LASTFM_SESSION_KEY] = session.key
                                                        Prefs[Prefs.LASTFM_ENABLED] = true
                                                        ScrobblerService.enableAndStart(context)
                                                        Prefs[Prefs.LASTFM_USERNAME] = lastfmUsername.trim()
                                                        Prefs[Prefs.LASTFM_PASSWORD] = lastfmPassword.trim()
                                                        isLastFmEnabled = true
                                                        Toast.makeText(
                                                            context,
                                                            resources.getString(
                                                                R.string.lastfm_logged_in_as,
                                                                session.name,
                                                            ),
                                                            Toast.LENGTH_SHORT,
                                                        ).show()
                                                    } else {
                                                        Toast.makeText(
                                                            context,
                                                            resources.getString(R.string.lastfm_login_failed),
                                                            Toast.LENGTH_SHORT,
                                                        ).show()
                                                    }
                                                }
                                            }
                                        },
                                    ) {
                                        Text(text = stringResource(R.string.login_with_username_password))
                                    }
                                }
                            }
                        }

                    }
                },
            )
        }

        if (showLibreFmDialog) {
            FrostedAlertDialog(
                onDismissRequest = { showLibreFmDialog = false },
                confirmButton = {
                    TextButton(onClick = {
                        val credentialsChanged =
                            Prefs[Prefs.LIBREFM_API_KEY, ""] != librefmApiKey ||
                                    Prefs[Prefs.LIBREFM_SECRET, ""] != librefmSecret ||
                                    Prefs[Prefs.LIBREFM_USERNAME, ""] != librefmUsername ||
                                    Prefs[Prefs.LIBREFM_PASSWORD, ""] != librefmPassword
                        Prefs[Prefs.LIBREFM_API_KEY] = librefmApiKey
                        Prefs[Prefs.LIBREFM_SECRET] = librefmSecret
                        Prefs[Prefs.LIBREFM_USERNAME] = librefmUsername
                        Prefs[Prefs.LIBREFM_PASSWORD] = librefmPassword
                        Prefs[Prefs.LIBREFM_ENABLED] = isLibreFmEnabled
                        if (credentialsChanged) Prefs[Prefs.LIBREFM_SESSION_KEY] = ""
                        ScrobblerService.enableAndStart(context)
                        showLibreFmDialog = false
                    }) {
                        Text(stringResource(R.string.save))
                    }
                },
                title = { Text(stringResource(R.string.librefm_settings_title)) },
                text = {
                    Column {
                        Spacer(modifier = Modifier.height(8.dp))

                        PreferenceSwitch(
                            title = stringResource(id = R.string.librefm_enabled),
                            isChecked = isLibreFmEnabled,
                        ) {
                            isLibreFmEnabled = !isLibreFmEnabled
                        }

                        RpcField(
                            value = librefmApiKey,
                            label = R.string.librefm_api_key,
                        ) {
                            librefmApiKey = it
                        }

                        RpcField(
                            value = librefmSecret,
                            label = R.string.librefm_secret,
                        ) {
                            librefmSecret = it
                        }

                        RpcField(
                            value = librefmUsername,
                            label = R.string.librefm_username,
                        ) {
                            librefmUsername = it
                        }

                        RpcField(
                            value = librefmPassword,
                            label = R.string.librefm_password,
                            keyboardOptions = KeyboardOptions(
                                keyboardType = KeyboardType.Text,
                                imeAction = ImeAction.Done,
                            ),
                            password = !librefmPasswordVisible,
                            trailingIcon = {
                                IconButton(onClick = { librefmPasswordVisible = !librefmPasswordVisible }) {
                                    Icon(
                                        imageVector = ImageVector.vectorResource(R.drawable.ic_remove_red_eye),
                                        contentDescription = stringResource(
                                            if (librefmPasswordVisible) R.string.lastfm_hide_password else R.string.lastfm_show_password,
                                        ),
                                    )
                                }
                            },
                        ) {
                            librefmPassword = it
                        }

                        Column(
                            modifier = Modifier.fillMaxWidth().padding(horizontal = 10.dp, vertical = 8.dp),
                        ) {
                            val libreFmSessionKey = Prefs[Prefs.LIBREFM_SESSION_KEY, ""]
                            val isAuthenticated = libreFmSessionKey.isNotBlank()
                            Text(
                                text = stringResource(
                                    if (isAuthenticated) R.string.lastfm_authenticated else R.string.lastfm_not_authenticated,
                                ),
                                style = MaterialTheme.typography.bodySmall,
                                color = if (isAuthenticated) {
                                    MaterialTheme.colorScheme.onSurfaceVariant
                                } else {
                                    MaterialTheme.colorScheme.error
                                },
                                modifier = Modifier.fillMaxWidth().padding(bottom = 4.dp),
                            )
                            TextButton(
                                onClick = {
                                    scope.launch {
                                        Prefs[Prefs.LIBREFM_SESSION_KEY] = ""
                                        Prefs[Prefs.LIBREFM_PASSWORD] = ""
                                        Prefs[Prefs.LIBREFM_USERNAME] = ""
                                        librefmPassword = ""
                                        librefmUsername = ""
                                    }
                                },
                            ) {
                                Text(text = stringResource(R.string.lastfm_logout))
                            }
                            if (!isAuthenticated) {
                                TextButton(
                                    onClick = {
                                        val key = librefmApiKey.trim()
                                        val secret = librefmSecret.trim()
                                        val user = librefmUsername.trim()
                                        val pass = librefmPassword.trim()
                                        if (key.isBlank() || secret.isBlank() || user.isBlank() || pass.isBlank()) {
                                            Toast.makeText(
                                                context,
                                                enterLibreFmCredentialsFirstText,
                                                Toast.LENGTH_SHORT,
                                            ).show()
                                        } else {
                                            scope.launch {
                                                LibreFMandLibreFM.init(key, secret)
                                                val session = try {
                                                    LibreFMandLibreFM.getMobileSession(user, pass)
                                                } catch (e: CancellationException) {
                                                    throw e
                                                } catch (e: Exception) {
                                                    Toast.makeText(
                                                        context,
                                                        libreFmLoginFailedDetailPattern.replace("__ERR__", e.message.orEmpty()),
                                                        Toast.LENGTH_LONG,
                                                    ).show()
                                                    null
                                                }
                                                if (session != null && session.key.isNotEmpty()) {
                                                    Prefs[Prefs.LIBREFM_SESSION_KEY] = session.key
                                                    Prefs[Prefs.LIBREFM_ENABLED] = true
                                                    ScrobblerService.enableAndStart(context)
                                                    Prefs[Prefs.LIBREFM_USERNAME] = user
                                                    Prefs[Prefs.LIBREFM_PASSWORD] = pass
                                                    isLibreFmEnabled = true
Toast.makeText(
                                                        context,
                                                        libreFmLoggedInText,
                                                        Toast.LENGTH_SHORT,
                                                    ).show()
                                                } else {
Toast.makeText(
                                                        context,
                                                        libreFmLoginFailedText,
                                                        Toast.LENGTH_SHORT,
                                                    ).show()
                                                }
                                            }
                                        }
                                    },
                                ) {
                                    Text(text = stringResource(R.string.lastfm_login))
                                }
                            }
                        }

                        Text(
                            text = stringResource(R.string.librefm_api_key_desc),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.padding(vertical = 4.dp),
                        )
                    }
                },
            )
        }

        if (showListenBrainzDialog) {
            FrostedAlertDialog(
                onDismissRequest = { showListenBrainzDialog = false },
                confirmButton = {
                    TextButton(onClick = {
                        Prefs[Prefs.LISTENBRAINZ_USER_TOKEN] = listenbrainzUserToken
                        Prefs[Prefs.LISTENBRAINZ_ENABLED] = listenbrainzEnabled
                        ScrobblerService.enableAndStart(context)
                        showListenBrainzDialog = false
                    }) {
                        Text(stringResource(R.string.save))
                    }
                },
                title = { Text(stringResource(R.string.listenbrainz_settings_title)) },
                text = {
                    Column {
                        Spacer(modifier = Modifier.height(8.dp))

                        PreferenceSwitch(
                            title = stringResource(id = R.string.listenbrainz_enabled),
                            isChecked = listenbrainzEnabled,
                        ) {
                            listenbrainzEnabled = !listenbrainzEnabled
                        }

                        ListenBrainzTokenSetupSection(
                            viewModel = listenBrainzViewModel,
                            authTabLauncher = authTabLauncher,
                            onTokenSaved = { token, _ ->
                                listenbrainzUserToken = token
                                Prefs[Prefs.LISTENBRAINZ_USER_TOKEN] = token
                                Prefs[Prefs.LISTENBRAINZ_ENABLED] = true
                                ScrobblerService.enableAndStart(context)
                                listenbrainzEnabled = true
                                ListenBrainz.init(token)
                            },
                        )

                        Column(
                            modifier = Modifier.fillMaxWidth().padding(horizontal = 10.dp, vertical = 8.dp),
                        ) {
                            // Drive status and buttons from Compose state so Log in and Log out
                            // are always visible and update immediately after either action.
                            val isAuthenticated = listenbrainzAuthenticated
                            Text(
                                text = stringResource(
                                    if (isAuthenticated) R.string.lastfm_authenticated else R.string.lastfm_not_authenticated,
                                ),
                                style = MaterialTheme.typography.bodySmall,
                                color = if (isAuthenticated) {
                                    MaterialTheme.colorScheme.onSurfaceVariant
                                } else {
                                    MaterialTheme.colorScheme.error
                                },
                                modifier = Modifier.fillMaxWidth().padding(bottom = 4.dp),
                            )
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.spacedBy(8.dp),
                            ) {
                                TextButton(
                                    onClick = {
                                        if (listenbrainzUserToken.isBlank()) {
                                            Toast.makeText(
                                                context,
                                                resources.getString(R.string.listenbrainz_enter_token_first),
                                                Toast.LENGTH_SHORT,
                                            ).show()
                                        } else {
                                            scope.launch {
                                                Prefs[Prefs.LISTENBRAINZ_USER_TOKEN] = listenbrainzUserToken
                                                listenbrainzAuthenticated = true
                                                Toast.makeText(
                                                    context,
                                                    resources.getString(R.string.listenbrainz_token_saved),
                                                    Toast.LENGTH_SHORT,
                                                ).show()
                                            }
                                        }
                                    },
                                ) {
                                    Text(text = stringResource(R.string.lastfm_login))
                                }
                                TextButton(
                                    onClick = {
                                        // Clear the encrypted user token and disable ListenBrainz
                                        // so the scrobbler stops sending requests.
                                        Prefs[Prefs.LISTENBRAINZ_USER_TOKEN] = ""
                                        Prefs[Prefs.LISTENBRAINZ_ENABLED] = false
                                        listenbrainzUserToken = ""
                                        listenbrainzEnabled = false
                                        listenbrainzAuthenticated = false
                                    },
                                ) {
                                    Text(text = stringResource(R.string.lastfm_logout))
                                }
                            }
                        }

                        Text(
                            text = stringResource(R.string.listenbrainz_user_token_desc),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.padding(vertical = 4.dp),
                        )

                    }
                },
            )
        }
    }

    // ── Teal.fm settings dialog ──────────────────────────────────────────
    if (showTealFmDialog) {
        FrostedAlertDialog(
            onDismissRequest = { showTealFmDialog = false },
            confirmButton = {
                TextButton(onClick = {
                    // Session token is written only by the AT Protocol login flow;
                    // never overwrite it with the raw app-password field on Save.
                    Prefs[Prefs.TEALFM_HANDLE] = tealfmHandle
                    Prefs[Prefs.TEALFM_ENABLED] = tealfmEnabled
                    ScrobblerService.enableAndStart(context)
                    showTealFmDialog = false
                }) {
                    Text(stringResource(R.string.save))
                }
            },
            title = { Text(stringResource(R.string.tealfm_settings_title)) },
            text = {
                Column {
                    Spacer(modifier = Modifier.height(8.dp))

                    PreferenceSwitch(
                        title = stringResource(id = R.string.tealfm_enabled),
                        isChecked = tealfmEnabled,
                    ) {
                        tealfmEnabled = !tealfmEnabled
                    }

                    ScrobblerTextField(
                        value = tealfmHandle,
                        onValueChange = { tealfmHandle = it },
                        label = stringResource(R.string.tealfm_handle),
                        placeholder = "alice.bsky.social",
                        modifier = Modifier.fillMaxWidth(),
                        isPassword = false,
                    )

                    ScrobblerTextField(
                        value = tealfmAppPassword,
                        onValueChange = { tealfmAppPassword = it },
                        label = stringResource(R.string.tealfm_app_password),
                        placeholder = "••••••••",
                        modifier = Modifier.fillMaxWidth(),
                        isPassword = true,
                    )

                    Column(
                        modifier = Modifier.fillMaxWidth().padding(horizontal = 10.dp, vertical = 8.dp),
                    ) {
                        // Drive status and button availability from Compose state so login and
                        // logout both stay visible and update immediately after either action.
                        val isAuthenticated = tealfmAuthenticated
                        Text(
                            text = stringResource(
                                if (isAuthenticated) R.string.tealfm_authenticated else R.string.tealfm_not_authenticated,
                            ),
                            style = MaterialTheme.typography.bodySmall,
                            color = if (isAuthenticated) {
                                MaterialTheme.colorScheme.onSurfaceVariant
                            } else {
                                MaterialTheme.colorScheme.error
                            },
                            modifier = Modifier.fillMaxWidth().padding(bottom = 4.dp),
                        )
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                        ) {
                            TextButton(
                                onClick = {
                                    if (tealfmHandle.isBlank() || tealfmAppPassword.isBlank()) {
                                        Toast.makeText(
                                            context,
                                            tealfmEnterCredentialsText,
                                            Toast.LENGTH_SHORT,
                                        ).show()
                                    } else {
                                        scope.launch {
                                            try {
                                                val resolved = tealScrobbleClient.resolveHandle(tealfmHandle)
                                                val session = tealScrobbleClient.createSession(
                                                    pdsUrl = resolved.pdsUrl,
                                                    did = resolved.did,
                                                    appPassword = tealfmAppPassword,
                                                )
                                                Prefs[Prefs.TEALFM_HANDLE] = resolved.handle
                                                Prefs[Prefs.TEALFM_DID] = resolved.did
                                                Prefs[Prefs.TEALFM_PDS_URL] = resolved.pdsUrl
                                                Prefs[Prefs.TEALFM_SESSION_TOKEN] = session.accessJwt
                                                Prefs[Prefs.TEALFM_REFRESH_TOKEN] = session.refreshJwt
                                                Prefs[Prefs.TEALFM_ENABLED] = true
                                                ScrobblerService.enableAndStart(context)
                                                tealfmHandle = resolved.handle
                                                tealfmAppPassword = ""
                                                tealfmEnabled = true
                                                tealfmAuthenticated = true
                                                Toast.makeText(
                                                    context,
                                                    tealfmLoggedInText,
                                                    Toast.LENGTH_SHORT,
                                                ).show()
                                            } catch (e: Exception) {
                                                Toast.makeText(
                                                    context,
                                                    "$tealfmLoginFailedText: ${e.message}",
                                                    Toast.LENGTH_LONG,
                                                ).show()
                                            }
                                        }
                                    }
                                },
                            ) {
                                Text(text = stringResource(R.string.tealfm_login))
                            }
                            TextButton(
                                onClick = {
                                    // Clear all AT Protocol session state and disable the provider
                                    // so ScrobblerController stops dispatching until re-login.
                                    Prefs[Prefs.TEALFM_SESSION_TOKEN] = ""
                                    Prefs[Prefs.TEALFM_REFRESH_TOKEN] = ""
                                    Prefs[Prefs.TEALFM_HANDLE] = ""
                                    Prefs[Prefs.TEALFM_DID] = ""
                                    Prefs[Prefs.TEALFM_PDS_URL] = ""
                                    Prefs[Prefs.TEALFM_ENABLED] = false
                                    tealfmAppPassword = ""
                                    tealfmHandle = ""
                                    tealfmEnabled = false
                                    tealfmAuthenticated = false
                                },
                            ) {
                                Text(text = stringResource(R.string.tealfm_logout))
                            }
                        }
                    }

                    Text(
                        text = stringResource(R.string.tealfm_app_password_desc),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.padding(vertical = 4.dp),
                    )
                }
            },
        )
    }

    // ── Koito settings dialog ────────────────────────────────────────────
    if (showKoitoDialog) {
        FrostedAlertDialog(
            onDismissRequest = { showKoitoDialog = false },
            confirmButton = {
                TextButton(onClick = {
                    Prefs[Prefs.KOITO_BASE_URL] = koitoBaseUrl
                    Prefs[Prefs.KOITO_API_KEY] = koitoApiKey
                    Prefs[Prefs.KOITO_ENABLED] = koitoEnabled
                    ScrobblerService.enableAndStart(context)
                    showKoitoDialog = false
                }) {
                    Text(stringResource(R.string.save))
                }
            },
            title = { Text(stringResource(R.string.koito_settings_title)) },
            text = {
                Column {
                    Spacer(modifier = Modifier.height(8.dp))

                    PreferenceSwitch(
                        title = stringResource(id = R.string.koito_enabled),
                        isChecked = koitoEnabled,
                    ) {
                        koitoEnabled = !koitoEnabled
                    }

                    ScrobblerTextField(
                        value = koitoBaseUrl,
                        onValueChange = { koitoBaseUrl = it },
                        label = stringResource(R.string.koito_base_url),
                        placeholder = "https://koito.example.com",
                        modifier = Modifier.fillMaxWidth(),
                        isPassword = false,
                    )

                    ScrobblerTextField(
                        value = koitoApiKey,
                        onValueChange = { koitoApiKey = it },
                        label = stringResource(R.string.koito_api_key),
                        placeholder = "••••••••",
                        modifier = Modifier.fillMaxWidth(),
                        isPassword = false,
                    )

                    Column(
                        modifier = Modifier.fillMaxWidth().padding(horizontal = 10.dp, vertical = 8.dp),
                    ) {
                        val isAuthenticated = koitoAuthenticated
                        Text(
                            text = stringResource(
                                if (isAuthenticated) R.string.koito_authenticated else R.string.koito_not_authenticated,
                            ),
                            style = MaterialTheme.typography.bodySmall,
                            color = if (isAuthenticated) {
                                MaterialTheme.colorScheme.onSurfaceVariant
                            } else {
                                MaterialTheme.colorScheme.error
                            },
                            modifier = Modifier.fillMaxWidth().padding(bottom = 4.dp),
                        )
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                        ) {
                            TextButton(
                                onClick = {
                                    if (koitoBaseUrl.isBlank() || koitoApiKey.isBlank()) {
                                        Toast.makeText(
                                            context,
                                            scrobblerEnterCredentialsText,
                                            Toast.LENGTH_SHORT,
                                        ).show()
                                    } else {
                                        // Store the encrypted API key and enable Koito scrobbling.
                                        Prefs[Prefs.KOITO_BASE_URL] = koitoBaseUrl.trim()
                                        Prefs[Prefs.KOITO_API_KEY] = koitoApiKey.trim()
                                        Prefs[Prefs.KOITO_ENABLED] = true
                                        ScrobblerService.enableAndStart(context)
                                        koitoEnabled = true
                                        koitoAuthenticated = true
                                    }
                                },
                            ) {
                                Text(text = stringResource(R.string.lastfm_login))
                            }
                            TextButton(
                                onClick = {
                                    // Remove the encrypted API key and disable Koito so the
                                    // scrobbler stops sending requests to this instance.
                                    Prefs[Prefs.KOITO_API_KEY] = ""
                                    Prefs[Prefs.KOITO_ENABLED] = false
                                    koitoApiKey = ""
                                    koitoEnabled = false
                                    koitoAuthenticated = false
                                },
                            ) {
                                Text(text = stringResource(R.string.lastfm_logout))
                            }
                        }
                        if (!isAuthenticated) {
                            Text(
                                text = stringResource(R.string.koito_api_key_desc),
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                modifier = Modifier.padding(vertical = 4.dp),
                            )
                        }
                    }
                }
            },
        )
    }

    // ── Rocksky settings dialog ──────────────────────────────────────────
    if (showRockskyDialog) {
        FrostedAlertDialog(
            onDismissRequest = { showRockskyDialog = false },
            confirmButton = {
                TextButton(onClick = {
                    // Session token is written only by the AT Protocol login flow;
                    // never overwrite it with the raw app-password field on Save.
                    Prefs[Prefs.ROCKSKY_HANDLE] = rockskyHandle
                    Prefs[Prefs.ROCKSKY_ENABLED] = rockskyEnabled
                    ScrobblerService.enableAndStart(context)
                    showRockskyDialog = false
                }) {
                    Text(stringResource(R.string.save))
                }
            },
            title = { Text(stringResource(R.string.rocksky_settings_title)) },
            text = {
                Column {
                    Spacer(modifier = Modifier.height(8.dp))

                    PreferenceSwitch(
                        title = stringResource(id = R.string.rocksky_enabled),
                        isChecked = rockskyEnabled,
                    ) {
                        rockskyEnabled = !rockskyEnabled
                    }

                    ScrobblerTextField(
                        value = rockskyHandle,
                        onValueChange = { rockskyHandle = it },
                        label = stringResource(R.string.rocksky_handle),
                        placeholder = "alice.bsky.social",
                        modifier = Modifier.fillMaxWidth(),
                        isPassword = false,
                    )

                    ScrobblerTextField(
                        value = rockskyAppPassword,
                        onValueChange = { rockskyAppPassword = it },
                        label = stringResource(R.string.rocksky_app_password),
                        placeholder = "••••••••",
                        modifier = Modifier.fillMaxWidth(),
                        isPassword = true,
                    )

                    Column(
                        modifier = Modifier.fillMaxWidth().padding(horizontal = 10.dp, vertical = 8.dp),
                    ) {
                        // Drive status and button availability from Compose state so login and
                        // logout both stay visible and update immediately after either action.
                        val isAuthenticated = rockskyAuthenticated
                        Text(
                            text = stringResource(
                                if (isAuthenticated) R.string.rocksky_authenticated else R.string.rocksky_not_authenticated,
                            ),
                            style = MaterialTheme.typography.bodySmall,
                            color = if (isAuthenticated) {
                                MaterialTheme.colorScheme.onSurfaceVariant
                            } else {
                                MaterialTheme.colorScheme.error
                            },
                            modifier = Modifier.fillMaxWidth().padding(bottom = 4.dp),
                        )
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                        ) {
                            TextButton(
                                onClick = {
                                    if (rockskyHandle.isBlank() || rockskyAppPassword.isBlank()) {
                                        Toast.makeText(
                                            context,
                                            rockskyEnterCredentialsText,
                                            Toast.LENGTH_SHORT,
                                        ).show()
                                    } else {
                                        scope.launch {
                                            try {
                                                val resolved = rockskyScrobbleClient.resolveHandle(rockskyHandle)
                                                val session = rockskyScrobbleClient.createSession(
                                                    pdsUrl = resolved.pdsUrl,
                                                    did = resolved.did,
                                                    appPassword = rockskyAppPassword,
                                                )
                                                Prefs[Prefs.ROCKSKY_HANDLE] = resolved.handle
                                                Prefs[Prefs.ROCKSKY_DID] = resolved.did
                                                Prefs[Prefs.ROCKSKY_PDS_URL] = resolved.pdsUrl
                                                Prefs[Prefs.ROCKSKY_SESSION_TOKEN] = session.accessJwt
                                                Prefs[Prefs.ROCKSKY_REFRESH_TOKEN] = session.refreshJwt
                                                Prefs[Prefs.ROCKSKY_ENABLED] = true
                                                ScrobblerService.enableAndStart(context)
                                                rockskyHandle = resolved.handle
                                                rockskyAppPassword = ""
                                                rockskyEnabled = true
                                                rockskyAuthenticated = true
                                                Toast.makeText(
                                                    context,
                                                    rockskyLoggedInText,
                                                    Toast.LENGTH_SHORT,
                                                ).show()
                                            } catch (e: Exception) {
                                                Toast.makeText(
                                                    context,
                                                    "$rockskyLoginFailedText: ${e.message}",
                                                    Toast.LENGTH_LONG,
                                                ).show()
                                            }
                                        }
                                    }
                                },
                            ) {
                                Text(text = stringResource(R.string.rocksky_login))
                            }
                            TextButton(
                                onClick = {
                                    // Clear all AT Protocol session state and disable the provider
                                    // so ScrobblerController stops dispatching until re-login.
                                    Prefs[Prefs.ROCKSKY_SESSION_TOKEN] = ""
                                    Prefs[Prefs.ROCKSKY_REFRESH_TOKEN] = ""
                                    Prefs[Prefs.ROCKSKY_HANDLE] = ""
                                    Prefs[Prefs.ROCKSKY_DID] = ""
                                    Prefs[Prefs.ROCKSKY_PDS_URL] = ""
                                    Prefs[Prefs.ROCKSKY_ENABLED] = false
                                    rockskyAppPassword = ""
                                    rockskyHandle = ""
                                    rockskyEnabled = false
                                    rockskyAuthenticated = false
                                },
                            ) {
                                Text(text = stringResource(R.string.rocksky_logout))
                            }
                        }
                    }

                    Text(
                        text = stringResource(R.string.rocksky_app_password_desc),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.padding(vertical = 4.dp),
                    )
                }
            },
        )
    }

    // ── Maloja settings dialog ───────────────────────────────────────────
    if (showMalojaDialog) {
        FrostedAlertDialog(
            onDismissRequest = { showMalojaDialog = false },
            confirmButton = {
                TextButton(onClick = {
                    Prefs[Prefs.MALOJA_BASE_URL] = malojaBaseUrl
                    Prefs[Prefs.MALOJA_API_KEY] = malojaApiKey
                    Prefs[Prefs.MALOJA_ENABLED] = malojaEnabled
                    ScrobblerService.enableAndStart(context)
                    showMalojaDialog = false
                }) {
                    Text(stringResource(R.string.save))
                }
            },
            title = { Text(stringResource(R.string.maloja_settings_title)) },
            text = {
                Column {
                    Spacer(modifier = Modifier.height(8.dp))

                    PreferenceSwitch(
                        title = stringResource(id = R.string.maloja_enabled),
                        isChecked = malojaEnabled,
                    ) {
                        malojaEnabled = !malojaEnabled
                    }

                    ScrobblerTextField(
                        value = malojaBaseUrl,
                        onValueChange = { malojaBaseUrl = it },
                        label = stringResource(R.string.maloja_base_url),
                        placeholder = "https://maloja.example.com",
                        modifier = Modifier.fillMaxWidth(),
                        isPassword = false,
                    )

                    ScrobblerTextField(
                        value = malojaApiKey,
                        onValueChange = { malojaApiKey = it },
                        label = stringResource(R.string.maloja_api_key),
                        placeholder = "••••••••",
                        modifier = Modifier.fillMaxWidth(),
                        isPassword = false,
                    )

                    Column(
                        modifier = Modifier.fillMaxWidth().padding(horizontal = 10.dp, vertical = 8.dp),
                    ) {
                        val isAuthenticated = malojaAuthenticated
                        Text(
                            text = stringResource(
                                if (isAuthenticated) R.string.maloja_authenticated else R.string.maloja_not_authenticated,
                            ),
                            style = MaterialTheme.typography.bodySmall,
                            color = if (isAuthenticated) {
                                MaterialTheme.colorScheme.onSurfaceVariant
                            } else {
                                MaterialTheme.colorScheme.error
                            },
                            modifier = Modifier.fillMaxWidth().padding(bottom = 4.dp),
                        )
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                        ) {
                            TextButton(
                                onClick = {
                                    if (malojaBaseUrl.isBlank() || malojaApiKey.isBlank()) {
                                        Toast.makeText(
                                            context,
                                            scrobblerEnterCredentialsText,
                                            Toast.LENGTH_SHORT,
                                        ).show()
                                    } else {
                                        // Store the encrypted API key and enable Maloja scrobbling.
                                        Prefs[Prefs.MALOJA_BASE_URL] = malojaBaseUrl.trim()
                                        Prefs[Prefs.MALOJA_API_KEY] = malojaApiKey.trim()
                                        Prefs[Prefs.MALOJA_ENABLED] = true
                                        ScrobblerService.enableAndStart(context)
                                        malojaEnabled = true
                                        malojaAuthenticated = true
                                    }
                                },
                            ) {
                                Text(text = stringResource(R.string.lastfm_login))
                            }
                            TextButton(
                                onClick = {
                                    // Remove the encrypted API key and disable Maloja so the
                                    // scrobbler stops sending requests to this instance.
                                    Prefs[Prefs.MALOJA_API_KEY] = ""
                                    Prefs[Prefs.MALOJA_ENABLED] = false
                                    malojaApiKey = ""
                                    malojaEnabled = false
                                    malojaAuthenticated = false
                                },
                            ) {
                                Text(text = stringResource(R.string.lastfm_logout))
                            }
                        }
                        if (!isAuthenticated) {
                            Text(
                                text = stringResource(R.string.maloja_api_key_desc),
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                modifier = Modifier.padding(vertical = 4.dp),
                            )
                        }
                    }
                }
            },
        )
    }

    // ── Pleroma settings dialog ──────────────────────────────────────────
    if (showPleromaDialog) {
        FrostedAlertDialog(
            onDismissRequest = { showPleromaDialog = false },
            confirmButton = {
                TextButton(onClick = {
                    Prefs[Prefs.PLEROMA_BASE_URL] = pleromaBaseUrl
                    Prefs[Prefs.PLEROMA_OAUTH_TOKEN] = pleromaOAuthToken
                    Prefs[Prefs.PLEROMA_ENABLED] = pleromaEnabled
                    ScrobblerService.enableAndStart(context)
                    showPleromaDialog = false
                }) {
                    Text(stringResource(R.string.save))
                }
            },
            title = { Text(stringResource(R.string.pleroma_settings_title)) },
            text = {
                Column {
                    Spacer(modifier = Modifier.height(8.dp))

                    PreferenceSwitch(
                        title = stringResource(id = R.string.pleroma_enabled),
                        isChecked = pleromaEnabled,
                    ) {
                        pleromaEnabled = !pleromaEnabled
                    }

                    Text(
                        text = stringResource(R.string.pleroma_experimental),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.error,
                        modifier = Modifier.padding(bottom = 8.dp),
                    )

                    ScrobblerTextField(
                        value = pleromaBaseUrl,
                        onValueChange = { pleromaBaseUrl = it },
                        label = stringResource(R.string.pleroma_base_url),
                        placeholder = "https://pleroma.social",
                        modifier = Modifier.fillMaxWidth(),
                        isPassword = false,
                    )

                    ScrobblerTextField(
                        value = pleromaOAuthToken,
                        onValueChange = { pleromaOAuthToken = it },
                        label = stringResource(R.string.pleroma_oauth_token),
                        placeholder = "••••••••",
                        modifier = Modifier.fillMaxWidth(),
                        isPassword = false,
                    )

                    Column(
                        modifier = Modifier.fillMaxWidth().padding(horizontal = 10.dp, vertical = 8.dp),
                    ) {
                        val isAuthenticated = pleromaAuthenticated
                        Text(
                            text = stringResource(
                                if (isAuthenticated) R.string.pleroma_authenticated else R.string.pleroma_not_authenticated,
                            ),
                            style = MaterialTheme.typography.bodySmall,
                            color = if (isAuthenticated) {
                                MaterialTheme.colorScheme.onSurfaceVariant
                            } else {
                                MaterialTheme.colorScheme.error
                            },
                            modifier = Modifier.fillMaxWidth().padding(bottom = 4.dp),
                        )
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                        ) {
                            TextButton(
                                onClick = {
                                    if (pleromaBaseUrl.isBlank() || pleromaOAuthToken.isBlank()) {
                                        Toast.makeText(
                                            context,
                                            scrobblerEnterCredentialsText,
                                            Toast.LENGTH_SHORT,
                                        ).show()
                                    } else {
                                        // Store the encrypted OAuth token and enable Pleroma scrobbling.
                                        Prefs[Prefs.PLEROMA_BASE_URL] = pleromaBaseUrl.trim()
                                        Prefs[Prefs.PLEROMA_OAUTH_TOKEN] = pleromaOAuthToken.trim()
                                        Prefs[Prefs.PLEROMA_ENABLED] = true
                                        ScrobblerService.enableAndStart(context)
                                        pleromaEnabled = true
                                        pleromaAuthenticated = true
                                    }
                                },
                            ) {
                                Text(text = stringResource(R.string.lastfm_login))
                            }
                            TextButton(
                                onClick = {
                                    // Remove the encrypted OAuth token and disable Pleroma so
                                    // the scrobbler stops sending requests to this instance.
                                    Prefs[Prefs.PLEROMA_OAUTH_TOKEN] = ""
                                    Prefs[Prefs.PLEROMA_ENABLED] = false
                                    pleromaOAuthToken = ""
                                    pleromaEnabled = false
                                    pleromaAuthenticated = false
                                },
                            ) {
                                Text(text = stringResource(R.string.lastfm_logout))
                            }
                        }
                    }
                }
            },
        )
    }
}

/**
 * Renders a preview for a Discord asset key or a plain image URL so large/small cover
 * settings visibly confirm the chosen image instead of showing only text.
 *
 * Supports:
 * - `http(s)://...` image URLs
 * - `mp:attachments/<channel>/<attachment>/<file>?signature` -> Discord CDN URL
 * - `app-assets/<key>` and bare asset ids -> Discord app-assets URL
 * Signed `mp:external/...` keys cannot be resolved locally, so they are not previewed.
 */
@Composable
private fun CoverArtPreview(value: String, testTag: String) {
    val previewUrl = remember(value) { coverArtPreviewUrl(value) }
    AnimatedVisibility(visible = previewUrl != null) {
        AsyncImage(
            model = previewUrl,
            contentDescription = null,
            modifier = Modifier
                .testTag(testTag)
                .padding(horizontal = 16.dp, vertical = 8.dp)
                .size(200.dp)
                .clip(RoundedCornerShape(8.dp)),
            error = rememberVectorPainter(ImageVector.vectorResource(R.drawable.ic_broken_image)),
        )
    }
}

/** Maps a stored Discord asset key or image URL to a renderable preview URL. */
private fun coverArtPreviewUrl(raw: String?): String? {
    val value = raw?.trim()?.takeIf { it.isNotEmpty() } ?: return null
    if (value.startsWith("http://", ignoreCase = true) || value.startsWith("https://", ignoreCase = true)) {
        return value
    }
    val asset = value.removePrefix("mp:")
    return when {
        asset.startsWith("attachments/", ignoreCase = true) -> {
            val path = asset.substringAfter("attachments/").substringBefore('?')
            if (path.isBlank()) null else "https://cdn.discordapp.com/attachments/$path"
        }
        asset.startsWith("external/", ignoreCase = true) -> null
        else -> "https://cdn.discordapp.com/app-assets/$asset"
    }
}
