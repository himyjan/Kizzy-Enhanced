package com.himyjan.kizzy

import com.himyjan.kizzy.domain.interfaces.LogTags
import android.app.Application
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
import kotlinx.coroutines.withContext
import java.io.PrintWriter
import java.io.StringWriter
import kotlin.system.exitProcess

@HiltAndroidApp
class App : Application(), Configuration.Provider {

    @Inject
    lateinit var workerFactory: HiltWorkerFactory

    @Inject
    lateinit var dynamicActivityDetectionEngine: DynamicActivityDetectionEngine

    private val scope = CoroutineScope(
        SupervisorJob() +
                CoroutineExceptionHandler { _, exception ->
                    Log.e(LogTags.COROUTINE, "Uncaught coroutine exception", exception)
                } +
                Dispatchers.Main.immediate
    )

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

        scope.launch {
            try {
                withContext(Dispatchers.IO) {
                    // Initialize PreferenceConfig (ThemePrefs) first - fast, no disk I/O.
                    PreferenceConfig.apply(applicationContext)
                    // Then initialize DataStore + SecurePrefs (disk I/O) in background.
                    Prefs.initDataStore(applicationContext)
                    // Initialize ThemePrefs theme state - requires DataStore to be ready.
                    initializeThemePrefs()
                }
            } catch (e: Exception) {
                Log.e(LogTags.APP, "Failed to initialize Prefs DataStore", e)
            }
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
                withContext(Dispatchers.Main) {
                    RpcManager.getInstance(appContext).restoreActiveRpc()
                    Log.d(LogTags.APP, "Restored RPC state after cold start")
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
                exitProcess(2)
            }
        }
    }
}
