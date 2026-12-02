package com.himyjan.kizzy.data.rpc

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

/**
 * Serializable preset item stored on the user's custom Discord RPC board.
 *
 * Fields use Discord Social SDK naming:
 * - `details` → what the player is doing
 * - `state` → their current status
 * - `largeImage` / `largeText` → large artwork + hover text
 * - `smallImage` / `smallText` → small artwork + hover text
 * - `button1Label` / `button1Url` → first custom button
 * - `button2Label` / `button2Url` → second custom button
 */
@Serializable
data class CustomRpcBoardItem(
    @SerialName("id")
    val id: String,
    @SerialName("label")
    val label: String,
    @SerialName("applicationId")
    val applicationId: String = "",
    @SerialName("activityType")
    val activityType: Int = 0,
    @SerialName("name")
    val name: String = "",
    @SerialName("details")
    val details: String = "",
    @SerialName("state")
    val state: String = "",
    @SerialName("largeImage")
    val largeImage: String = "",
    @SerialName("smallImage")
    val smallImage: String = "",
    @SerialName("largeText")
    val largeText: String = "",
    @SerialName("smallText")
    val smallText: String = "",
    @SerialName("button1Label")
    val button1Label: String = "",
    @SerialName("button1Url")
    val button1Url: String = "",
    @SerialName("button2Label")
    val button2Label: String = "",
    @SerialName("button2Url")
    val button2Url: String = "",
    @SerialName("timestampMode")
    val timestampMode: String = "NONE",
    @SerialName("customStartMs")
    val customStartMs: Long? = null,
    @SerialName("isPinned")
    val isPinned: Boolean = false,
    @SerialName("sortOrder")
    val sortOrder: Int = 0,
    @SerialName("createdAt")
    val createdAt: Long = 0L,
)
