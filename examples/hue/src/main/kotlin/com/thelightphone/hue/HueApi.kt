package com.thelightphone.hue

import io.ktor.client.HttpClient
import io.ktor.client.call.body
import io.ktor.client.engine.okhttp.OkHttp
import io.ktor.client.plugins.contentnegotiation.ContentNegotiation
import io.ktor.client.request.get
import io.ktor.client.request.post
import io.ktor.client.request.put
import io.ktor.client.request.setBody
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.contentType
import io.ktor.serialization.kotlinx.json.json
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlin.math.roundToInt

/** Thrown when the bridge reports that the physical link button has not been pressed yet. */
internal class LinkButtonNotPressedException : Exception("Press the link button on your Hue bridge.")

/** Thrown when the stored application key is no longer accepted by the bridge. */
internal class UnauthorizedException : Exception("This bridge no longer recognizes the tool.")

@Serializable
private data class CreateUserRequest(
    val devicetype: String,
    val generateclientkey: Boolean = true,
)

@Serializable
private data class OnStateRequest(val on: Boolean)

internal val HUE_BRIGHTNESS_RANGE = 1..254

@Serializable
internal data class BrightnessIncrementRequest(@SerialName("bri_inc") val delta: Int) {
    init {
        require(delta != 0 && delta in -HUE_BRIGHTNESS_RANGE.last..HUE_BRIGHTNESS_RANGE.last)
    }
}

@Serializable
private data class RecallSceneRequest(val scene: String)

internal class HueApi {
    private val json = Json {
        ignoreUnknownKeys = true
        isLenient = true
    }

    // Public HTTPS with a normal CA-signed cert — uses the platform trust store.
    private val cloudClient = HttpClient(OkHttp) {
        install(ContentNegotiation) { json(json) }
    }

    private suspend fun <T> withBridgeClient(
        expectedBridgeId: String?,
        request: suspend (HttpClient) -> T,
    ): T {
        require(expectedBridgeId == null || isHueBridgeId(expectedBridgeId))
        return HttpClient(OkHttp) {
            followRedirects = false
            engine { preconfigured = HueBridgeTls.bridgeClient(expectedBridgeId) }
            install(ContentNegotiation) { json(json) }
        }.use { request(it) }
    }

    suspend fun discoverBridges(): Result<List<DiscoveredBridge>> = runCatching {
        cloudClient.get("https://discovery.meethue.com/")
            .body<List<DiscoveredBridge>>()
            .filter { it.internalipaddress.isNotBlank() }
    }

    suspend fun fetchConfig(ip: String, bridgeId: String): Result<HueConfig> =
        runCatching { readConfig(ip, bridgeId) }

    private suspend fun readConfig(ip: String, expectedBridgeId: String?): HueConfig =
        withBridgeClient(expectedBridgeId) { it.get("https://$ip/api/config").body<HueConfig>() }

    /** Manual setup learns the ID from uncredentialed config, then verifies it before pairing. */
    suspend fun pair(ip: String, discoveredId: String?): Result<Pair<String, HueCreatedUser>> = runCatching {
        val bridgeId = discoveredId ?: readConfig(ip, expectedBridgeId = null).bridgeid
        check(isHueBridgeId(bridgeId)) { "Could not verify the identity of this Hue bridge." }
        val body = withBridgeClient(bridgeId) { client ->
            client.post("https://$ip/api") {
                contentType(ContentType.Application.Json)
                setBody(
                    CreateUserRequest(
                        devicetype = "light_phone_3#hue tool",
                        generateclientkey = true,
                    ),
                )
            }.bodyAsText()
        }

        val results = json.decodeFromString<List<HueCommandResult>>(body)
        val created = results.firstNotNullOfOrNull { it.success }
        if (created != null && created.username.isNotBlank()) {
            return@runCatching bridgeId to created
        }
        val error = results.firstNotNullOfOrNull { it.error }
        if (error?.type == HUE_LINK_BUTTON_NOT_PRESSED) {
            throw LinkButtonNotPressedException()
        }
        throw IllegalStateException(error?.description?.ifBlank { null } ?: "Unable to pair with bridge.")
    }

    suspend fun listLights(ip: String, bridgeId: String, appKey: String): Result<List<UiLight>> = runCatching {
        val body = withBridgeClient(bridgeId) { it.get("https://$ip/api/$appKey/lights").bodyAsText() }
        decodeHueLights(json, body)
    }

    suspend fun listRooms(ip: String, bridgeId: String, appKey: String): Result<List<UiRoom>> = runCatching {
        val body = withBridgeClient(bridgeId) { it.get("https://$ip/api/$appKey/groups").bodyAsText() }
        decodeHueRooms(json, body)
    }

    suspend fun listScenes(ip: String, bridgeId: String, appKey: String): Result<List<UiScene>> = runCatching {
        val body = withBridgeClient(bridgeId) { it.get("https://$ip/api/$appKey/scenes").bodyAsText() }
        decodeHueScenes(json, body)
    }

    suspend fun setLightOn(ip: String, bridgeId: String, appKey: String, lightId: String, on: Boolean): Result<Unit> =
        setLightState(ip, bridgeId, appKey, lightId, OnStateRequest(on))

    suspend fun adjustLightBrightness(ip: String, bridgeId: String, appKey: String, lightId: String, delta: Int): Result<Unit> =
        setLightState(ip, bridgeId, appKey, lightId, BrightnessIncrementRequest(delta))

    private suspend inline fun <reified T : Any> setLightState(
        ip: String,
        bridgeId: String,
        appKey: String,
        lightId: String,
        state: T,
    ): Result<Unit> =
        runCatching {
            val body = withBridgeClient(bridgeId) { client ->
                client.put("https://$ip/api/$appKey/lights/$lightId/state") {
                    contentType(ContentType.Application.Json)
                    setBody(state)
                }.bodyAsText()
            }
            throwOnHueError(json, body)
        }

    /** Group 0 is the special "all lights" group on every bridge. */
    suspend fun setAllLightsOn(ip: String, bridgeId: String, appKey: String, on: Boolean): Result<Unit> =
        setGroupOn(ip, bridgeId, appKey, "0", on)

    suspend fun setGroupOn(ip: String, bridgeId: String, appKey: String, groupId: String, on: Boolean): Result<Unit> =
        setGroupAction(ip, bridgeId, appKey, groupId, OnStateRequest(on))

    suspend fun adjustGroupBrightness(ip: String, bridgeId: String, appKey: String, groupId: String, delta: Int): Result<Unit> =
        setGroupAction(ip, bridgeId, appKey, groupId, BrightnessIncrementRequest(delta))

    suspend fun recallScene(ip: String, bridgeId: String, appKey: String, scene: UiScene): Result<Unit> =
        setGroupAction(ip, bridgeId, appKey, scene.roomId, RecallSceneRequest(scene.id))

    private suspend inline fun <reified T : Any> setGroupAction(
        ip: String,
        bridgeId: String,
        appKey: String,
        groupId: String,
        action: T,
    ): Result<Unit> = runCatching {
        val body = withBridgeClient(bridgeId) { client ->
            client.put("https://$ip/api/$appKey/groups/$groupId/action") {
                contentType(ContentType.Application.Json)
                setBody(action)
            }.bodyAsText()
        }
        throwOnHueError(json, body)
    }

    fun close() {
        cloudClient.close()
    }
}

internal fun decodeHueLights(json: Json, body: String): List<UiLight> {
    throwOnHueError(json, body)
    return json.decodeFromString<Map<String, HueLight>>(body)
        .map { (id, light) ->
            UiLight(
                id = id,
                name = light.name.ifBlank { "Light $id" },
                on = light.state.on,
                reachable = light.state.reachable,
                brightness = light.state.bri?.takeIf { it in HUE_BRIGHTNESS_RANGE },
            )
        }
        .sortedBy { it.name.lowercase() }
}

internal fun decodeHueRooms(json: Json, body: String): List<UiRoom> {
    throwOnHueError(json, body)
    return json.decodeFromString<Map<String, HueGroup>>(body)
        .mapNotNull { (id, group) ->
            val anyOn = group.state?.anyOn
            if (group.type != "Room" || anyOn == null) null
            else UiRoom(
                id = id,
                name = group.name.ifBlank { "Room $id" },
                anyOn = anyOn,
                lightIds = group.lights.filter { it.isNotBlank() }.distinct(),
            )
        }
        .sortedBy { it.name.lowercase() }
}

internal fun decodeHueScenes(json: Json, body: String): List<UiScene> {
    throwOnHueError(json, body)
    return json.decodeFromString<Map<String, HueScene>>(body)
        .mapNotNull { (id, scene) ->
            val group = scene.group
            if (scene.type != "GroupScene" || group.isNullOrBlank() || scene.name.isBlank() || id.isBlank()) null
            else UiScene(id, scene.name, group)
        }
        .sortedBy { it.name.lowercase() }
}

internal fun throwOnHueError(json: Json, body: String) {
    if (!body.trimStart().startsWith("[")) return
    val results = runCatching { json.decodeFromString<List<HueCommandResult>>(body) }.getOrNull()
        ?: return
    val error = results.firstNotNullOfOrNull { it.error } ?: return
    when (error.type) {
        HUE_UNAUTHORIZED_USER -> throw UnauthorizedException()
        HUE_LINK_BUTTON_NOT_PRESSED -> throw LinkButtonNotPressedException()
        else -> throw IllegalStateException(error.description.ifBlank { "Bridge rejected the request." })
    }
}

data class UiLight(
    val id: String,
    val name: String,
    val on: Boolean,
    val reachable: Boolean,
    val brightness: Int? = null,
) {
    internal val adjustableBrightness: Int? get() = brightness.takeIf { on && reachable }
}

internal fun UiRoom.adjustableBrightness(lightsById: Map<String, UiLight>): Int? {
    if (!anyOn) return null
    val values = lightIds.asSequence()
        .distinct()
        .mapNotNull { lightsById[it]?.adjustableBrightness }
        .toList()
    if (values.isEmpty()) return null
    return values.average().roundToInt().coerceIn(HUE_BRIGHTNESS_RANGE)
}
