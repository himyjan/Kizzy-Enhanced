package com.himyjan.kizzy.feature_apps_rpc

import android.content.Context
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.himyjan.kizzy.data.rpc.ActivityTypeResolver
import com.himyjan.kizzy.data.utils.getInstalledApps
import com.himyjan.kizzy.preference.Prefs
import dagger.hilt.android.lifecycle.HiltViewModel
import dagger.hilt.android.qualifiers.ApplicationContext
import jakarta.inject.Inject
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

/**
 * Manages loading installed apps and toggling per-app Rich Presence state.
 * Uses [Dispatchers.IO] for PackageManager and preference reads/writes so UI work stays off the main thread.
 */
@HiltViewModel
class AppsScreenViewModel @Inject constructor(
    @ApplicationContext private val context: Context,
) : ViewModel() {

    private val _state = MutableStateFlow(AppsState())
    val state: StateFlow<AppsState> = _state.asStateFlow()

    init {
        refreshInstalledApps()
    }

    /**
     * Loads installed apps, sorts enabled apps first,
     * and synchronizes both [AppsState.apps] and [AppsState.enabledApps].
     * Also loads per-app activity type overrides from [Prefs].
     */
    fun refreshInstalledApps() {
        viewModelScope.launch(Dispatchers.IO) {
            val loadedApps = getInstalledApps(
                context = context,
                isEnabled = Prefs::isAppEnabled,
            ).sortedBy { !it.isChecked }
            val enabledMap = loadedApps.associate { it.pkg to it.isChecked }
            val activityTypes = Prefs.getAppActivityTypes()
            _state.update {
                AppsState(
                    apps = loadedApps,
                    enabledApps = enabledMap,
                    activityTypes = activityTypes,
                    activityType = ActivityTypeResolver.DEFAULT_TYPE,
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

        viewModelScope.launch(Dispatchers.IO) {
            Prefs.saveToPrefs(pkg)
            val updatedEnabled = Prefs.isAppEnabled(pkg)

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

    /** Enables every app in the App Detection list. */
    fun selectAllApps() {
        viewModelScope.launch(Dispatchers.IO) {
            val allAppPkgs = state.value.apps.map { it.pkg }
            Prefs.setAppsEnabled(allAppPkgs)
            val updated = allAppPkgs.associate { it to true }
            _state.update { currentState ->
                currentState.copy(enabledApps = updated)
            }
        }
    }

    /** Disables every app in the App Detection list. */
    fun deselectAllApps() {
        viewModelScope.launch(Dispatchers.IO) {
            Prefs.setAppsEnabled(emptyList())
            val updated = state.value.apps.associate { it.pkg to false }
            _state.update { currentState ->
                currentState.copy(enabledApps = updated)
            }
        }
    }

    /**
     * Stores the activity type of a single app. A null type removes the choice, so
     * the automatic detection takes over again.
     */
    fun updateAppActivityType(pkg: String, activityType: Int?) {
        viewModelScope.launch(Dispatchers.IO) {
            if (activityType == null) {
                Prefs.clearAppActivityType(pkg)
            } else {
                Prefs.saveAppActivityType(pkg, activityType)
            }
            ActivityTypeResolver.invalidateCache()

            _state.update { currentState ->
                val updated = currentState.activityTypes.toMutableMap().apply {
                    if (activityType == null) remove(pkg) else this[pkg] = activityType
                }
                currentState.copy(activityTypes = updated)
            }
        }
    }
}
