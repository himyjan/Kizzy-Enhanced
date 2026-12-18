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
            _state.update { current ->
                current.copy(
                    apps = loadedApps,
                    enabledApps = enabledMap,
                    activityTypes = activityTypes,
                    activityType = ActivityTypeResolver.DEFAULT_TYPE,
                    isLoading = false,
                    // Load App Detection RPC override settings.
                    templateName = Prefs[Prefs.APP_DETECTION_TEMPLATE_NAME, ""],
                    templateDetails = Prefs[Prefs.APP_DETECTION_TEMPLATE_DETAILS, ""],
                    templateState = Prefs[Prefs.APP_DETECTION_TEMPLATE_STATE, ""],
                    enableTimestamps = Prefs[Prefs.APP_DETECTION_ENABLE_TIMESTAMPS, true],
                    showAppIcon = Prefs[Prefs.APP_DETECTION_SHOW_APP_ICON, false],
                    useButtons = Prefs[Prefs.APP_DETECTION_USE_BUTTONS, false],
                    button1Text = Prefs[Prefs.APP_DETECTION_BUTTON1_TEXT, ""],
                    button1Url = Prefs[Prefs.APP_DETECTION_BUTTON1_URL, ""],
                    button2Text = Prefs[Prefs.APP_DETECTION_BUTTON2_TEXT, ""],
                    button2Url = Prefs[Prefs.APP_DETECTION_BUTTON2_URL, ""],
                    useCustomAppId = Prefs[Prefs.APP_DETECTION_USE_CUSTOM_APP_ID, false],
                    customAppId = Prefs[Prefs.APP_DETECTION_CUSTOM_APP_ID, ""],
                    status = Prefs[Prefs.APP_DETECTION_STATUS, ""],
                    largeImage = Prefs[Prefs.APP_DETECTION_LARGE_IMAGE, ""],
                    smallImage = Prefs[Prefs.APP_DETECTION_SMALL_IMAGE, ""],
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

    // App Detection RPC override setters (parallel to Manual RPC override solution).
    // Each writes the corresponding Prefs key so AppDetectionRpcService picks it up
    // via scoped pref reads for the app_detection_rpc instance.

    fun setTemplateName(value: String) = updateOverride(Prefs.APP_DETECTION_TEMPLATE_NAME, value) { copy(templateName = value) }
    fun setTemplateDetails(value: String) = updateOverride(Prefs.APP_DETECTION_TEMPLATE_DETAILS, value) { copy(templateDetails = value) }
    fun setTemplateState(value: String) = updateOverride(Prefs.APP_DETECTION_TEMPLATE_STATE, value) { copy(templateState = value) }
    fun setEnableTimestamps(value: Boolean) = updateOverride(Prefs.APP_DETECTION_ENABLE_TIMESTAMPS, value) { copy(enableTimestamps = value) }
    fun setShowAppIcon(value: Boolean) = updateOverride(Prefs.APP_DETECTION_SHOW_APP_ICON, value) { copy(showAppIcon = value) }
    fun setUseButtons(value: Boolean) = updateOverride(Prefs.APP_DETECTION_USE_BUTTONS, value) { copy(useButtons = value) }
    fun setButton1Text(value: String) = updateOverride(Prefs.APP_DETECTION_BUTTON1_TEXT, value) { copy(button1Text = value) }
    fun setButton1Url(value: String) = updateOverride(Prefs.APP_DETECTION_BUTTON1_URL, value) { copy(button1Url = value) }
    fun setButton2Text(value: String) = updateOverride(Prefs.APP_DETECTION_BUTTON2_TEXT, value) { copy(button2Text = value) }
    fun setButton2Url(value: String) = updateOverride(Prefs.APP_DETECTION_BUTTON2_URL, value) { copy(button2Url = value) }
    fun setUseCustomAppId(value: Boolean) = updateOverride(Prefs.APP_DETECTION_USE_CUSTOM_APP_ID, value) { copy(useCustomAppId = value) }
    fun setCustomAppId(value: String) = updateOverride(Prefs.APP_DETECTION_CUSTOM_APP_ID, value) { copy(customAppId = value) }
    fun setStatus(value: String) = updateOverride(Prefs.APP_DETECTION_STATUS, value) { copy(status = value) }
    fun setLargeImage(value: String) = updateOverride(Prefs.APP_DETECTION_LARGE_IMAGE, value) { copy(largeImage = value) }
    fun setSmallImage(value: String) = updateOverride(Prefs.APP_DETECTION_SMALL_IMAGE, value) { copy(smallImage = value) }

    /** Writes a preference off the main thread and applies a matching state update. */
    private inline fun updateOverride(
        key: String,
        value: Any,
        crossinline transform: AppsState.() -> AppsState,
    ) {
        viewModelScope.launch(Dispatchers.IO) {
            // Prefs set operator takes (key, value) — no default-value parameter.
            Prefs[key] = value
            _state.update { it.transform() }
        }
    }
}
