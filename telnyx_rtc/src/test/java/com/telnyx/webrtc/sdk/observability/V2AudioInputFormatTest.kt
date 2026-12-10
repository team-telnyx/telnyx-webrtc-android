@file:Suppress("FunctionNaming", "MagicNumber")

package com.telnyx.webrtc.sdk.observability

import android.media.AudioManager
import io.mockk.every
import io.mockk.mockk
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/** input_settings.sample_rate / channel_count follow the default libwebrtc ADM the SDK records with. */
class V2AudioInputFormatTest {
    private fun manager(rate: String?) = mockk<AudioManager>().also {
        every { it.getProperty(AudioManager.PROPERTY_OUTPUT_SAMPLE_RATE) } returns rate
    }

    @Test fun `device rate comes from the AudioManager output sample rate property`() {
        assertEquals(48000, V2AudioInputFormat.sampleRateHz(manager("48000"), emulator = false))
    }

    @Test fun `missing property falls back to the ADM default 16 kHz`() {
        assertEquals(16000, V2AudioInputFormat.sampleRateHz(manager(null), emulator = false))
        assertEquals(16000, V2AudioInputFormat.sampleRateHz(manager("garbage"), emulator = false))
    }

    @Test fun `emulator is pinned to 8 kHz like the ADM`() {
        assertEquals(8000, V2AudioInputFormat.sampleRateHz(manager("48000"), emulator = true))
    }

    @Test fun `no audio manager stays unknown and input is mono`() {
        assertNull(V2AudioInputFormat.sampleRateHz(null, emulator = false))
        assertEquals(1, V2AudioInputFormat.CHANNEL_COUNT)
    }
}
