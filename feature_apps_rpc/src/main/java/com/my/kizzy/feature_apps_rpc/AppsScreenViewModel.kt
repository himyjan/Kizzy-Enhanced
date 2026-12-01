package com.my.kizzy.feature_apps_rpc

import android.content.Context
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.my.kizzy.data.utils.getInstalledApps
import com.my.kizzy.preference.Prefs
import dagger.hilt.android.lifecycle.HiltViewModel
import dagger.hilt.android.qualifiers.ApplicationContext
import jakarta.inject.Inject
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * Manages loading installed apps and toggling per-app Rich Presence state.
 * Uses [Dispatchers.IO] for PackageManager and preference reads/writes so UI work stays off the main thread.
 */
@HiltViewModel
class AppsScreenViewModel @Inject constructor(
    @ApplicationContext private val context: Context,
) : ViewModel() {

    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO

    private val _state = MutableStateFlow(AppsState())
    val state: StateFlow<AppsState> = _state.asStateFlow()

    init {
        refreshInstalledApps()
    }

    /**
     * Loads installed apps on [ioDispatcher], sorts enabled apps first,
     * and synchronizes both [AppsState.apps] and [AppsState.enabledApps].
     */
    fun refreshInstalledApps() {
        viewModelScope.launch {
            val loadedApps = withContext(ioDispatcher) {
                getInstalledApps(
                    context = context,
                    isEnabled = Prefs::isAppEnabled,
                ).sortedBy { !it.isChecked }
            }
            val enabledMap = loadedApps.associate { it.pkg to it.isChecked }
            _state.update {
                AppsState(
                    apps = loadedApps,
                    enabledApps = enabledMap,
                    isLoading = false,
                )
            }
        }
    }

    /**
     * Toggles the enabled state for [pkg] in [Prefs] and updates both
     * [AppsState.enabledApps] and the corresponding item in [AppsState.apps].
     */
    fun updateAppEnabled(pkg: String) {
        if (pkg.isBlank()) return

        viewModelScope.launch {
            val updatedEnabled = withContext(ioDispatcher) {
                Prefs.saveToPrefs(pkg)
                Prefs.isAppEnabled(pkg)
            }

            _state.update { current ->
                val updatedApps = current.apps.map { app ->
                    if (app.pkg == pkg) app.copy(isChecked = updatedEnabled) else app
                }
                current.copy(
                    apps = updatedApps,
                    enabledApps = current.enabledApps + (pkg to updatedEnabled),
                )
            }
        }
    }
}