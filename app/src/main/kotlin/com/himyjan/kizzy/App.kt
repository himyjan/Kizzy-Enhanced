package com.himyjan.kizzy

import com.himyjan.kizzy.domain.interfaces.LogTags
import android.app.Application
import android.content.ComponentCallbacks2
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.os.StrictMode
import android.util.Log
import androidx.compose.runtime.Composer
import androidx.compose.runtime.tooling.ComposeStackTraceMode
import androidx.hilt.work.HiltWorkerFactory
import androidx.work.Configuration
import androidx.work.ExperimentalEventsApi
import androidx.work.ExecutionEventListener
import androidx.work.ListenableWorker
import androidx.work.ScheduleEventListener
import androidx.work.WorkInfo
import com.google.android.material.color.DynamicColors
import com.himyjan.kizzy.data.rpc.DynamicActivityDetectionEngine
import com.himyjan.kizzy.data.rpc.MultiRpcManager
import com.himyjan.kizzy.data.work.WorkManagerHelper
import com.himyjan.kizzy.feature_logs.LoggerProvider
import com.himyjan.kizzy.feature_rpc_base.AppUtils
import com.himyjan.kizzy.feature_rpc_base.RpcManager
import com.himyjan.kizzy.preference.PreferenceConfig
import com.himyjan.kizzy.preference.Prefs
import com.himyjan.kizzy.preference.initializeThemePrefs
import dagger.hilt.android.HiltAndroidApp
import jakarta.inject.Inject
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import java.io.PrintWriter
import java.io.StringWriter

@HiltAndroidApp
class App : Application(), Configuration.Provider, ComponentCallbacks2 {

    @Inject
    lateinit var workerFactory: HiltWorkerFactory

    /** Guards against re-entrant onConfigurationChanged calls that can cause infinite recursion
     *  when Application.onConfigurationChanged dispatches back to ComponentCallbacks2 callbacks
     *  including App itself during rotation, foldable posture, or multi-window resize. Uses
     *  AtomicBoolean for thread-safe compare-and-set across potential concurrent callback
     *  dispatches. */
    private val configChangeGuard = java.util.concurrent.atomic.AtomicBoolean(false)

    @Inject
    lateinit var multiRpcManager: MultiRpcManager

    @Inject
    lateinit var rpcManager: RpcManager

    @Inject
    lateinit var dynamicActivityDetectionEngine: DynamicActivityDetectionEngine

    private val scope = CoroutineScope(
        SupervisorJob() +
                CoroutineExceptionHandler { _, exception ->
                    Log.e(LogTags.COROUTINE, "Uncaught coroutine exception", exception)
                } +
                Dispatchers.IO
    )

    /**
     * Supplies the Hilt-backed WorkManager [Configuration] with [HiltWorkerFactory].
     */
    @OptIn(ExperimentalEventsApi::class)
    override val workManagerConfiguration: Configuration
        get() = Configuration.Builder()
            .setWorkerFactory(workerFactory)
            .apply {
                if (BuildConfig.DEBUG) {
                    // WorkManager 2.12.0 experimental telemetry: log worker execution and
                    // scheduling events so Doze/network-constraint stops are visible in logcat.
                    setExecutionEventListener(object : ExecutionEventListener {
                        override suspend fun onStarted(workInfo: WorkInfo) {
                            Log.d(LogTags.APP, "Work started: ${workInfo.tags.firstOrNull()}")
                        }

                        override suspend fun onStopped(stopReason: Int, workInfo: WorkInfo) {
                            Log.d(LogTags.APP, "Work stopped: reason=$stopReason tags=${workInfo.tags.firstOrNull()}")
                        }

                        override suspend fun onFinished(result: ListenableWorker.Result, workInfo: WorkInfo) {
                            Log.d(LogTags.APP, "Work finished: result=$result tags=${workInfo.tags.firstOrNull()}")
                        }

                        override suspend fun onException(throwable: Throwable, workInfo: WorkInfo) {
                            Log.w(LogTags.APP, "Work exception: ${throwable.message}", throwable)
                        }
                    })
                    setScheduleEventListener(object : ScheduleEventListener {
                        override suspend fun onEnqueued(workInfo: WorkInfo) {
                            Log.d(LogTags.APP, "Work enqueued: ${workInfo.tags.firstOrNull()}")
                        }

                        override suspend fun onCancelled(workInfo: WorkInfo) {
                            Log.d(LogTags.APP, "Work cancelled: ${workInfo.tags.firstOrNull()}")
                        }
                    })
                }
            }
            .build()

    override fun onCreate() {
        super.onCreate()

        // Expose the Hilt-injected MultiRpcManager and RpcManager to the KSP-generated
        // AppFunctions service (KizzyAppFunctionsService) which is not Hilt-injected directly.
        com.himyjan.kizzy.assistant.MultiRpcManagerHolder.instance = multiRpcManager
        com.himyjan.kizzy.assistant.RpcManagerHolder.instance = rpcManager

        // Initialize PreferenceConfig (ThemePrefs) synchronously BEFORE any UI composition
        // so Composables that access ThemePrefs don't crash on first launch (release builds
        // with R8 can initialize faster than debug, exposing the async race).
        PreferenceConfig.apply(applicationContext)

        // Application implements ComponentCallbacks2 directly, so it already receives
        // onTrimMemory/onConfigurationChanged/onLowMemory callbacks. Do NOT call
        // registerComponentCallbacks(this) — that registers a second listener and causes
        // duplicate dispatches (including re-entrant onConfigurationChanged calls).
        if (BuildConfig.DEBUG) {
            StrictMode.setThreadPolicy(
                StrictMode.ThreadPolicy.Builder()
                    .detectDiskReads()
                    .detectDiskWrites()
                    .detectNetwork()
                    .penaltyLog()
                    .build()
            )
            StrictMode.setVmPolicy(
                StrictMode.VmPolicy.Builder()
                    .detectLeakedSqlLiteObjects()
                    .detectLeakedClosableObjects()
                    // Android 18 (API 38): detect implicit URI permission grants on
                    // ACTION_SEND / ACTION_SEND_MULTIPLE / ACTION_IMAGE_CAPTURE etc.
                    // detectImplicitUriPermissionGrant() was added in API 33; lint may
                    // report a higher level depending on AGP version, so we suppress here
                    // since we guard with Build.VERSION.SDK_INT >= TIRAMISU.
                    .apply {
                        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                            @Suppress("NewApi")
                            detectImplicitUriPermissionGrant()
                        }
                    }
                    .penaltyLog()
                    .build()
            )
        }

        try {
            Composer.setDiagnosticStackTraceMode(
                if (BuildConfig.DEBUG) {
                    ComposeStackTraceMode.SourceInformation
                } else {
                    ComposeStackTraceMode.GroupKeys
                }
            )
        } catch (_: Exception) {
        }

        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                DynamicColors.applyToActivitiesIfAvailable(this)
            }
        } catch (_: Exception) {
        }

        // Initialize DataStore + ThemePrefs synchronously BEFORE any UI composition so
        // composables that access ThemePrefs (e.g. SettingsProvider) don't crash on
        // first launch / fresh install. DataStore read is fast (<100 ms) and blocks only
        // the cold-start main thread; this prevents the "ThemePrefs not initialized"
        // fatal on a fresh install.
        runBlocking(Dispatchers.IO) {
            withContext(Dispatchers.IO) {
                Prefs.initDataStore(applicationContext)
            }
            Prefs.awaitInitialized()
            initializeThemePrefs()
        }

        try {
            LoggerProvider.init(this)
        } catch (_: Exception) {
        }

        try {
            AppUtils.init(this)
        } catch (_: Exception) {
        }

        try {
            WorkManagerHelper.scheduleDailyCleanup(this)
        } catch (_: Exception) {
        }

        val appContext = this@App
        scope.launch {
            try {
                Prefs.awaitInitialized()
                withContext(Dispatchers.IO) {
                    runCatching { dynamicActivityDetectionEngine.refreshPresets(force = false) }
                }
                // Start the independent scrobbler if any target is enabled. This is separate
                // from RPC restoration: scrobbling needs no Discord login and must run even
                // when every RPC type is stopped.
                com.himyjan.kizzy.feature_rpc_base.services.ScrobblerService.startIfEnabled(appContext)
                kotlinx.coroutines.delay(1500L)
                withContext(Dispatchers.Main) {
                    // Do not resurrect RPCs the user deliberately stopped. The guard lives in
                    // Prefs (survives process death) and is also checked inside restoreActiveRpc,
                    // but checking here keeps the log honest and avoids an unnecessary restore pass.
                    if (Prefs[Prefs.RPC_MANUAL_STOP_SUPPRESSED, false]) {
                        Log.d(LogTags.APP, "Skipping cold-start RPC restore: user stopped all RPC")
                    } else {
                        RpcManager.getInstance(appContext).restoreActiveRpc()
                        Log.d(LogTags.APP, "Restored RPC state after cold start")
                    }
                }
            } catch (e: Exception) {
                Log.e(LogTags.APP, "Failed during startup RPC restoration", e)
            }
        }

        val previousHandler = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { thread, throwable ->
            try {
                val stringWriter = StringWriter()
                throwable.printStackTrace(PrintWriter(stringWriter))
                val traceText = stringWriter.toString()
                Log.e(LogTags.APP, "Uncaught exception on thread ${thread.name}: $traceText")
            } catch (e: Exception) {
                Log.e(LogTags.APP, "Failed to handle uncaught exception", e)
            } finally {
                previousHandler?.uncaughtException(thread, throwable)
            }
        }
    }

    /**
     * Android 18 (API 38) memory trim callback.
     *
     * When the system is under memory pressure or the app transitions to background,
     * [ComponentCallbacks2.onTrimMemory] is invoked. Forward the level to all in-memory
     * caches so they can release rebuildable bitmaps / decoded images before the process
     * hits an elevated background memory limit or is OOM-killed.
     *
     * NOTE: Do NOT call System.gc() here. Android 18 ART uses time-triggered GC by default
     * and will reclaim idle memory automatically. Manual System.gc() can cause stop-the-world
     * pauses and does not improve background memory footprint under cgroup v2 limits.
     */
    override fun onTrimMemory(level: Int) {
        super.onTrimMemory(level)
        Log.d(LogTags.APP, "onTrimMemory(level=$level)")

        when (level) {
            ComponentCallbacks2.TRIM_MEMORY_BACKGROUND,
            ComponentCallbacks2.TRIM_MEMORY_UI_HIDDEN -> {
                // Release rebuildable image caches first.
                // Android 18 (API 38) re-enables TRIM_MEMORY_RUNNING_LOW and
                // TRIM_MEMORY_RUNNING_CRITICAL callbacks for background foreground
                // services under cgroup v2 memory limits.
                com.himyjan.kizzy.feature_rpc_base.services.MediaSessionImageCache.Companion.trimAll(level)
                com.himyjan.kizzy.ui.components.AppIconCache.onTrimMemory(level)
                com.himyjan.kizzy.data.rpc.trimAllAssetKeyResolvers(level)
                com.himyjan.kizzy.data.rpc.YouTubeChannelAvatarResolver.Companion.trimAll(level)
                // Clear resolver-level video/negative/artist-channel caches so a stale wrong
                // video (e.g. a topic-channel uploader) cannot survive a background/foreground
                // cycle across track switches.
                com.himyjan.kizzy.data.rpc.YouTubeResolver.clearCaches()
                com.himyjan.kizzy.data.get_current_data.media.MetadataResolver.Companion.trimAll(level)
            }
            else -> {
                // TRIM_MEMORY_RUNNING_MODERATE or other levels: keep caches, system is not
                // under critical pressure yet. TRIM_MEMORY_COMPLETE is deprecated since API 35
                // and is not dispatched under Android 18 background service memory limits;
                // do not depend on it.
            }
        }
    }

    override fun onConfigurationChanged(newConfig: android.content.res.Configuration) {
        // Guard against re-entrant onConfigurationChanged calls BEFORE dispatching to super,
        // because Application.onConfigurationChanged dispatches back to registered
        // ComponentCallbacks2 callbacks (including App itself) during rotation, foldable
        // posture, or multi-window resize. Setting the guard first prevents infinite
        // recursion and StackOverflowError on config changes.
        if (!configChangeGuard.compareAndSet(false, true)) {
            return
        }
        try {
            // Always let Application dispatch to registered ComponentCallbacks2 callbacks
            // first, so framework state stays consistent. Then apply App-specific behavior
            // idempotently.
            super.onConfigurationChanged(newConfig)
            // Configuration changes do not affect memory cache policy. No heavy or
            // blocking work here — any reactive updates are handled by other observers
            // that observe configuration state rather than re-triggering callbacks.
        } finally {
            configChangeGuard.set(false)
        }
    }

    override fun onLowMemory() {
        super.onLowMemory()
        // Release all rebuildable caches under low-memory pressure.
        onTrimMemory(ComponentCallbacks2.TRIM_MEMORY_UI_HIDDEN)
    }

    override fun onTerminate() {
        unregisterComponentCallbacks(this)
        super.onTerminate()
    }
}
