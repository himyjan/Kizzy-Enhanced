package com.himyjan.kizzy.feature_settings.language

import com.himyjan.kizzy.ui.theme.screenTopAppBarColors

import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.LargeTopAppBar
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.core.util.size
import com.himyjan.kizzy.preference.Prefs
import com.himyjan.kizzy.preference.SYSTEM_DEFAULT
import com.himyjan.kizzy.preference.getLanguageConfig
import com.himyjan.kizzy.preference.getLanguageDesc
import com.himyjan.kizzy.preference.getLanguageNumber
import com.himyjan.kizzy.preference.languages
import com.himyjan.kizzy.resources.R
import com.himyjan.kizzy.ui.components.BackButton
import com.himyjan.kizzy.ui.components.preference.PreferenceSingleChoiceItem

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun Language(
    onBackPressed: () -> Unit,
    updateLocaleLanguage: (String) -> Unit
) {
    var locale by remember { mutableIntStateOf(getLanguageNumber()) }

    fun changeLanguage(index: Int) {
        locale = index
        Prefs[Prefs.LANGUAGE] = locale
        updateLocaleLanguage(getLanguageConfig())
    }

    // Scaffold with Edge-to-Edge layout, top bar, and safe padding values.
    Scaffold(
        topBar = {
            LargeTopAppBar(
                colors = screenTopAppBarColors(),
                title = {
                    Text(
                        text = stringResource(id = R.string.language),
                        style = MaterialTheme.typography.headlineMedium,
                    )
                },
                navigationIcon = {
                    BackButton(onClick = onBackPressed)
                }
            )
        }
    ) { paddingValues ->
        // LazyColumn with safe padding values for Edge-to-Edge layout.
        LazyColumn(modifier = Modifier.padding(paddingValues)) {
            item(key = "follow_system") {
                PreferenceSingleChoiceItem(
                    text = stringResource(R.string.follow_system),
                    selected = locale == SYSTEM_DEFAULT
                ) { changeLanguage(SYSTEM_DEFAULT) }
            }
            for (i in 0 until languages.size) {
                val key = languages.keyAt(i)
                item(key = "lang_${key}") {
                    PreferenceSingleChoiceItem(
                        text = getLanguageDesc(key),
                        selected = locale == key
                    ) {
                        changeLanguage(key)
                    }
                }
            }
        }
    }
}