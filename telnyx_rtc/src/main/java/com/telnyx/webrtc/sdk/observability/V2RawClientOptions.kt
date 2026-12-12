package com.telnyx.webrtc.sdk.observability

import com.telnyx.webrtc.sdk.TelnyxClient
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import java.util.Locale

/**
 * JS parity (`@telnyx/webrtc-telemetry` rawClientOptions): sdk_creation_started.raw_client_options
 * carries the client options as the app set them, with credentials taken out. On Android these are
 * the construction-time TelnyxClient options; login configuration (credentials included) comes
 * later through connect() and is never read here.
 */
internal object V2RawClientOptions {
    /** The credential-like keys JS redacts at any depth (isSecretKey). */
    private val SECRET_KEYS = setOf("password", "passwd", "token", "login_token", "telemetry_token",
        "access_token", "refresh_token", "jwt", "authorization", "sip_password")
    private const val REDACTED = "[REDACTED]"

    fun of(client: TelnyxClient): JsonObject = sanitized(buildJsonObject {
        put("sdkIdentity", buildJsonObject {
            put("name", client.sdkIdentity.name)
            put("version", client.sdkIdentity.version)
        })
        put("useTrickleIce", client.getUseTrickleIce())
        put("prefetchIceCandidates", client.prefetchIceCandidates)
        put("forceRelayCandidate", client.getForceRelayCandidate())
        client.providedTurn?.let { put("turn", it) }
        client.providedStun?.let { put("stun", it) }
    })

    /** A non-empty credential value keeps only [REDACTED], at any depth. */
    fun sanitized(options: JsonObject): JsonObject = JsonObject(options.mapValues { (key, value) -> clean(key, value) })

    private fun clean(key: String, value: JsonElement): JsonElement = when {
        isSecretKey(key) && !isEmpty(value) -> JsonPrimitive(REDACTED)
        value is JsonObject -> sanitized(value)
        value is JsonArray -> JsonArray(value.map { clean("", it) })
        else -> value
    }

    private fun isEmpty(value: JsonElement): Boolean =
        value is JsonNull || (value is JsonPrimitive && value.isString && value.content.isEmpty())

    private fun isSecretKey(key: String): Boolean =
        key.lowercase(Locale.ROOT).replace('-', '_') in SECRET_KEYS
}
