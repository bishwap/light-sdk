package com.thelightphone.hue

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
