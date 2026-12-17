package com.neekhar.pccontrol.core.platform

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Test

class PushManagerPayloadTest {

    @Test
    fun encodeRegisterPayloadIncludesPcControlAppIdentifier() {
        val raw = PushManager.encodeRegisterPayload(
            token = "fcm-token-1234567890",
            name = "Samsung Galaxy S24",
        )
        val obj = Json.parseToJsonElement(raw).jsonObject
        assertEquals("fcm-token-1234567890", obj["token"]?.jsonPrimitive?.content)
        assertEquals("Samsung Galaxy S24", obj["name"]?.jsonPrimitive?.content)
        assertEquals("pccontrol", obj["app"]?.jsonPrimitive?.content)
    }
}
