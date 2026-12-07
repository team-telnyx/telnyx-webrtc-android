@file:Suppress("MagicNumber")

package com.telnyx.webrtc.common.notification

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.UUID

/**
 * The correlation store must survive process restarts, expire after 24 h, stay bounded
 * by evicting the oldest entry first, and never invent a mapping it was not given.
 */
class IncomingPushIdStoreTest {

    private class FakeKv(initial: String? = null) : IncomingPushIdKv {
        var json: String? = initial
        override fun readJson(): String? = json
        override fun writeJson(value: String) { json = value }
    }

    private val baseTimeMs = 1_700_000_000_000L

    @Test fun `remember then lookup returns the push id`() {
        val callId = UUID.randomUUID()
        val store = IncomingPushIdStore(FakeKv())
        store.remember(callId, "incoming-push-1", baseTimeMs)
        assertEquals("incoming-push-1", store.lookup(callId, baseTimeMs + 1))
    }

    @Test fun `unknown call id has no mapping`() {
        val store = IncomingPushIdStore(FakeKv())
        assertNull(store.lookup(UUID.randomUUID(), baseTimeMs))
    }

    @Test fun `lookup expires after the ttl`() {
        val callId = UUID.randomUUID()
        val store = IncomingPushIdStore(FakeKv())
        store.remember(callId, "incoming-push-1", baseTimeMs)
        assertEquals("incoming-push-1", store.lookup(callId, baseTimeMs + IncomingPushIdStore.TTL_MS - 1))
        assertNull(store.lookup(callId, baseTimeMs + IncomingPushIdStore.TTL_MS))
    }

    @Test fun `entries are bounded and the oldest is evicted first`() {
        val kv = FakeKv()
        val store = IncomingPushIdStore(kv)
        val callIds = (1..IncomingPushIdStore.MAX_ENTRIES + 1).map { UUID.randomUUID() }
        callIds.forEachIndexed { index, callId ->
            store.remember(callId, "push-$index", baseTimeMs + index)
        }
        assertNull(store.lookup(callIds.first(), baseTimeMs + 100))
        assertEquals("push-1", store.lookup(callIds[1], baseTimeMs + 100))
        assertEquals("push-${callIds.size - 1}", store.lookup(callIds.last(), baseTimeMs + 100))
        assertEquals(IncomingPushIdStore.MAX_ENTRIES, store.size(baseTimeMs + 100))
    }

    @Test fun `eviction drops the oldest timestamp, not the first inserted`() {
        val store = IncomingPushIdStore(FakeKv())
        val callIds = (1..IncomingPushIdStore.MAX_ENTRIES - 1).map { UUID.randomUUID() }
        callIds.forEachIndexed { index, callId ->
            store.remember(callId, "push-$index", baseTimeMs + 2000 + index)
        }
        val older = UUID.randomUUID()
        store.remember(older, "push-older", baseTimeMs + 1000)
        val last = UUID.randomUUID()
        store.remember(last, "push-last", baseTimeMs + 2000)
        assertNull(store.lookup(older, baseTimeMs + 3000))
        assertEquals("push-0", store.lookup(callIds.first(), baseTimeMs + 3000))
        assertEquals("push-last", store.lookup(last, baseTimeMs + 3000))
        assertEquals(IncomingPushIdStore.MAX_ENTRIES, store.size(baseTimeMs + 3000))
    }

    @Test fun `expired entries are pruned on the next write`() {
        val kv = FakeKv()
        val store = IncomingPushIdStore(kv)
        val expired = UUID.randomUUID()
        val fresh = UUID.randomUUID()
        store.remember(expired, "push-expired", baseTimeMs)
        store.remember(fresh, "push-fresh", baseTimeMs + IncomingPushIdStore.TTL_MS + 1)
        assertNull(store.lookup(expired, baseTimeMs + IncomingPushIdStore.TTL_MS + 1))
        assertEquals("push-fresh", store.lookup(fresh, baseTimeMs + IncomingPushIdStore.TTL_MS + 1))
        assertEquals(1, store.size(baseTimeMs + IncomingPushIdStore.TTL_MS + 1))
        assertFalse(kv.json!!.contains(expired.toString()))
        assertTrue(kv.json!!.contains(fresh.toString()))
    }

    @Test fun `re-remembering a call updates the push id and the timestamp`() {
        val callId = UUID.randomUUID()
        val store = IncomingPushIdStore(FakeKv())
        store.remember(callId, "push-old", baseTimeMs)
        store.remember(callId, "push-new", baseTimeMs + 5)
        assertEquals(1, store.size(baseTimeMs + 6))
        assertEquals("push-new", store.lookup(callId, baseTimeMs + 5 + IncomingPushIdStore.TTL_MS - 1))
    }

    @Test fun `a new store instance over the same storage sees remembered entries`() {
        val kv = FakeKv()
        val callId = UUID.randomUUID()
        IncomingPushIdStore(kv).remember(callId, "incoming-push-9", baseTimeMs)
        val restarted = IncomingPushIdStore(kv)
        assertEquals("incoming-push-9", restarted.lookup(callId, baseTimeMs + 1))
    }

    @Test fun `unreadable stored json degrades to no mapping`() {
        val store = IncomingPushIdStore(FakeKv("not-json"))
        assertNull(store.lookup(UUID.randomUUID(), baseTimeMs))
    }
}
