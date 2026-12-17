/*
 *
 *  ******************************************************************
 *  *  * Copyright (C) 2022
 *  *  * DarkThemePreferences.kt is part of Kizzy
 *  *  *  and can not be copied and/or distributed without the express
 *  *  * permission of yzziK(Vaibhav)
 *  *  *****************************************************************
 *
 *
 */

package com.himyjan.kizzy.feature_settings.style

import com.himyjan.kizzy.ui.theme.screenTopAppBarColors

import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.LargeTopAppBar
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.material3.rememberTopAppBarState
import androidx.compose.runtime.Composable
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.nestedscroll.nestedScroll
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.res.vectorResource
import androidx.compose.ui.unit.dp
import com.himyjan.kizzy.preference.DarkThemePreference.Companion.FOLLOW_SYSTEM
import com.himyjan.kizzy.preference.DarkThemePreference.Companion.OFF
import com.himyjan.kizzy.preference.DarkThemePreference.Companion.ON
import com.himyjan.kizzy.preference.modifyDarkThemePreference
import com.himyjan.kizzy.resources.R
import com.himyjan.kizzy.ui.components.BackButton
import com.himyjan.kizzy.ui.components.Subtitle
import com.himyjan.kizzy.ui.components.preference.PreferenceSingleChoiceItem
import com.himyjan.kizzy.ui.components.preference.PreferenceSwitch
import com.himyjan.kizzy.ui.theme.LocalDarkTheme

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun DarkThemePreferences(onBackPressed: () -> Unit) {
    val scrollBehavior = TopAppBarDefaults.exitUntilCollapsedScrollBehavior(
        rememberTopAppBarState(),
        canScroll = { true }
    )
    val darkThemePreference = LocalDarkTheme.current
    val isHighContrastModeEnabled = darkThemePreference.isHighContrastModeEnabled
    // Scaffold with Edge-to-Edge layout, top bar, nested scroll, and safe padding values.
    Scaffold(
        modifier = Modifier
            .fillMaxSize()
            .nestedScroll(scrollBehavior.nestedScrollConnection),
        topBar = {
            LargeTopAppBar(
                colors = screenTopAppBarColors(),
                title = {
                    Text(
                        modifier = Modifier.padding(start = 8.dp),
                        text = stringResource(id = R.string.dark_theme),
                    )
                },
                navigationIcon = {
                    BackButton(modifier = Modifier.padding(start = 8.dp)) {
                        onBackPressed()
                    }
                },
                scrollBehavior = scrollBehavior
            )
        },
        content = { paddingValues ->
            // LazyColumn with safe padding values for Edge-to-Edge layout.
            LazyColumn(modifier = Modifier.padding(paddingValues)) {
                item(key = "follow_system") {
                    PreferenceSingleChoiceItem(
                        text = stringResource(R.string.follow_system),
                        selected = darkThemePreference.darkThemeValue == FOLLOW_SYSTEM
                    ) { modifyDarkThemePreference(FOLLOW_SYSTEM) }
                }
                item(key = "dark_theme_on") {
                    PreferenceSingleChoiceItem(
                        text = stringResource(id = R.string.state_on),
                        selected = darkThemePreference.darkThemeValue == ON
                    ) { modifyDarkThemePreference(ON) }
                }
                item(key = "dark_theme_off") {
                    PreferenceSingleChoiceItem(
                        text = stringResource(id = R.string.state_off),
                        selected = darkThemePreference.darkThemeValue == OFF
                    ) { modifyDarkThemePreference(OFF) }
                }
                item(key = "advanced_settings") {
                    Subtitle(text = stringResource(R.string.advanced_settings))
                }
                item(key = "amoled") {
                    PreferenceSwitch(
                        title = stringResource(R.string.amoled_theme),
                        icon = ImageVector.vectorResource(R.drawable.ic_contrast),
                        isChecked = isHighContrastModeEnabled,
                        onClick = {
                            modifyDarkThemePreference(isHighContrastModeEnabled = !isHighContrastModeEnabled)
                        }
                    )
                }
            }
        }
    )
}