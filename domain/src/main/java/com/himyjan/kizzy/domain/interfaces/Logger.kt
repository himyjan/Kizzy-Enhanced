/*
 *
 *  ******************************************************************
 *  *  * Copyright (C) 2022
 *  *  * Logger.kt is part of Kizzy
 *  *  *  and can not be copied and/or distributed without the express
 *  *  * permission of yzziK(Vaibhav)
 *  *  *****************************************************************
 *
 *
 */

package com.himyjan.kizzy.domain.interfaces

/**
 * Central logging contract used by all Kizzy modules.
 *
 * Prefer short, stable tags from [LogTags] and include instance/slot context in
 * the event message when available, e.g. `target=custom_rpc`.
 */
interface Logger {
    fun clear()

    fun v(tag: String, event: String)
    fun i(tag: String, event: String)
    fun e(tag: String, event: String)
    fun d(tag: String, event: String)
    fun w(tag: String, event: String)

    fun v(tag: String, event: String, throwable: Throwable?) {
        v(tag, if (throwable == null) event else "$event: ${throwable.message.orEmpty()}")
    }

    fun i(tag: String, event: String, throwable: Throwable?) {
        i(tag, if (throwable == null) event else "$event: ${throwable.message.orEmpty()}")
    }

    fun e(tag: String, event: String, throwable: Throwable?) {
        e(tag, if (throwable == null) event else "$event: ${throwable.message.orEmpty()}")
    }

    fun w(tag: String, event: String, throwable: Throwable?) {
        w(tag, if (throwable == null) event else "$event: ${throwable.message.orEmpty()}")
    }

    fun d(tag: String, event: String, throwable: Throwable?) {
        d(tag, if (throwable == null) event else "$event: ${throwable.message.orEmpty()}")
    }
}

/**
 * Stable logcat tags. Keep these short and consistent so adb filters are predictable.
 */
object LogTags {
    const val APP = "Kizzy.App"
    const val MAIN = "Kizzy.Main"
    const val WORK = "Kizzy.Work"
    const val COROUTINE = "Kizzy.Coroutine"
    const val RPC = "Kizzy.RPC"
    const val RPC_MANAGER = "Kizzy.RpcManager"
    const val GATEWAY = "OAuth2RPC"
    const val OAUTH = "Kizzy.OAuth2"
    const val MEDIA_RPC = "Kizzy.MediaRPC"
    const val CUSTOM_RPC = "Kizzy.CustomRPC"
    const val MANUAL_RPC = "Kizzy.ManualRPC"
    const val APP_DETECTION = "Kizzy.AppDetection"
    const val NOTIFICATION_LISTENER = "Kizzy.NotifListener"
    const val SETTINGS = "Kizzy.Settings"
    const val YOUTUBE = "Kizzy.YouTube"

    fun rpcInstance(instanceId: String?): String =
        if (instanceId.isNullOrBlank()) GATEWAY else "$GATEWAY[$instanceId]"
}

object NoOpLogger : Logger {
    override fun clear() {}
    override fun v(tag: String, event: String) {}
    override fun i(tag: String, event: String) {}
    override fun e(tag: String, event: String) {}
    override fun d(tag: String, event: String) {}
    override fun w(tag: String, event: String) {}
}
