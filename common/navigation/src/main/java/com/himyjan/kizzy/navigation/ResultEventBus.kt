package com.himyjan.kizzy.navigation

/**
 * Simple in-memory event bus for Navigation 3 result events.
 *
 * Navigation 3 allows each [androidx.navigation3.runtime.NavBackStackEntry] to expose
 * a [result][androidx.navigation3.runtime.NavBackStackEntry.result] flow. Results are
 * typically consumed by the entry that launched the current one. When a flow is torn
 * down or reset (for example, after logout or onboarding completion), stale results
 * can leak into the new flow and cause surprising behavior.
 *
 * Use [removeAllResults] at those teardown points to clear cached results so the next
 * flow starts clean.
 */
class ResultEventBus {

    private val results = mutableMapOf<Any, Any>()

    /**
     * Stores a result value under [key]. Consumers read it with [getResult].
     */
    fun <T> setResult(key: Any, value: T) {
        results[key] = value as Any
    }

    /**
     * Returns the previously stored value for [key], or `null` if none was set.
     * The returned value is unchecked-cast to [T]; callers must ensure the key/type
     * match what was stored.
     */
    inline fun <reified T> getResult(key: Any): T? =
        getRawResult(key) as? T

    @PublishedApi
    internal fun getRawResult(key: Any): Any? = results[key]

    /**
     * Removes a single result entry for [key].
     */
    fun removeResult(key: Any) {
        results.remove(key)
    }

    /**
     * Clears every cached result. Call this when tearing down or resetting a flow
     * (e.g., user logout, onboarding reset) so stale return values cannot surface
     * in the new flow.
     */
    fun removeAllResults() {
        results.clear()
    }
}
