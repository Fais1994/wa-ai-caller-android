package com.faissal.waai

import android.content.Context
import android.os.Handler
import android.os.Looper
import android.util.Base64
import org.json.JSONArray
import org.json.JSONObject

/**
 * Keeps the call state and routes audio between WhatsApp Web (the page hooks) and the
 * chosen AI engine. Same behaviour as the Chrome extension's background worker.
 */
class CallBrain(private val ctx: Context, private val listener: Listener) {
    interface Listener {
        fun sendToPage(msg: JSONObject)
        fun onStateChanged(brain: CallBrain)
    }

    data class Line(val who: String, var text: String)

    private val main = Handler(Looper.getMainLooper())
    private val prefs = Prefs(ctx)
    val models = ModelManager(ctx)

    var armed = false; private set
    var brief = ""; private set
    var status = "Idle"; private set
    val transcript = ArrayList<Line>()
    var inLevel = 0.0; private set
    var aiChunks = 0; private set
    private var kicked = false
    private var kickDelivered = false
    private var engine: AiEngine? = null
    private val timers = ArrayList<Runnable>()
    private var statePending = false

    val engineLabel get() = if (prefs.engine == "gemini") "Gemini Live (cloud)" else "On-device"

    // ---------------- controls ----------------
    fun arm(newBrief: String) {
        if (prefs.engine == "gemini" && prefs.apiKey.isBlank()) {
            setStatus("Gemini needs an API key: open Settings."); return
        }
        if (prefs.engine == "local" && !models.ready(prefs.lang)) {
            setStatus("Offline models not downloaded yet: open Settings > Download offline models."); return
        }
        stopEngine()
        armed = true; brief = newBrief; transcript.clear(); inLevel = 0.0; aiChunks = 0; kicked = false; kickDelivered = false
        setStatus("Armed ($engineLabel). Open the chat and tap the voice call button.")
    }

    fun disarm() = endSession("Disarmed")

    fun speakNow() {
        if (!armed) return
        startEngine()
        if (!kicked) startTimers()
        kicked = true
        kickDelivered = engine?.kickoff() ?: false
    }

    fun endAi() {
        listener.sendToPage(JSONObject().put("type", "end-call"))
        endSession("Ended by you.")
    }

    // ---------------- messages from the page ----------------
    fun onPageMessage(m: JSONObject) {
        when (m.optString("type")) {
            "hello" -> pushState(now = true)
            "call-started" -> if (armed) { setStatus("Call starting… AI waits for them to pick up."); startEngine() }
            "remote-audio-found" -> if (armed) { startEngine(); setStatus("Connected: hearing the call audio.") }
            "mic-audio" -> if (armed) {
                startEngine()
                val pcm = Base64.decode(m.optString("b64"), Base64.DEFAULT)
                engine?.sendAudio(pcm)
                if (m.has("level")) { inLevel = maxOf(inLevel * 0.9, m.optDouble("level", 0.0)); pushState() }
            }
            "call-answered" -> if (armed && !kicked) {
                kicked = true
                startEngine()
                startTimers() // the time limit counts from pickup
                if (aiChunks == 0) kickDelivered = engine?.kickoff() ?: false
                setStatus("They picked up; the AI is starting the conversation.")
            }
            "call-ended" -> if (armed) endSession("Call ended (${m.optString("reason")}).")
            "error" -> setStatus(m.optString("message"))
        }
    }

    // ---------------- engine ----------------
    private fun startEngine() {
        if (engine != null) return
        val sys = Rules.systemPrompt(prefs.ownerName, brief, if (prefs.engine == "local") prefs.langName else null)
        val e: AiEngine = if (prefs.engine == "gemini") GeminiEngine(prefs.apiKey, prefs.geminiModel, prefs.voice)
                          else LocalEngine(ctx, models, prefs.lang, prefs.useGpu)
        engine = e
        e.start(sys, object : AiEngine.Callbacks {
            override fun onReady() = main.post {
                if (engine === e && kicked && !kickDelivered && aiChunks == 0) kickDelivered = e.kickoff()
            }.let {}
            override fun onAudio(b64Pcm16: String, sampleRate: Int) = main.post {
                if (engine !== e) return@post
                aiChunks++
                listener.sendToPage(JSONObject().put("type", "ai-audio").put("b64", b64Pcm16).put("rate", sampleRate))
                pushState()
            }.let {}
            override fun onInterrupt() = main.post { if (engine === e) listener.sendToPage(JSONObject().put("type", "ai-interrupt")) }.let {}
            override fun onTranscript(who: String, text: String) = main.post { if (engine === e) addTx(who, text) }.let {}
            override fun onEndCall() = main.post {
                if (engine !== e) return@post
                main.postDelayed({
                    if (engine === e) { listener.sendToPage(JSONObject().put("type", "end-call")); endSession("The AI said goodbye and hung up.") }
                }, 2500)
            }.let {}
            override fun onStatus(text: String) = main.post { if (engine === e) setStatus(text) }.let {}
        })
    }

    private fun stopEngine() {
        timers.forEach { main.removeCallbacks(it) }; timers.clear()
        engine?.stop(); engine = null
    }

    private fun startTimers() {
        timers.forEach { main.removeCallbacks(it) }; timers.clear()
        val ms = prefs.maxMinutes.coerceIn(1, 30) * 60_000L
        val end = Runnable { listener.sendToPage(JSONObject().put("type", "end-call")); endSession("Time limit reached.") }
        timers.add(end); main.postDelayed(end, ms)
    }

    // ---------------- transcript ----------------
    private val garbled = Regex("[\\u3040-\\u30ff\\u3400-\\u9fff\\uac00-\\ud7af\\u0400-\\u04ff\\u0600-\\u06ff]")

    private fun addTx(who: String, text: String) {
        val last = transcript.lastOrNull()
        if (last != null && last.who == who) last.text += text else transcript.add(Line(who, text.trimStart()))
        pushState()
    }

    /** Transcript text; lines that look mis-transcribed are flagged instead of hidden. */
    fun transcriptText(): String = transcript.joinToString("\n") {
        val flag = if (it.who == "them" && garbled.containsMatchIn(it.text)) "  [unclear: transcription likely wrong]" else ""
        "${if (it.who == "ai") "AI" else "Them"}: ${it.text}$flag"
    }

    // ---------------- state ----------------
    private fun setStatus(s: String) { status = s; pushState(now = true) }

    private fun pushState(now: Boolean = false) {
        if (!now) { if (statePending) return; statePending = true; main.postDelayed({ statePending = false; pushState(true) }, 300); return }
        val st = JSONObject().put("armed", armed).put("status", status).put("monitor", prefs.monitor)
            .put("brief", brief).put("transcript", JSONArray())
        listener.sendToPage(JSONObject().put("type", "state").put("state", st))
        listener.onStateChanged(this)
    }

    private fun endSession(reason: String) {
        val hadCall = transcript.isNotEmpty()
        stopEngine()
        armed = false
        status = reason
        if (hadCall) {
            val arr = try { JSONArray(prefs.history) } catch (e: Exception) { JSONArray() }
            val entry = JSONObject().put("at", System.currentTimeMillis()).put("brief", brief)
                .put("reason", reason).put("transcript", transcriptText())
            val out = JSONArray().put(entry)
            for (i in 0 until minOf(arr.length(), 19)) out.put(arr.get(i))
            prefs.history = out.toString()
        }
        pushState(now = true)
    }

    fun shutdown() = stopEngine()
}
