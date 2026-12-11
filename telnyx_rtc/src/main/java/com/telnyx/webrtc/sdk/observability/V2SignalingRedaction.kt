package com.telnyx.webrtc.sdk.observability

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import java.util.Locale

/**
 * Telemetry-only redaction of a raw signaling frame copy (V2 parity gap #7): the login
 * message carries the Android push token under `params.userVariables.push_device_token`
 * and the shared runtime sanitizer only knows credential-like keys, so the token would be
 * reported verbatim. Only the telemetry copy is redacted; the frame sent to the server is
 * untouched.
 */
internal object V2SignalingRedaction {
    /** Same value and style as [V2RawClientOptions] and the shared runtime sanitizer. */
    private const val REDACTED = "[REDACTED]"

    /**
     * Canonical form of the push-device-token keys: case folded, `-` and `_` separators
     * ignored, so `push_device_token` and `pushDeviceToken` compare equal.
     */
    private const val PUSH_DEVICE_TOKEN_KEY = "pushdevicetoken"

    /** A copy of [raw] where every non-empty push-device-token value is `[REDACTED]`, at any depth. */
    fun sanitized(raw: JsonObject): JsonObject = JsonObject(raw.mapValues { (key, value) -> clean(key, value) })

    private fun clean(key: String, value: JsonElement): JsonElement = when {
        isPushDeviceTokenKey(key) && !isEmpty(value) -> JsonPrimitive(REDACTED)
        value is JsonObject -> sanitized(value)
        value is JsonArray -> JsonArray(value.map { clean("", it) })
        else -> value
    }

    private fun isPushDeviceTokenKey(key: String): Boolean = canonicalKey(key) == PUSH_DEVICE_TOKEN_KEY

    private fun canonicalKey(key: String): String {
        val builder = StringBuilder(key.length)
        key.forEach { character ->
            if (character != '-' && character != '_') builder.append(character.lowercaseChar())
        }
        return builder.toString()
    }

    private fun isEmpty(value: JsonElement): Boolean =
        value is JsonNull || (value is JsonPrimitive && value.isString && value.content.isEmpty())
}
