package com.thelightphone.hue

import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

class HueApiTest {
    private val json = Json { ignoreUnknownKeys = true }

    @Test
    fun onlyTheUnauthorizedUserCodeRejectsTheSavedKey() {
        assertFailsWith<UnauthorizedException> {
            throwOnHueError(json, """[{"error":{"type":1,"description":"user not recognized"}}]""")
        }
        val otherError = assertFailsWith<IllegalStateException> {
            throwOnHueError(json, """[{"error":{"type":3,"description":"unauthorized resource"}}]""")
        }
        assertEquals("unauthorized resource", otherError.message)
    }

    @Test
    fun successfulReadsAndCommandsAreNotErrors() {
        throwOnHueError(json, """{"1":{"name":"Lamp"}}""")
        throwOnHueError(json, """[{"success":{"/lights/1/state/on":true}}]""")
    }

    @Test
    fun brightnessIsAdjustableOnlyForReachableDimmableLightsThatAreOn() {
        val lights = decodeHueLights(
            json,
            """
                {
                    "1":{"name":"Lamp","state":{"on":true,"bri":120}},
                    "2":{"name":"Outlet","state":{"on":true}},
                    "3":{"name":"Offline","state":{"on":true,"reachable":false,"bri":100}},
                    "4":{"name":"Off","state":{"on":false,"bri":90}},
                    "5":{"name":"Invalid","state":{"on":true,"bri":255}}
                }
            """,
        ).associateBy { it.id }
        assertEquals(120, lights.getValue("1").adjustableBrightness)
        assertEquals(null, lights.getValue("2").brightness)
        assertEquals(100, lights.getValue("3").brightness)
        assertEquals(null, lights.getValue("3").adjustableBrightness)
        assertEquals(90, lights.getValue("4").brightness)
        assertEquals(null, lights.getValue("4").adjustableBrightness)
        assertEquals(null, lights.getValue("5").brightness)
    }

    @Test
    fun brightnessRequestAdjustsBrightnessRelativelyWithoutSettingPower() {
        assertEquals("""{"bri_inc":-25}""", json.encodeToString(BrightnessIncrementRequest(-25)))
        assertEquals("""{"bri_inc":25}""", json.encodeToString(BrightnessIncrementRequest(25)))
        assertFailsWith<IllegalArgumentException> { BrightnessIncrementRequest(0) }
        assertFailsWith<IllegalArgumentException> { BrightnessIncrementRequest(-255) }
        assertFailsWith<IllegalArgumentException> { BrightnessIncrementRequest(255) }
    }

    @Test
    fun onlyRoomsWithKnownPowerStateAreListedInNameOrder() {
        val rooms = decodeHueRooms(
            json,
            """
                {
                    "7":{"type":"Room","name":"Living room","state":{"any_on":true,"all_on":false}},
                    "2":{"type":"Room","name":"Kitchen","state":{"any_on":false,"all_on":false}},
                    "3":{"type":"Zone","name":"Upstairs","state":{"any_on":true}},
                    "4":{"type":"LightGroup","name":"Other lights","state":{"any_on":true}},
                    "5":{"type":"Room","name":"Missing state"}
                }
            """,
        )
        assertEquals(
            listOf(UiRoom("2", "Kitchen", false), UiRoom("7", "Living room", true)),
            rooms,
        )
    }

    @Test
    fun emptyGroupListIsSupportedAndBridgeErrorsAreNotRooms() {
        assertEquals(emptyList<UiRoom>(), decodeHueRooms(json, "{}"))
        assertFailsWith<IllegalStateException> {
            decodeHueRooms(json, """[{"error":{"type":3,"description":"Resource not available"}}]""")
        }
    }

    @Test
    fun roomBrightnessAveragesReachableOnDimmableLightsOnly() {
        val rooms = decodeHueRooms(
            json,
            """
                {
                    "1":{"type":"Room","name":"Living room","lights":["1","2","3","4","5","1"," "],"state":{"any_on":true}},
                    "2":{"type":"Room","name":"Bedroom","lights":["1"],"state":{"any_on":false}},
                    "3":{"type":"Room","name":"Garage","lights":["3","4","5"],"state":{"any_on":true}},
                    "4":{"type":"Room","name":"Hallway","lights":[],"state":{"any_on":true}}
                }
            """,
        ).associateBy { it.id }
        val lightsById = listOf(
            UiLight("1", "Lamp", on = true, reachable = true, brightness = 120),
            UiLight("2", "Floor", on = true, reachable = true, brightness = 200),
            UiLight("3", "Outlet", on = true, reachable = true, brightness = null),
            UiLight("4", "Offline", on = true, reachable = false, brightness = 254),
            UiLight("5", "Off", on = false, reachable = true, brightness = 254),
        ).associateBy { it.id }

        assertEquals(listOf("1", "2", "3", "4", "5"), rooms.getValue("1").lightIds)
        assertEquals(160, rooms.getValue("1").adjustableBrightness(lightsById))
        assertEquals(null, rooms.getValue("2").adjustableBrightness(lightsById))
        assertEquals(null, rooms.getValue("3").adjustableBrightness(lightsById))
        assertEquals(null, rooms.getValue("4").adjustableBrightness(lightsById))
    }

    @Test
    fun onlyNamedGroupScenesWithAGroupAreListedInNameOrder() {
        val scenes = decodeHueScenes(
            json,
            """
                {
                    "night":{"name":"Nightlight","type":"GroupScene","group":"7","recycle":false},
                    "bright":{"name":"Bright","type":"GroupScene","group":"2"},
                    "legacy":{"name":"Legacy","type":"LightScene","lights":["1"]},
                    "unassigned":{"name":"Unassigned","type":"GroupScene"},
                    "unnamed":{"name":" ","type":"GroupScene","group":"7"}
                }
            """,
        )
        assertEquals(
            listOf(UiScene("bright", "Bright", "2"), UiScene("night", "Nightlight", "7")),
            scenes,
        )
    }

    @Test
    fun emptyScenesAreSupportedAndUnauthorizedBridgeRequiresPairing() {
        assertEquals(emptyList<UiScene>(), decodeHueScenes(json, "{}"))
        assertFailsWith<UnauthorizedException> {
            decodeHueScenes(json, """[{"error":{"type":1,"description":"unauthorized user"}}]""")
        }
    }
}
