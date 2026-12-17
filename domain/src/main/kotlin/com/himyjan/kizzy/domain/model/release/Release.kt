/*
 *
 *  ******************************************************************
 *  *  * Copyright (C) 2022
 *  *  * Release.kt is part of Kizzy
 *  *  *  and can not be copied and/or distributed without the express
 *  *  * permission of yzziK(Vaibhav)
 *  * ******************************************************************
 *
 */

package com.himyjan.kizzy.domain.model.release

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

/**
 * GitHub release metadata, parsed from the release.json artifact.
 */
@Serializable
data class Release(
    @SerialName("url")
    val url: String? = null,
    @SerialName("html_url")
    val htmlUrl: String? = null,
    @SerialName("assets_url")
    val assetsUrl: String? = null,
    @SerialName("upload_url")
    val uploadUrl: String? = null,
    @SerialName("tarball_url")
    val tarballUrl: String? = null,
    @SerialName("zipball_url")
    val zipballUrl: String? = null,
    @SerialName("discussion_url")
    val discussionUrl: String? = null,
    @SerialName("id")
    val id: Long? = null,
    @SerialName("node_id")
    val nodeId: String? = null,
    @SerialName("tag_name")
    val tagName: String? = null,
    @SerialName("target_commitish")
    val targetCommitish: String? = null,
    @SerialName("name")
    val name: String? = null,
    @SerialName("body")
    val body: String? = null,
    @SerialName("draft")
    val draft: Boolean? = null,
    @SerialName("prerelease")
    val prerelease: Boolean? = null,
    @SerialName("created_at")
    val createdAt: String? = null,
    @SerialName("published_at")
    val publishedAt: String? = null,
    @SerialName("author")
    val author: Author? = null,
    @SerialName("assets")
    val assets: List<Asset?>? = null,
    /**
     * Full APK artifacts published in this release, keyed by ABI.
     */
    val apks: Map<String, ReleaseApkAsset> = emptyMap(),
    /**
     * Per-ABI binary delta patches published in this release.
     */
    val deltas: List<ReleaseDeltaAsset> = emptyList(),
    val entryDeltas: List<ReleaseDeltaAsset> = emptyList(),
) {
    /**
     * Parses the version code from [tagName] (e.g., "v2026112901" -> 2026112901)
     * or falls back to parsing [name].
     */
    val versionCode: Int
        get() {
            val tag = tagName ?: return 0
            val clean = tag.removePrefix("v").removePrefix("release-").removePrefix("release")
            return clean.toIntOrNull() ?: 0
        }

    /**
     * Returns the human-readable version name, preferring [name] then falling back to [tagName].
     */
    val versionName: String
        get() = name ?: tagName ?: ""

    /**
     * Finds the best matching [ReleaseApkAsset] for the given ordered [supportedAbis],
     * falling back to `"universal"` when an ABI-specific split is unavailable.
     */
    fun findApkForAbis(supportedAbis: List<String>): ReleaseApkAsset? {
        for (abi in supportedAbis) {
            apks[abi]?.let { return it }
        }
        return apks["universal"]
    }

    /**
     * Finds a matching [ReleaseDeltaAsset] for upgrading from [currentVersionCode] to
     * [versionCode] on the selected [abi].
     */
    fun findDelta(currentVersionCode: Int, abi: String): ReleaseDeltaAsset? {
        return deltas.firstOrNull { delta ->
            delta.fromVersionCode == currentVersionCode &&
                delta.toVersionCode == versionCode &&
                delta.abi.equals(abi, ignoreCase = true)
        }
    }
}