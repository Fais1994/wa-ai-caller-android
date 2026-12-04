package com.faissal.waai

/** A voice brain for the call: takes the other person's audio, produces the AI's voice. */
interface AiEngine {
    interface Callbacks {
        fun onReady()
        fun onAudio(b64Pcm16: String, sampleRate: Int)
        fun onInterrupt()
        fun onTranscript(who: String, text: String)
        fun onEndCall()
        fun onStatus(text: String)
    }

    fun start(systemPrompt: String, cb: Callbacks)
    /** 16 kHz mono 16-bit little-endian PCM of the other person. */
    fun sendAudio(pcm: ByteArray)
    /** Make the AI talk now (call just connected, or "speak now"). Returns false if not ready yet. */
    fun kickoff(): Boolean
    fun stop()
}
