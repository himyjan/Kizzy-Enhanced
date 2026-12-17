package com.himyjan.kizzy.feature_rpc_base.services.lastfm

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

@Serializable
data class LastFmSession(
    @SerialName("name") val name: String = "",
    @SerialName("key") val key: String = "",
    @SerialName("subscriber") val subscriber: Int = 0,
)

@Serializable
data class LastFmSessionResponse(
    @SerialName("session") val session: LastFmSession,
)

@Serializable
data class LastFmTokenResponse(
    @SerialName("token") val token: String = "",
)

@Serializable
data class LastFmError(
    @SerialName("error") val error: Int = 0,
    @SerialName("message") val message: String = "",
)

@Serializable
data class LastFmScrobbleResponse(
    @SerialName("scrobbles") val scrobbles: Scrobbles = Scrobbles(),
) {
    @Serializable
    data class Scrobbles(
        @SerialName("accepted") val accepted: Int = 0,
        @SerialName("ignored") val ignored: Int = 0,
        @SerialName("rejected") val rejected: Int = 0,
    )
}