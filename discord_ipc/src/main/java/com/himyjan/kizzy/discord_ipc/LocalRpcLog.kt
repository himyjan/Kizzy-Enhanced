package com.himyjan.kizzy.discord_ipc

import android.util.Log

/**
 * Bridges local-IPC diagnostics to the app's in-app Logs screen.
 *
 * The binder transport lives in a low-level module without a Hilt/Logger dependency,
 * so its events previously reached logcat only and appeared "missing" in the Logs screen
 * after switching to the local Discord app. MultiRpcManager installs [sink] so every
 * local connection/SET_ACTIVITY event is also forwarded to the shared Logger, while the
 * `android.util.Log` output is kept for adb.
 */
object LocalRpcLog {

    enum class Level { VERBOSE, DEBUG, INFO, WARN, ERROR }

    @Volatile
    var sink: ((Level, String, String) -> Unit)? = null

    fun v(tag: String, message: String) {
        Log.v(tag, message)
        sink?.invoke(Level.VERBOSE, tag, message)
    }

    fun d(tag: String, message: String) {
        Log.d(tag, message)
        sink?.invoke(Level.DEBUG, tag, message)
    }

    fun i(tag: String, message: String) {
        Log.i(tag, message)
        sink?.invoke(Level.INFO, tag, message)
    }

    fun w(tag: String, message: String) {
        Log.w(tag, message)
        sink?.invoke(Level.WARN, tag, message)
    }

    fun e(tag: String, message: String) {
        Log.e(tag, message)
        sink?.invoke(Level.ERROR, tag, message)
    }
}
