package com.telnyx.webrtc.common.notification

import android.content.Context
import android.content.SharedPreferences
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import timber.log.Timber
import java.util.UUID

/**
 * Tiny key-value backing for [IncomingPushIdStore], injected so the correlation logic
 * stays testable without an Android runtime.
 */
internal interface IncomingPushIdKv {
    fun readJson(): String?
    fun writeJson(value: String)
}

/**
 * Remembers which push_id presented the incoming-call notification for a Telnyx call,
 * so a later cleanup push (missed call, answered elsewhere) can carry
 * `extra.incoming_push_id` on every observation it produces.
 *
 * Only call_id and push_id are stored; nothing else. Entries expire after 24 h and the
 * store is bounded, evicting the oldest first. The mapping survives process restarts
 * through the Android key-value store.
 */
internal class IncomingPushIdStore(private val kv: IncomingPushIdKv) {

    /** call_id -> push_id entry, with the wall-clock time the correlation was written. */
    private data class Entry(val pushId: String, val savedAtEpochMs: Long)

    private val lock = Any()

    /** Remembers [pushId] for [callId] (re-remembering refreshes the timestamp). */
    fun remember(callId: UUID, pushId: String, nowMs: Long) {
        synchronized(lock) {
            val entries = decode(kv.readJson())
            pruneExpired(entries, nowMs)
            entries.remove(callId.toString())
            entries[callId.toString()] = Entry(pushId, nowMs)
            evictOldestWhileOverBound(entries)
            kv.writeJson(encode(entries))
        }
    }

    /** Returns the remembered push_id for [callId], or null when unknown or expired. */
    fun lookup(callId: UUID, nowMs: Long): String? = synchronized(lock) {
        val entry = decodedEntry(callId, nowMs) ?: return null
        entry.pushId
    }

    /** The stored entry when present and not yet expired, otherwise null. */
    private fun decodedEntry(callId: UUID, nowMs: Long): Entry? = synchronized(lock) {
        val entries = decode(kv.readJson())
        val entry = entries[callId.toString()]
        if (entry == null || nowMs - entry.savedAtEpochMs >= TTL_MS) null else entry
    }

    internal fun size(nowMs: Long): Int {
        synchronized(lock) {
            val entries = decode(kv.readJson())
            pruneExpired(entries, nowMs)
            return entries.size
        }
    }

    private fun pruneExpired(entries: LinkedHashMap<String, Entry>, nowMs: Long) {
        val iterator = entries.entries.iterator()
        while (iterator.hasNext()) {
            if (nowMs - iterator.next().value.savedAtEpochMs >= TTL_MS) iterator.remove()
        }
    }

    private fun evictOldestWhileOverBound(entries: LinkedHashMap<String, Entry>) {
        while (entries.size > MAX_ENTRIES) {
            val oldest = entries.entries.minByOrNull { it.value.savedAtEpochMs } ?: return
            entries.remove(oldest.key)
        }
    }

    private fun encode(entries: LinkedHashMap<String, Entry>): String {
        val json = JsonObject()
        entries.forEach { (callId, entry) ->
            val value = JsonObject()
            value.addProperty(PROPERTY_PUSH_ID, entry.pushId)
            value.addProperty(PROPERTY_SAVED_AT, entry.savedAtEpochMs)
            json.add(callId, value)
        }
        return json.toString()
    }

    private fun decode(json: String?): LinkedHashMap<String, Entry> {
        val raw = json?.takeIf { it.isNotBlank() } ?: return LinkedHashMap()
        return runCatching { parseEntries(raw) }
            .onFailure { Timber.w(it, "Ignoring unreadable incoming push id store") }
            .getOrDefault(LinkedHashMap())
    }

    private fun parseEntries(raw: String): LinkedHashMap<String, Entry> {
        val element = JsonParser.parseString(raw)
        val obj = element.takeIf { it.isJsonObject }?.asJsonObject ?: return LinkedHashMap()
        val entries = LinkedHashMap<String, Entry>()
        obj.entrySet().forEach { (callId, value) ->
            if (!value.isJsonObject) return@forEach
            val fields = value.asJsonObject
            val pushId = fields.get(PROPERTY_PUSH_ID)?.takeIf { it.isJsonPrimitive }?.asString
            val savedAt = fields.get(PROPERTY_SAVED_AT)?.takeIf { it.isJsonPrimitive }?.asLong
            if (pushId != null && savedAt != null) entries[callId] = Entry(pushId, savedAt)
        }
        return entries
    }

    companion object {
        private const val PROPERTY_PUSH_ID = "pushId"
        private const val PROPERTY_SAVED_AT = "savedAtEpochMs"
        private const val PREFS_NAME = "telnyx_push_correlation"
        private const val PREFS_KEY = "incoming_push_ids"
        internal const val MAX_ENTRIES = 32
        internal const val TTL_MS = 24L * 60 * 60 * 1000

        /** Android-backed key-value storage for the correlation mapping. */
        fun sharedPreferencesKv(prefs: SharedPreferences): IncomingPushIdKv =
            object : IncomingPushIdKv {
                override fun readJson(): String? = prefs.getString(PREFS_KEY, null)
                override fun writeJson(value: String) {
                    prefs.edit().putString(PREFS_KEY, value).apply()
                }
            }

        /** Store instance over the dedicated preferences file. */
        fun from(context: Context): IncomingPushIdStore =
            IncomingPushIdStore(
                sharedPreferencesKv(
                    context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE),
                ),
            )
    }
}
