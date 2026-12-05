package com.himyjan.kizzy.resources

import android.content.ComponentCallbacks2

/**
 * 極簡記憶體修剪介面。
 *
 * 任何可重新載入或可重建的記憶體快取（圖片、封面圖、頭像、設定預載字串等）
 * 應實作此介面，在 [App.onTrimMemory] 被系統呼叫時主動釋放可重建的記憶體。
 *
 * Android 18 (API 38) 行為：
 *   - 當程序進入背景或系統記憶體壓力升高，系統會呼叫
 *     [android.content.ComponentCallbacks2.onTrimMemory]。
     *   - 對應的 [level] 會是 [ComponentCallbacks2.TRIM_MEMORY_BACKGROUND]、
     *     [ComponentCallbacks2.TRIM_MEMORY_UI_HIDDEN]、
     *     [ComponentCallbacks2.TRIM_MEMORY_RUNNING_CRITICAL]、
     *     或 [ComponentCallbacks2.TRIM_MEMORY_COMPLETE]。
     *   - 實作應在此釋放可重建的快取（已解碼的 Bitmap、圖片 URL 快取、
     *     設定字串快取等），避免常駐工作集過高導致 OOM KILL。
 */
interface Trimable {
    fun onTrimMemory(level: Int)
}
