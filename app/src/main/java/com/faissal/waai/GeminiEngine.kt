package com.faissal.waai

import android.util.Base64
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okio.ByteString
import org.json.JSONArray
import org.json.JSONObject
import java.util.concurrent.TimeUnit

/** Cloud voice: Gemini Live over a WebSocket (free tier works). */
class GeminiEngine(
    private val apiKey: String,
    private val model: String,
    private val voice: String,
) : AiEngine {
    private val client = OkHttpClient.Builder()
        .readTimeout(0, TimeUnit.MILLISECONDS)
        .pingInterval(20, TimeUnit.SECONDS)
        .build()
    private var ws: WebSocket? = null
    @Volatile private var ready = false
    private val pending = ArrayList<String>()
    private var cb: AiEngine.Callbacks? = null

    override fun start(systemPrompt: String, cb: AiEngine.Callbacks) {
        this.cb = cb
        val url = "wss://generativelanguage.googleapis.com/ws/" +
            "google.ai.generativelanguage.v1beta.GenerativeService.BidiGenerateContent?key=" + apiKey
        ws = client.newWebSocket(Request.Builder().url(url).build(), object : WebSocketListener() {
            override fun onOpen(webSocket: WebSocket, response: Response) {
                val setup = JSONObject()
                    .put("model", "models/$model")
                    .put("generationConfig", JSONObject()
                        .put("responseModalities", JSONArray().put("AUDIO"))
                        .put("speechConfig", JSONObject().put("voiceConfig", JSONObject()
                            .put("prebuiltVoiceConfig", JSONObject().put("voiceName", voice)))))
                    .put("systemInstruction", JSONObject().put("parts", JSONArray().put(JSONObject().put("text", systemPrompt))))
                    .put("tools", JSONArray().put(JSONObject().put("functionDeclarations", JSONArray().put(
                        JSONObject().put("name", "end_call").put("description", "Hang up the WhatsApp call. Use only after saying goodbye.")))))
                    .put("inputAudioTranscription", JSONObject())
                    .put("outputAudioTranscription", JSONObject())
                webSocket.send(JSONObject().put("setup", setup).toString())
            }
            override fun onMessage(webSocket: WebSocket, text: String) = handle(text)
            override fun onMessage(webSocket: WebSocket, bytes: ByteString) = handle(bytes.utf8())
            override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                ready = false
                cb.onStatus("AI voice disconnected: ${t.message ?: "network error"}")
            }
            override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
                ready = false
                if (code != 1000) cb.onStatus("AI voice disconnected ($code${if (reason.isNotBlank()) ": $reason" else ""})")
            }
        })
    }

    private fun handle(text: String) {
        val msg = try { JSONObject(text) } catch (e: Exception) { return }
        val cb = cb ?: return
        if (msg.has("setupComplete")) {
            synchronized(pending) {
                ready = true
                pending.forEach { ws?.send(it) }
                pending.clear()
            }
            cb.onReady()
        }
        msg.optJSONObject("serverContent")?.let { sc ->
            if (sc.optBoolean("interrupted")) cb.onInterrupt()
            val parts = sc.optJSONObject("modelTurn")?.optJSONArray("parts")
            if (parts != null) for (i in 0 until parts.length()) {
                val data = parts.getJSONObject(i).optJSONObject("inlineData")?.optString("data")
                if (!data.isNullOrEmpty()) cb.onAudio(data, 24000)
            }
            sc.optJSONObject("inputTranscription")?.optString("text")?.takeIf { it.isNotEmpty() }?.let { cb.onTranscript("them", it) }
            sc.optJSONObject("outputTranscription")?.optString("text")?.takeIf { it.isNotEmpty() }?.let { cb.onTranscript("ai", it) }
        }
        msg.optJSONObject("toolCall")?.optJSONArray("functionCalls")?.let { calls ->
            val responses = JSONArray()
            var hangUp = false
            for (i in 0 until calls.length()) {
                val fc = calls.getJSONObject(i)
                if (fc.optString("name") == "end_call") hangUp = true
                responses.put(JSONObject().put("id", fc.optString("id")).put("name", fc.optString("name"))
                    .put("response", JSONObject().put("result", "ok")))
            }
            send(JSONObject().put("toolResponse", JSONObject().put("functionResponses", responses)))
            if (hangUp) cb.onEndCall()
        }
        msg.optJSONObject("goAway")?.let { cb.onStatus("Gemini session ending soon (${it.optString("timeLeft", "shortly")}).") }
    }

    private fun send(obj: JSONObject) {
        val s = obj.toString()
        synchronized(pending) {
            if (ready) ws?.send(s) else { pending.add(s); if (pending.size > 60) pending.removeAt(0) }
        }
    }

    override fun sendAudio(pcm: ByteArray) {
        send(JSONObject().put("realtimeInput", JSONObject().put("audio", JSONObject()
            .put("data", Base64.encodeToString(pcm, Base64.NO_WRAP)).put("mimeType", "audio/pcm;rate=16000"))))
    }

    override fun kickoff(): Boolean {
        send(JSONObject().put("realtimeInput", JSONObject()
            .put("text", "(They just picked up. Greet them and give your opening line now.)")))
        return true // queued until the session is ready
    }

    override fun stop() {
        ready = false
        ws?.close(1000, "call finished")
        ws = null
        cb = null
    }
}
