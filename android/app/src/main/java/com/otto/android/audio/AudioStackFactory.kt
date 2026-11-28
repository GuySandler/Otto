package com.otto.android.audio

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob

/**
 * The single wiring point OttoApplication uses: VAD + mic + speaker, hooked to the
 * same events/state the client owns. The mic reader lives on its own supervised IO
 * scope so a capture failure can never take the app scope down with it.
 */
fun createAudioStack(events: VadEvents, state: OttoAudioState, initialConfig: VadConfig): AudioStack {
    val vad = VadImpl(initialConfig, events, state)
    val mic = MicEngineImpl(vad, CoroutineScope(SupervisorJob() + Dispatchers.IO))
    val speaker = SpeakerImpl()
    return AudioStack(mic, vad, speaker)
}
