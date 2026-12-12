package com.telnyx.webrtc.sdk.observability

import android.media.AudioManager
import com.telnyx.webrtc.lib.audio.WebRtcAudioUtils

/**
 * JS input_settings.sample_rate / channel_count for the microphone the SDK actually records with.
 *
 * The SDK builds its shared PeerConnectionFactory without setAudioDeviceModule (Peer.buildSharedPeerConnectionFactory),
 * so libwebrtc (telnyx-android-webrtc-library 1.2.0) creates the default
 * `JavaAudioDeviceModule.builder(appContext).createAudioDeviceModule()`: mono input (useStereoInput=false) at
 * `WebRtcAudioManager.getSampleRate(audioManager)`, i.e. 8000 Hz on an emulator, otherwise the AudioManager
 * OUTPUT_SAMPLE_RATE property, falling back to 16000 Hz. That method is package-private in the library, so this
 * reads the same AudioManager property with the same rules. Keep it in step if the SDK ever supplies its own ADM.
 */
internal object V2AudioInputFormat {
    private const val EMULATOR_SAMPLE_RATE_HZ = 8000
    private const val DEFAULT_SAMPLE_RATE_HZ = 16000
    /** Default ADM records mono (JavaAudioDeviceModule.Builder.useStereoInput defaults to false). */
    const val CHANNEL_COUNT = 1

    fun sampleRateHz(audioManager: AudioManager?, emulator: Boolean = runCatching {
        WebRtcAudioUtils.runningOnEmulator()
    }.getOrDefault(false)): Int? = when {
        emulator -> EMULATOR_SAMPLE_RATE_HZ
        audioManager == null -> null
        else -> outputSampleRateHz(audioManager)
    }

    /** OUTPUT_SAMPLE_RATE when it parses to a positive rate, else 16 kHz; null when the AudioManager read throws. */
    private fun outputSampleRateHz(manager: AudioManager): Int? =
        runCatching { manager.getProperty(AudioManager.PROPERTY_OUTPUT_SAMPLE_RATE) }
            .map { property -> property?.toIntOrNull()?.takeIf { it > 0 } ?: DEFAULT_SAMPLE_RATE_HZ }
            .getOrNull()
}
