/*
 *
 *  ******************************************************************
 *  *  * Copyright (C) 2022
 *  *  * DiscordLoginButton.kt is part of Kizzy
 *  *  *  and can not be copied and/or distributed without the express
 *  *  * permission of yzziK(Vaibhav)
 *  *  *****************************************************************
 *
 *
 */

package com.himyjan.kizzy.feature_profile.ui.component

import android.app.Activity
import android.content.Context
import android.content.ContextWrapper
import android.telephony.TelephonyManager
import androidx.annotation.DrawableRes
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import com.himyjan.kizzy.ui.frosted.components.FrostedAlertDialog
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.ElevatedButton
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import com.himyjan.kizzy.resources.R
import com.himyjan.kizzy.ui.theme.DISCORD_GREY
import java.util.Locale

private val NON_ACCESSIBLE_COUNTRIES = listOf("TR", "RU")

/**
 * Reusable Discord login button with regional VPN notice dialog support.
 *
 * @param onClick Invoked when the user clicks the button (or confirms the VPN dialog).
 * @param enabled Controls whether the button is rendered.
 * @param text Button label; defaults to [R.string.login_with_discord_gateway].
 * @param modifier Optional [Modifier] applied to the [ElevatedButton].
 * @param iconRes Drawable resource ID for the leading icon, or `null` to omit the icon.
 * @param containerColor Background color of the button.
 */
@Composable
internal fun DiscordLoginButton(
    onClick: () -> Unit,
    enabled: Boolean,
    text: String = stringResource(id = R.string.login_with_discord_gateway),
    modifier: Modifier = Modifier,
    @DrawableRes iconRes: Int? = R.drawable.ic_discord,
    containerColor: Color = DISCORD_GREY,
) {
    val context = LocalContext.current
    val isRestrictedCountry = remember(context) {
        getUserCountry(context) in NON_ACCESSIBLE_COUNTRIES
    }
    var showVpnDialog by remember { mutableStateOf(false) }

    LaunchedEffect(isRestrictedCountry) {
        if (isRestrictedCountry) {
            showVpnDialog = true
        }
    }

    if (showVpnDialog) {
        FrostedAlertDialog(
            onDismissRequest = { showVpnDialog = false },
            confirmButton = {
                TextButton(onClick = {
                    showVpnDialog = false
                    onClick()
                }) {
                    Text(stringResource(R.string.confirm))
                }
            },
            dismissButton = {
                TextButton(onClick = {
                    showVpnDialog = false
                    context.findActivity()?.finish()
                }) {
                    Text(stringResource(R.string.exit))
                }
            },
            text = {
                Text(stringResource(R.string.use_a_vpn_desc))
            }
        )
    }

    if (enabled) {
        ElevatedButton(
            onClick = {
                if (isRestrictedCountry) {
                    showVpnDialog = true
                } else {
                    onClick()
                }
            },
            modifier = modifier,
            colors = ButtonDefaults.elevatedButtonColors(
                containerColor = containerColor,
                contentColor = Color.White.copy(alpha = 0.8f)
            ),
            shape = RoundedCornerShape(12.dp)
        ) {
            if (iconRes != null) {
                Icon(
                    painter = painterResource(id = iconRes),
                    tint = Color.Unspecified,
                    contentDescription = text,
                    modifier = Modifier.padding(end = 5.dp)
                )
            }
            Text(text = text)
        }
    }
}

internal tailrec fun Context.findActivity(): Activity? = when (this) {
    is Activity -> this
    is ContextWrapper -> baseContext.findActivity()
    else -> null
}

private fun getUserCountry(context: Context): String {
    val tm = context.getSystemService(Context.TELEPHONY_SERVICE) as? TelephonyManager
    val country = tm?.networkCountryIso
    return if (country.isNullOrEmpty()) {
        Locale.getDefault().country.uppercase(Locale.ROOT)
    } else {
        country.uppercase(Locale.ROOT)
    }
}