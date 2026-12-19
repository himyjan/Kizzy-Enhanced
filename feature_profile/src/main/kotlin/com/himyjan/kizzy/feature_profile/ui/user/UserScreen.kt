package com.himyjan.kizzy.feature_profile.ui.user

import kizzy.gateway.DiscordWebSocketImpl

import android.app.Activity
import android.content.Context
import android.content.Intent
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.ActivityResultLauncher
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import com.himyjan.kizzy.ui.frosted.components.FrostedAlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.ElevatedButton
import androidx.compose.material3.Checkbox
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.res.vectorResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.tooling.preview.Preview
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.himyjan.kizzy.domain.model.rpc.RpcConfig
import com.himyjan.kizzy.domain.model.user.User
import com.himyjan.kizzy.data.rpc.Constants
import com.himyjan.kizzy.resources.R
import com.himyjan.kizzy.feature_profile.fetchDiscordUser
import com.himyjan.kizzy.feature_profile.fetchDiscordUserProfile
import com.himyjan.kizzy.feature_profile.fetchUserInfo
import com.himyjan.kizzy.feature_profile.persistDiscordUser
import com.himyjan.kizzy.feature_profile.ui.component.DiscordLoginButton
import com.himyjan.kizzy.feature_profile.ui.component.ProfileCard
import com.himyjan.kizzy.feature_profile.ui.component.ProfileNetworkError
import com.himyjan.kizzy.feature_profile.ui.component.findActivity
import com.himyjan.kizzy.feature_settings.rpc_settings.DiscordOAuth2Auth
import com.himyjan.kizzy.feature_settings.rpc_settings.WebViewActivity
import com.himyjan.kizzy.feature_settings.rpc_settings.LocalRpcEntryPoint
import com.himyjan.kizzy.feature_rpc_base.RpcManager
import dagger.hilt.android.EntryPointAccessors
import com.himyjan.kizzy.preference.Prefs
import com.himyjan.kizzy.ui.components.BackButton
import com.himyjan.kizzy.ui.components.dialog.SingleChoiceItem
import com.himyjan.kizzy.ui.components.shimmer.AnimatedShimmer
import com.himyjan.kizzy.ui.components.shimmer.ShimmerProfileCard
import com.himyjan.kizzy.ui.theme.DISCORD_LOGOUT_RED
import android.util.Log
import androidx.compose.foundation.text.input.TextFieldLineLimits
import androidx.compose.foundation.text.input.rememberTextFieldState
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch

/*
 *
 *  ******************************************************************
 *  *  * Copyright (C) 2022
 *  *  * UserScreen.kt is part of Kizzy
 *  *  *  and can not be copied and/or distributed without the express
 *  *  * permission of yzziK(Vaibhav)
 *  *  *****************************************************************
 *
 *
 */

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun UserScreen(
    state: UserState,
    onBackPressed: () -> Unit,
    onLogout: (Context, Boolean) -> Unit,
    onNavigateToRpcPreview: (String?) -> Unit = { _ -> },
    onRefreshUser: () -> Unit = {},
    authTabLauncher: ActivityResultLauncher<Intent>? = null,
    webViewLauncher: ActivityResultLauncher<Intent>? = null,
    onBindAuthTabCallback: (((Int, Intent?) -> Unit) -> Unit)? = null,
    onStartLocalLogin: suspend () -> Unit = {},
) {
    val ctx = LocalContext.current
    fun dropStaleSessions(forceRemoteReset: Boolean) {
        EntryPointAccessors.fromApplication(
            ctx.applicationContext,
            LocalRpcEntryPoint::class.java,
        ).multiRpcManager().dropSessionsForStaleTransport(forceRemoteReset = forceRemoteReset)
    }
    val activity = ctx.findActivity()
    val scope = rememberCoroutineScope()
    var showLogoutDialog by remember { mutableStateOf(false) }
    var showConnectionMethodDialog by remember { mutableStateOf(false) }
    var clearScrobblingOnLogout by remember { mutableStateOf(false) }
    var profileConnectionMethod by remember {
        mutableStateOf(
            Prefs[Prefs.RPC_CONNECTION_METHOD, Prefs.RPC_CONNECTION_METHOD_OAUTH2],
        )
    }
    var oauth2Error by remember { mutableStateOf("") }
    var isOAuth2Authorizing by remember { mutableStateOf(false) }
    var gatewayError by remember { mutableStateOf("") }
    var isGatewayAuthorizing by remember { mutableStateOf(false) }
    var localLoginError by remember { mutableStateOf("") }
    var isLocalAuthorizing by remember { mutableStateOf(false) }

    val discordAuth = remember(ctx, authTabLauncher) {
        DiscordOAuth2Auth(context = ctx, authTabLauncher = authTabLauncher)
    }

    DisposableEffect(discordAuth, onBindAuthTabCallback) {
        onBindAuthTabCallback?.invoke { resultCode, callbackIntent ->
            discordAuth.onActivityResult(resultCode, callbackIntent)
        }
        onDispose { onBindAuthTabCallback?.invoke { _, _ -> } }
    }

    // Handle Gateway WebView login result (Discord token extracted via JS hooks from cookies/localStorage)
    val gatewayLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) { result ->
        if (!ENABLE_GATEWAY_RPC) return@rememberLauncherForActivityResult
        if (result.resultCode != Activity.RESULT_OK) {
            gatewayError = "Gateway login cancelled"
            isGatewayAuthorizing = false
            return@rememberLauncherForActivityResult
        }
        val token = result.data?.getStringExtra("discord_token")
        if (token.isNullOrBlank()) {
            gatewayError = "Missing Discord token from WebView login"
            isGatewayAuthorizing = false
            return@rememberLauncherForActivityResult
        }
        Log.d("GatewayLogin", "Discord token received via WebView JS hooks")
        scope.launch {
            try {
                // WebView Gateway login yields the raw account token (not an OAuth2
                // token); keep it in its own encrypted key so OAuth2 stays untouched.
                Prefs[Prefs.GATEWAY_USER_TOKEN] = token
                DiscordWebSocketImpl.clearAuthLatchForMethodSwitch()
                Prefs.remove(Prefs.DISCORD_OAUTH2_ACCESS_TOKEN)
                Prefs[Prefs.RPC_CONNECTION_METHOD] = Prefs.RPC_CONNECTION_METHOD_GATEWAY
                dropStaleSessions(forceRemoteReset = true)
                Prefs[Prefs.IS_FIRST_LAUNCHED] = false
                val user = fetchDiscordUser(token)
                if (user != null) {
                    val profileBio = fetchDiscordUserProfile(token)
                    persistDiscordUser(
                        user.copy(bio = profileBio?.takeIf { it.isNotBlank() } ?: user.bio)
                    )
                    onRefreshUser()
                } else {
                    gatewayError = "Failed to load user profile"
                }
                // Restore regardless of the profile fetch: the token is already stored, and
                // presence must move to the new Gateway transport even on a network hiccup.
                RpcManager.getInstance(ctx.applicationContext).restoreRpcAfterLogin()
            } catch (e: Exception) {
                gatewayError = "Gateway login failed: ${e.message ?: "Unknown error"}"
            } finally {
                isGatewayAuthorizing = false
            }
        }
    }

    fun startOAuth2() {
        oauth2Error = ""
        val hostActivity = activity
        if (hostActivity == null) {
            oauth2Error = "Unable to launch authorization from current context"
            return
        }
        isOAuth2Authorizing = true
        scope.launch {
            try {
                val result = discordAuth.authorize(hostActivity)
                Prefs[Prefs.DISCORD_OAUTH2_ACCESS_TOKEN] = result.accessToken
                Prefs[Prefs.RPC_CONNECTION_METHOD] = Prefs.RPC_CONNECTION_METHOD_OAUTH2
                dropStaleSessions(forceRemoteReset = true)
                Prefs.remove(Prefs.LOCAL_DISCORD_LOGGED_IN)
                // Mark identity as established so OAuth login doesn't route to Setup on cold launch.
                Prefs[Prefs.IS_FIRST_LAUNCHED] = false
                if (result.refreshToken.isNotEmpty()) {
                    Prefs[Prefs.DISCORD_OAUTH2_REFRESH_TOKEN] = result.refreshToken
                }
                if (result.expiresInSec > 0) {
                    Prefs[Prefs.DISCORD_OAUTH2_EXPIRES_AT] =
                        System.currentTimeMillis() + result.expiresInSec * 1000
                }
                val user = fetchDiscordUser(result.accessToken)
                if (user != null) {
                    val profileBio = fetchDiscordUserProfile(result.accessToken)
                    persistDiscordUser(
                        user.copy(bio = profileBio?.takeIf { it.isNotBlank() } ?: user.bio)
                    )
                    onRefreshUser()
                } else {
                    oauth2Error = "Failed to load user profile"
                }
                // Restore regardless of the profile fetch: the token is already stored, and
                // presence must move to the new OAuth2 transport even on a network hiccup.
                RpcManager.getInstance(ctx.applicationContext).restoreRpcAfterLogin()
            } catch (e: DiscordOAuth2Auth.DiscordOAuth2Exception) {
                oauth2Error = e.message ?: "Authorization failed"
            } catch (e: Exception) {
                oauth2Error = "Unexpected error: ${e.message ?: "Unknown error"}"
            } finally {
                isOAuth2Authorizing = false
            }
        }
    }

    fun startGatewayLogin() {
        if (!ENABLE_GATEWAY_RPC) return
        gatewayError = ""
        val hostActivity = activity
        if (hostActivity == null) {
            gatewayError = "Unable to launch gateway login from current context"
            return
        }
        isGatewayAuthorizing = true
        val intent = Intent(hostActivity, WebViewActivity::class.java)
            .putExtra("url", "https://discord.com/login")
        gatewayLauncher.launch(intent)
    }

    /**
     * Starts local Discord RPC login via [onStartLocalLogin].
     *
     * The connection is established by [UserViewModel.startLocalLogin] through
     * [MultiRpcManager], which creates a token-free [LocalDiscordWebSocket] session
     * when RPC_CONNECTION_METHOD == local. Presence updates from MediaRpcService /
     * ManualRpcService / etc. flow through the same session once media is detected.
     */
    fun startLocalLogin() {
        localLoginError = ""
        if (activity == null) {
            localLoginError = "Unable to launch local Discord login from current context"
            return
        }

        isLocalAuthorizing = true
        scope.launch {
            try {
                onStartLocalLogin()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.w("LocalDiscordLogin", "Local Discord login failed: ${e.message}")
                localLoginError = e.message ?: "Local Discord login failed"
                Prefs[Prefs.RPC_CONNECTION_METHOD] = Prefs.RPC_CONNECTION_METHOD_OAUTH2
                dropStaleSessions(forceRemoteReset = true)
                Prefs.remove(Prefs.LOCAL_DISCORD_LOGGED_IN)
            } finally {
                isLocalAuthorizing = false
            }
        }
    }

    /**
     * Switches the Discord connection method from the profile page. Mirrors the settings
     * screen behavior: persist the choice, drop stale transports, and (re)build active RPC
     * sessions on the newly selected transport. A fresh login is only launched when no
     * usable credential for the target method is stored.
     */
    fun switchConnectionMethod(method: String) {
        showConnectionMethodDialog = false
        profileConnectionMethod = method
        Prefs[Prefs.RPC_CONNECTION_METHOD] = method
        when (method) {
            Prefs.RPC_CONNECTION_METHOD_GATEWAY -> {
                dropStaleSessions(forceRemoteReset = true)
                val hasToken = Prefs[Prefs.GATEWAY_USER_TOKEN, ""].trim().isNotBlank() ||
                    Prefs[Prefs.TOKEN, ""].trim().isNotBlank()
                if (!hasToken) startGatewayLogin()
                else RpcManager.getInstance(ctx.applicationContext).rebuildActiveRpcSessions()
            }
            Prefs.RPC_CONNECTION_METHOD_OAUTH2 -> {
                dropStaleSessions(forceRemoteReset = true)
                scope.launch {
                    Prefs.remove(Prefs.LOCAL_DISCORD_LOGGED_IN)
                    RpcManager.getInstance(ctx.applicationContext).rebuildActiveRpcSessions()
                }
            }
            Prefs.RPC_CONNECTION_METHOD_LOCAL -> {
                dropStaleSessions(forceRemoteReset = false)
                scope.launch { startLocalLogin() }
            }
        }
    }

    val sureMessage = stringResource(R.string.are_you_sure)
    val yesLabel = stringResource(R.string.yes)
    val cancelLabel = stringResource(android.R.string.cancel)
    val logoutLabel = stringResource(R.string.logout)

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
                            selected = profileConnectionMethod == Prefs.RPC_CONNECTION_METHOD_GATEWAY,
                        ) { switchConnectionMethod(Prefs.RPC_CONNECTION_METHOD_GATEWAY) }
                    }
                    SingleChoiceItem(
                        text = stringResource(R.string.rpc_connection_method_oauth2),
                        selected = profileConnectionMethod == Prefs.RPC_CONNECTION_METHOD_OAUTH2,
                    ) { switchConnectionMethod(Prefs.RPC_CONNECTION_METHOD_OAUTH2) }
                    SingleChoiceItem(
                        text = stringResource(R.string.rpc_connection_method_local),
                        selected = profileConnectionMethod == Prefs.RPC_CONNECTION_METHOD_LOCAL,
                    ) { switchConnectionMethod(Prefs.RPC_CONNECTION_METHOD_LOCAL) }
                }
            },
        )
    }

    if (showLogoutDialog) {
        FrostedAlertDialog(
            onDismissRequest = {
                showLogoutDialog = false
                clearScrobblingOnLogout = false
            },
            containerColor = MaterialTheme.colorScheme.surfaceContainerHigh,
            shape = RoundedCornerShape(24.dp),
            icon = {
                Icon(
                    imageVector = ImageVector.vectorResource(R.drawable.ic_logout),
                    contentDescription = null,
                    tint = DISCORD_LOGOUT_RED,
                    modifier = Modifier.size(28.dp),
                )
            },
            title = {
                Text(
                    text = logoutLabel,
                    fontSize = 20.sp,
                    fontWeight = FontWeight.Bold,
                    color = MaterialTheme.colorScheme.onSurface,
                )
            },
            text = {
                Column {
                    Text(
                        text = sureMessage,
                        fontSize = 16.sp,
                        lineHeight = 22.sp,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    Spacer(modifier = Modifier.height(12.dp))
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Checkbox(
                            checked = clearScrobblingOnLogout,
                            onCheckedChange = { clearScrobblingOnLogout = it },
                        )
                        Text(
                            text = stringResource(R.string.logout_clear_scrobbling),
                            fontSize = 14.sp,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                }
            },
            confirmButton = {
                Button(
                    onClick = {
                        showLogoutDialog = false
                        onLogout(ctx, clearScrobblingOnLogout)
                        clearScrobblingOnLogout = false
                    },
                    colors = ButtonDefaults.buttonColors(
                        containerColor = DISCORD_LOGOUT_RED,
                        contentColor = Color.White,
                    ),
                    shape = RoundedCornerShape(12.dp),
                ) {
                    Text(
                        text = yesLabel,
                        fontWeight = FontWeight.SemiBold,
                    )
                }
            },
            dismissButton = {
                TextButton(
                    onClick = {
                        showLogoutDialog = false
                        clearScrobblingOnLogout = false
                    },
                    shape = RoundedCornerShape(12.dp),
                ) {
                    Text(
                        text = cancelLabel,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            },
        )
    }

    // Scaffold with Edge-to-Edge layout, top bar, and safe padding values.
    Scaffold(
        containerColor = MaterialTheme.colorScheme.background,
        modifier = Modifier.fillMaxSize(),
        topBar = {
            TopAppBar(
                title = { },
                colors = TopAppBarDefaults.topAppBarColors(containerColor = MaterialTheme.colorScheme.background),
                navigationIcon = { BackButton { onBackPressed() } },
            )
        },
    ) { paddingValues ->
        Box(
            modifier = Modifier
                .padding(paddingValues)
                .imePadding()
                .fillMaxSize(),
            contentAlignment = Alignment.Center
        ) {
            when (state) {
                is UserState.Error -> {
                    Column(
                        modifier = Modifier
                            .fillMaxSize()
                            .verticalScroll(rememberScrollState()),
                        horizontalAlignment = Alignment.CenterHorizontally,
                    ) {
                        if (state.error.isNotBlank()) {
                            ProfileNetworkError(error = state.error)
                        }
                        if (state.user != null) {
                            ProfileCard(
                                user = state.user,
                                rpcConfigs = state.rpcConfigs,
                                onAvatarClick = {
                                    onNavigateToRpcPreview(state.rpcConfigs.firstOrNull()?.instanceId)
                                }
                            )
                        }
                        Spacer(Modifier.height(24.dp))
                        Column(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalAlignment = Alignment.CenterHorizontally,
                        ) {
                            DiscordLoginButton(
                                text = stringResource(R.string.login_with_discord_oauth2),
                                onClick = { startOAuth2() },
                                enabled = !isOAuth2Authorizing && !isGatewayAuthorizing && !isLocalAuthorizing,
                            )
                            Spacer(Modifier.height(4.dp))
                            Text(
                                text = stringResource(R.string.login_with_discord_oauth2_desc),
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                            if (oauth2Error.isNotBlank()) {
                                Spacer(Modifier.height(8.dp))
                                Text(text = oauth2Error, color = MaterialTheme.colorScheme.error)
                            }
                            if (ENABLE_GATEWAY_RPC) {
                                DiscordLoginButton(
                                    text = stringResource(R.string.login_with_discord_gateway),
                                    onClick = { startGatewayLogin() },
                                    enabled = !isOAuth2Authorizing && !isGatewayAuthorizing && !isLocalAuthorizing,
                                )
                                Spacer(Modifier.height(4.dp))
                                Text(
                                    text = stringResource(R.string.login_with_discord_gateway_desc),
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                                if (gatewayError.isNotBlank()) {
                                    Spacer(Modifier.height(8.dp))
                                    Text(text = gatewayError, color = MaterialTheme.colorScheme.error)
                                }
                            }
                            Spacer(Modifier.height(16.dp))
                            ElevatedButton(
                                onClick = { scope.launch { startLocalLogin() } },
                                enabled = !isOAuth2Authorizing && !isGatewayAuthorizing && !isLocalAuthorizing,
                                colors = ButtonDefaults.elevatedButtonColors(
                                    containerColor = MaterialTheme.colorScheme.primaryContainer,
                                    contentColor = MaterialTheme.colorScheme.onPrimaryContainer,
                                ),
                                shape = RoundedCornerShape(12.dp),
                                modifier = Modifier.fillMaxWidth(),
                            ) {
                                Text(
                                    text = if (isLocalAuthorizing) "Connecting..." else stringResource(
                                        id = R.string.login_with_local_discord_app
                                    ),
                                )
                            }
                            Spacer(Modifier.height(4.dp))
                            Text(
                                text = stringResource(R.string.login_with_local_discord_app_desc),
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                            if (localLoginError.isNotBlank()) {
                                Spacer(Modifier.height(8.dp))
                                Text(text = localLoginError, color = MaterialTheme.colorScheme.error)
                            }
                        }
                        Spacer(Modifier.height(16.dp))
                        TokenLoginSection(
                            onLoginSuccess = onRefreshUser,
                            onDropStaleSessions = ::dropStaleSessions,
                        )
                        Spacer(Modifier.height(24.dp))
                    }
                }

                UserState.Loading -> {
                    AnimatedShimmer {
                        ShimmerProfileCard(brush = it)
                    }
                }

                is UserState.LoadingCompleted -> {
                    Column(
                        modifier = Modifier
                            .fillMaxSize()
                            .verticalScroll(rememberScrollState()),
                    ) {
                        ProfileCard(
                            user = state.user,
                            rpcConfigs = state.rpcConfigs,
                            onAvatarClick = {
                                onNavigateToRpcPreview(state.rpcConfigs.firstOrNull()?.instanceId)
                            }
                        )

                        Spacer(Modifier.height(16.dp))
                        Column(
                            modifier = Modifier
                                .padding(horizontal = 16.dp)
                                .fillMaxWidth()
                                .clip(RoundedCornerShape(12.dp))
                                .background(MaterialTheme.colorScheme.surfaceVariant),
                        ) {
                            MenuRow(
                                icon = ImageVector.vectorResource(R.drawable.ic_play_arrow),
                                label = stringResource(R.string.profile_open_rpc_preview),
                                onClick = {
                                    onNavigateToRpcPreview(state.rpcConfigs.firstOrNull()?.instanceId)
                                },
                            )
                            MenuDivider()
                            MenuRow(
                                icon = ImageVector.vectorResource(R.drawable.ic_app_settings_alt),
                                label = stringResource(R.string.rpc_connection_method),
                                onClick = { showConnectionMethodDialog = true },
                            )
                            MenuDivider()
                            MenuRow(
                                icon = ImageVector.vectorResource(R.drawable.ic_logout),
                                label = logoutLabel,
                                contentColor = DISCORD_LOGOUT_RED,
                                onClick = { showLogoutDialog = true },
                            )
                        }
                        Spacer(Modifier.height(24.dp))
                    }
                }
            }
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun TokenLoginSection(
    onLoginSuccess: () -> Unit = {},
    onDropStaleSessions: (Boolean) -> Unit = {},
) {
    val ctx = LocalContext.current
    // State-based text field state replaces mutableStateOf(String) for OutlinedTextField(state = ...).
    val tokenState = rememberTextFieldState()
    var isSubmitting by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf("") }
    val scope = rememberCoroutineScope()

    Column(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 24.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        Text(
            text = "Or paste your Discord account token:",
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        Spacer(Modifier.height(8.dp))
        OutlinedTextField(
            state = tokenState,
            label = { Text("Account Token") },
            placeholder = { Text("Paste your Discord account token here") },
            // TextFieldLineLimits.SingleLine replaces singleLine = true and maxLines = 1.
            lineLimits = TextFieldLineLimits.SingleLine,
            modifier = Modifier.fillMaxWidth(),
        )
        Spacer(Modifier.height(8.dp))
        Button(
            onClick = {
                val value = tokenState.text.toString().trim()
                if (value.isBlank()) {
                    error = "Please paste a valid Discord account token"
                    return@Button
                }
                error = ""
                isSubmitting = true
                scope.launch {
                    Prefs[Prefs.GATEWAY_USER_TOKEN] = value
                    val user = fetchDiscordUser(value)
                    if (user == null) {
                        Prefs.remove(Prefs.GATEWAY_USER_TOKEN)
                        DiscordWebSocketImpl.clearAuthLatchForMethodSwitch()
                        error = "Invalid token or network error"
                    } else {
                        val bio = fetchDiscordUserProfile(value)
                        val gatewayUser = fetchUserInfo(value, timeoutMs = 6_000L)
                        // Match WebView Gateway login behavior: store raw account token in
                        // GATEWAY_USER_TOKEN, clear OAuth2, set GatewayRPC, and refresh/restore RPC.
                        Prefs.remove(Prefs.DISCORD_OAUTH2_ACCESS_TOKEN)
                        Prefs[Prefs.RPC_CONNECTION_METHOD] = Prefs.RPC_CONNECTION_METHOD_GATEWAY
                        onDropStaleSessions(true)
                        Prefs[Prefs.IS_FIRST_LAUNCHED] = false
                        Prefs.remove(Prefs.LOCAL_DISCORD_LOGGED_IN)
                        persistDiscordUser(
                            (gatewayUser ?: user).copy(
                                bio = bio?.takeIf { it.isNotBlank() }
                                    ?: gatewayUser?.bio?.takeIf { it.isNotBlank() }
                                    ?: user.bio
                            )
                        )
                        
                        onLoginSuccess()
                        RpcManager.getInstance(ctx.applicationContext).restoreRpcAfterLogin()
                        error = ""
                    }
                    isSubmitting = false
                }
            },
            enabled = !isSubmitting,
            modifier = Modifier.fillMaxWidth(),
        ) {
            Text(text = if (isSubmitting) "Validating..." else "Login with Token")
        }
        if (error.isNotBlank()) {
            Spacer(Modifier.height(4.dp))
            Text(text = error, color = MaterialTheme.colorScheme.error)
        }
    }
}

@Composable
private fun MenuDivider() {
    Box(
        modifier = Modifier
            .fillMaxWidth()
            .padding(start = 50.dp)
            .height(1.dp)
            .background(MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.15f)),
    )
}

@Composable
private fun MenuRow(
    icon: ImageVector,
    label: String,
    modifier: Modifier = Modifier,
    contentColor: Color = MaterialTheme.colorScheme.onSurface,
    onClick: () -> Unit,
) {
    Row(
        verticalAlignment = Alignment.CenterVertically,
        modifier = modifier
            .fillMaxWidth()
            .clickable { onClick() }
            .padding(horizontal = 16.dp, vertical = 14.dp),
    ) {
        Icon(
            imageVector = icon,
            contentDescription = null,
            tint = contentColor,
            modifier = Modifier.size(20.dp),
        )
        Spacer(Modifier.width(14.dp))
        Text(
            text = label,
            color = contentColor,
            fontSize = 15.sp,
        )
    }
}

val fakeUser = User(
    accentColor = null,
    avatar = null,
    avatarDecoration = null,
    badges = null,
    banner = null,
    bannerColor = null,
    discriminator = "3050",
    id = null,
    publicFlags = null,
    username = "yzziK",
    special = null,
    verified = false,
    nitro = true,
    bio = "Hello 👋"
)

@Preview
@Composable
fun UserScreenPreview() {
    UserScreen(
        state = UserState.Loading,
        onBackPressed = {},
        onLogout = { _, _ -> }
    )
}

@Preview
@Composable
fun UserScreenPreview2() {
    UserScreen(
        state = UserState.Error(
            error = "No Internet Connection",
            user = fakeUser,
            rpcConfigs = listOf(
                RpcConfig(
                    name = "Lo-fi Beats",
                    details = "Chillhop Music",
                    state = "Jazzhop & Chillhop - September 2024",
                    largeImage = "attachments/123456789/album_art.png",
                    smallImage = "attachments/123456789/artist_icon.png",
                    timestampsStart = "30000",
                    timestampsStop = "180000",
                    type = "2",
                    button1 = "Listen on Spotify",
                    button1link = "https://open.spotify.com/track/4iV5W9uYEdYUVa79Axb7Rh",
                    button2 = "View Artist",
                    button2link = "https://open.spotify.com/artist/7dGJo4pcD2V6oG8kP0tJRR"
                )
            )
        ),
        onBackPressed = {},
        onLogout = { _, _ -> }
    )
}

@Preview
@Composable
fun UserScreenPreview3() {
    UserScreen(
        state = UserState.LoadingCompleted(
            user = fakeUser,
            rpcConfigs = listOf(RpcConfig(name = "Kizzy", details = "Using Kizzy"))
        ),
        onBackPressed = {},
        onLogout = { _, _ -> }
    )
}
