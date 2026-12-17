/*
 *
 *  ******************************************************************
 *  *  * Copyright (C) 2022
 *  *  * ReleaseDeltaAsset.kt is part of Kizzy
 *  *  *  and can not be copied and/or distributed without the express
 *  *  * permission of yzziK(Vaibhav)
 *  *  *****************************************************************
 *
 *
 */

package com.himyjan.kizzy.domain.model.release

import kotlinx.serialization.Serializable

/**
 * Metadata for an ABI-specific binary delta patch (`.hdiff`) published in `release.json`.
 *
 * @property fromVersionCode Installed `YYYYMMDDNN` version code this patch applies to.
 * @property toVersionCode Target `YYYYMMDDNN` version code produced after patching.
 * @property abi Target Android ABI (e.g., `arm64-v8a`, `armeabi-v7a`, `x86_64`, `x86`, `universal`).
 * @property file Patch filename (e.g., `KizzyEnhanced-2026112901-to-2026112902-arm64-v8a.hdiff`).
 * @property url Direct download URL for the `.hdiff` patch.
 * @property size Expected byte size of the `.hdiff` patch.
 * @property patchSha256 Lowercase hex SHA-256 digest of the `.hdiff` patch itself.
 * @property targetApkSha256 Lowercase hex SHA-256 digest expected on the reconstructed full APK.
 */
@Serializable
data class ReleaseDeltaAsset(
    val fromVersionCode: Int,
    val toVersionCode: Int,
    val abi: String,
    val file: String,
    val url: String,
    val size: Long,
    val patchSha256: String,
    val targetApkSha256: String,
)