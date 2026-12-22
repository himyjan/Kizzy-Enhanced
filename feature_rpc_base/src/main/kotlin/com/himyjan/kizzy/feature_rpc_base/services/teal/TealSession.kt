package com.himyjan.kizzy.feature_rpc_base.services.teal

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

/**
 * Persisted teal.fm session returned by the PDS after `com.atproto.server.createSession`.
 *
 * Only the session (access/refresh JWTs) is persisted; the app password is used once at
 * login and then discarded. This matches the pano-scrobbler reference implementation.
 */
@Serializable
data class TealSession(
    @SerialName("did") val did: String,
    @SerialName("handle") val handle: String,
    @SerialName("pds") val pds: String,
    @SerialName("accessJwt") val accessJwt: String,
    @SerialName("refreshJwt") val refreshJwt: String,
    @SerialName("id") val id: String = java.util.UUID.randomUUID().toString(),
)
