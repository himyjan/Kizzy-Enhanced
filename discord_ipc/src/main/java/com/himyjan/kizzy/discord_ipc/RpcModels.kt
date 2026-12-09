package com.himyjan.kizzy.discord_ipc

import kotlinx.serialization.EncodeDefault
import kotlinx.serialization.EncodeDefault.Mode
import kotlinx.serialization.KSerializer
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.descriptors.PrimitiveKind
import kotlinx.serialization.descriptors.PrimitiveSerialDescriptor
import kotlinx.serialization.descriptors.SerialDescriptor
import kotlinx.serialization.encoding.Decoder
import kotlinx.serialization.encoding.Encoder

/** A single JSON frame exchanged with Discord's local Social SDK RPC service. */
@Serializable
data class RpcPayload(
    @SerialName("cmd") val command: RpcCommand,
    @EncodeDefault(Mode.NEVER) val nonce: String? = null,
    @SerialName("evt") @EncodeDefault(Mode.NEVER) val event: RpcEvent? = null,
    @EncodeDefault(Mode.NEVER) val args: ActivityArguments? = null,
    @EncodeDefault(Mode.NEVER) val data: RpcError? = null,
)

@Serializable
enum class RpcCommand { DISPATCH, SET_ACTIVITY }

@Serializable
enum class RpcEvent { READY, ERROR }

/**
 * Discord user identity included in `DISPATCH/READY` frames.
 */
@Serializable
data class RpcUser(
    val id: String? = null,
    val username: String? = null,
    val discriminator: String? = null,
    @SerialName("global_name") val globalName: String? = null,
    val avatar: String? = null,
)

@Serializable
data class RpcError(val code: Int? = null, val message: String? = null)

@Serializable
data class ActivityArguments(
    val pid: Int = 0,
    val activity: Activity? = null,
)

/**
 * Rich Presence activity payload sent over local RPC.
 *
 * Null/default optional fields use `EncodeDefault(Mode.NEVER)` so omitted fields are not
 * serialized onto the wire.
 */
@Serializable
data class Activity(
    @SerialName("application_id")
    @EncodeDefault(Mode.NEVER)
    val applicationId: Long? = null,
    val name: String,
    @EncodeDefault(Mode.NEVER) val state: String? = null,
    @SerialName("state_url")
    @EncodeDefault(Mode.NEVER)
    val stateUrl: String? = null,
    @EncodeDefault(Mode.NEVER) val details: String? = null,
    @SerialName("details_url")
    @EncodeDefault(Mode.NEVER)
    val detailsUrl: String? = null,
    @SerialName("type") val activityType: ActivityType,
    @SerialName("status_display_type")
    @EncodeDefault(Mode.NEVER)
    val statusDisplayType: StatusDisplayType? = null,
    @EncodeDefault(Mode.NEVER) val timestamps: ActivityTimestamps? = null,
    @EncodeDefault(Mode.NEVER) val assets: ActivityAssets? = null,
    @EncodeDefault(Mode.NEVER) val party: ActivityParty? = null,
    @EncodeDefault(Mode.NEVER) val secrets: ActivitySecrets? = null,
    @SerialName("parent_application_id")
    @EncodeDefault(Mode.NEVER)
    val parentApplicationId: Long? = null,
    @SerialName("supported_platforms")
    @EncodeDefault(Mode.NEVER)
    val supportedPlatforms: List<ActivityGamePlatform>? = null,
    @EncodeDefault(Mode.NEVER) val buttons: List<ActivityButton>? = null,
)

@Serializable(with = ActivityTypeSerializer::class)
enum class ActivityType(val value: Int) {
    PLAYING(0),
    STREAMING(1),
    LISTENING(2),
    WATCHING(3),
    CUSTOM_STATUS(4),
    COMPETING(5),
    HANG_STATUS(6),
}

@Serializable(with = StatusDisplayTypeSerializer::class)
enum class StatusDisplayType(val value: Int) {
    NAME(0), STATE(1), DETAILS(2),
}

@Serializable
data class ActivityTimestamps(val start: Long? = null, val end: Long? = null)

@Serializable
data class ActivityAssets(
    @SerialName("large_image") @EncodeDefault(Mode.NEVER) val largeImage: String? = null,
    @SerialName("large_text") @EncodeDefault(Mode.NEVER) val largeText: String? = null,
    @SerialName("large_url") @EncodeDefault(Mode.NEVER) val largeUrl: String? = null,
    @SerialName("small_image") @EncodeDefault(Mode.NEVER) val smallImage: String? = null,
    @SerialName("small_text") @EncodeDefault(Mode.NEVER) val smallText: String? = null,
    @SerialName("small_url") @EncodeDefault(Mode.NEVER) val smallUrl: String? = null,
)

/**
 * Party metadata for an activity.
 *
 * @param id Party identifier.
 * @param size Two-element list `[currentSize, maxSize]`.
 * @param privacy Party visibility level.
 */
@Serializable
data class ActivityParty(
    val id: String,
    val size: List<Int>,
    val privacy: ActivityPartyPrivacy = ActivityPartyPrivacy.PRIVATE,
) {
    init {
        require(size.size == 2) { "party size must be [current, max]" }
        require(size[0] >= 0 && size[1] >= 0) { "party size values must be non-negative" }
    }
}

@Serializable(with = ActivityPartyPrivacySerializer::class)
enum class ActivityPartyPrivacy(val value: Int) { PRIVATE(0), PUBLIC(1) }

@Serializable
data class ActivitySecrets(val join: String)

@Serializable
data class ActivityButton(val label: String, val url: String)

@Serializable
enum class ActivityGamePlatform(val value: Byte) {
    @SerialName("desktop") DESKTOP(0x1),
    @SerialName("xbox") XBOX(0x2),
    @SerialName("samsung") SAMSUNG(0x4),
    @SerialName("ios") IOS(0x8),
    @SerialName("android") ANDROID(0x10),
    @SerialName("embedded") EMBEDDED(0x20),
    @SerialName("ps4") PS4(0x40),
    @SerialName("ps5") PS5(-0x80),
}

/**
 * Serializes an enum by its explicit wire integer rather than declaration order.
 */
abstract class EnumByValueSerializer<T : Enum<T>>(
    values: Collection<T>,
    private val valueOf: (T) -> Int,
    serialName: String,
) : KSerializer<T> {
    private val fallback: T = values.first()
    private val byValue = values.associateBy(valueOf)

    override val descriptor: SerialDescriptor =
        PrimitiveSerialDescriptor(serialName, PrimitiveKind.INT)

    override fun serialize(encoder: Encoder, value: T) {
        encoder.encodeInt(valueOf(value))
    }

    override fun deserialize(decoder: Decoder): T {
        val raw = decoder.decodeInt()
        return byValue[raw] ?: fallback
    }
}

object ActivityTypeSerializer :
    EnumByValueSerializer<ActivityType>(ActivityType.entries, { it.value }, "ActivityType")

object StatusDisplayTypeSerializer :
    EnumByValueSerializer<StatusDisplayType>(StatusDisplayType.entries, { it.value }, "StatusDisplayType")

object ActivityPartyPrivacySerializer :
    EnumByValueSerializer<ActivityPartyPrivacy>(ActivityPartyPrivacy.entries, { it.value }, "ActivityPartyPrivacy")