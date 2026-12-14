package kizzy.gateway.entities.presence

import kotlinx.serialization.EncodeDefault
import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

@Serializable
data class ActivityButton(
    @SerialName("label")
    val label: String,
    @SerialName("url")
    val url: String,
)

@OptIn(ExperimentalSerializationApi::class)
@Serializable
data class Activity(
    @SerialName("name")
    val name: String?,
    @EncodeDefault(EncodeDefault.Mode.ALWAYS)
    @SerialName("type")
    val type: Int? = 0,
    @SerialName("details")
    val details: String? = null,
    @SerialName("details_url")
    val detailsUrl: String? = null,
    @SerialName("state")
    val state: String? = null,
    @SerialName("state_url")
    val stateUrl: String? = null,
    @SerialName("application_id")
    val applicationId: String? = null,
    @SerialName("parent_application_id")
    val parentApplicationId: String? = null,
    @SerialName("party")
    val party: Party? = null,
    @SerialName("secrets")
    val secrets: Secrets? = null,
    @SerialName("buttons")
    // Discord's Gateway PRESENCE_UPDATE (client-presence / self-bot) format uses
    // an array of LABEL STRINGS here; the URLs live in metadata.button_urls.
    // The RPC/IPC format [{label, url}] is a different protocol and is rejected
    // by newer Discord clients, which drops the whole activity.
    val buttons: List<String>? = null,
    @SerialName("metadata")
    val metadata: Metadata? = null,
    @SerialName("platform")
    val platform: String? = null,
    @SerialName("timestamps")
    val timestamps: Timestamps? = null,
    @SerialName("assets")
    val assets: Assets? = null,
    @SerialName("url")
    val url: String? = null,
    /**
     * Controls which field (name, state, or details) is displayed in users'
     * status text in the member list. Values: 0 = name, 1 = details, 2 = state.
     * Defaults to 0 (name) if not specified.
     */
    @SerialName("status_display_type")
    val statusDisplayType: Int? = null,
    @SerialName("flags")
    val flags: Int? = null,
)

@Serializable
data class Secrets(
    @SerialName("join")
    val join: String? = null,
    @SerialName("spectate")
    val spectate: String? = null,
    @SerialName("match")
    val match: String? = null,
)
