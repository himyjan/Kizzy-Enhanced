/*
 *
 *  ******************************************************************
 *  *  * Copyright (C) 2022
 *  *  * ReleaseApkAsset.kt is part of Kizzy
 *  *  *  and can not be copied and/or distributed without the express
 *  *  * permission of yzziK(Vaibhav)
 *  *  *****************************************************************
 *
 *
 */

package com.himyjan.kizzy.domain.model.release

import kotlinx.serialization.Serializable

/**
 * Metadata for a full standalone APK artifact published in GitHub releases.
 *
 * @property file Artifact filename (e.g., "KizzyEnhanced-2026112901-arm64-v8a.apk").
 * @property url Direct download URL for the APK asset.
 * @property size Expected byte size of the APK.
 * @property sha256 Lowercase hex SHA-256 digest of the APK file bytes.
 */
@Serializable
data class ReleaseApkAsset(
    val file: String,
    val url: String,
    val size: Long,
    val sha256: String,
)