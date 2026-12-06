package com.thelightphone.hue

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

/** One entry from the meethue.com N-UPnP discovery endpoint. */
@Serializable
data class DiscoveredBridge(
    val id: String = "",
    val internalipaddress: String = "",
    val port: Int = 443,
)

/** Unauthenticated `/api/config` payload, used to learn the bridge id/name before pairing. */
@Serializable
data class HueConfig(
    val name: String = "",
    val bridgeid: String = "",
    val modelid: String = "",
    val swversion: String = "",
)

@Serializable
data class HueCreatedUser(
    val username: String = "",
    val clientkey: String = "",
)

@Serializable
data class HueApiError(
    val type: Int = 0,
    val address: String = "",
    val description: String = "",
)

/** Bridge responses are arrays of `{"success": ...}` / `{"error": ...}` items. */
@Serializable
data class HueCommandResult(
    val success: HueCreatedUser? = null,
    val error: HueApiError? = null,
)

@Serializable
data class HueLightState(
    val on: Boolean = false,
    val reachable: Boolean = true,
    val bri: Int? = null,
)

@Serializable
data class HueLight(
    val name: String = "",
    val state: HueLightState = HueLightState(),
)

@Serializable
internal data class HueGroup(
    val name: String = "",
    val type: String = "",
    val lights: List<String> = emptyList(),
    val state: HueGroupState? = null,
)

@Serializable
internal data class HueGroupState(
    @SerialName("any_on") val anyOn: Boolean? = null,
)

data class UiRoom(
    val id: String,
    val name: String,
    val anyOn: Boolean,
    val lightIds: List<String> = emptyList(),
)

@Serializable
internal data class HueScene(
    val name: String = "",
    val type: String = "",
    val group: String? = null,
)

data class UiScene(val id: String, val name: String, val roomId: String)

/** Bridge error code returned when the link button has not been pressed yet. */
internal const val HUE_LINK_BUTTON_NOT_PRESSED = 101
internal const val HUE_UNAUTHORIZED_USER = 1
