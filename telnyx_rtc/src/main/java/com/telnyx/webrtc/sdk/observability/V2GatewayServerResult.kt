package com.telnyx.webrtc.sdk.observability

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

private const val REPORT_ID_KEEP_HEAD = 10
private const val REPORT_ID_KEEP_TAIL = 4
private const val MAX_SERVER_RESULT_VALUE = 256
private val SERVER_RESULT_KEYS = listOf("call_report_id", "dc", "region", "state")

/**
 * JS gateway_check_succeeded.extra.server_result: an allowlist of the gateway answer's
 * params (state, region, dc, call_report_id). The call report id is a bearer-like token,
 * so it is shortened exactly like the JS SDK (first 10 + "..." + last 4).
 */
internal fun v2GatewayServerResult(json: String?): JsonObject? {
    val params = json?.let { runCatching { Json.parseToJsonElement(it) as? JsonObject }.getOrNull() } ?: return null
    val picked = buildJsonObject {
        for (key in SERVER_RESULT_KEYS) {
            val value = (params[key] as? JsonPrimitive)?.takeIf { it.isString }?.content ?: continue
            put(key, if (key == "call_report_id") shortenedReportId(value) else value.take(MAX_SERVER_RESULT_VALUE))
        }
    }
    return picked.takeIf { it.isNotEmpty() }
}

private fun shortenedReportId(value: String): String =
    if (value.length <= REPORT_ID_KEEP_HEAD + REPORT_ID_KEEP_TAIL) "..."
    else value.take(REPORT_ID_KEEP_HEAD) + "..." + value.takeLast(REPORT_ID_KEEP_TAIL)
