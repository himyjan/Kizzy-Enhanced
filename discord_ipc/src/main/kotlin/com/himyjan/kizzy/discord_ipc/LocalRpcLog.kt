package com.himyjan.kizzy.discord_ipc

import android.util.Log

/**
 * Bridges local-IPC diagnostics to the app's in-app Logs screen.
 *
 * When [sink] is installed (e.g. by MultiRpcManager), it forwards events to
 * the shared Logger (which mirrors to logcat); otherwise falls back to Log.
 */
object LocalRpcLog {

    enum class Level { VERBOSE, DEBUG, INFO, WARN, ERROR }

    @Volatile
    var sink: ((Level, String, String) -> Unit)? = null

    private fun emit(level: Level, tag: String, message: String, logFn: (String, String) -> Int) {
        val currentSink = sink
        if (currentSink != null) {
            currentSink(level, tag, message)
        } else {
            val ignored = logFn(tag, message)
        }
    }

    fun v(tag: String, message: String) = emit(Level.VERBOSE, tag, message, Log::v)
    fun d(tag: String, message: String) = emit(Level.DEBUG, tag, message, Log::d)
    fun i(tag: String, message: String) = emit(Level.INFO, tag, message, Log::i)
    fun w(tag: String, message: String) = emit(Level.WARN, tag, message, Log::w)
    fun e(tag: String, message: String) = emit(Level.ERROR, tag, message, Log::e)
}
