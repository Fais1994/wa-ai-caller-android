package com.faissal.waai

import android.content.Context
import android.os.Bundle
import android.os.SystemClock
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import android.util.Base64
import com.google.mediapipe.tasks.genai.llminference.LlmInference
import com.google.mediapipe.tasks.genai.llminference.LlmInferenceSession
import com.google.mediapipe.tasks.genai.llminference.PromptTemplates
import org.json.JSONObject
import org.vosk.Model
import org.vosk.Recognizer
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicInteger

/**
 * Fully on-device voice: Vosk (speech -> text), Qwen 2.5 1.5B via MediaPipe (reply),
 * Android TextToSpeech (text -> voice). Nothing leaves the phone.
 */
class LocalEngine(
    private val ctx: Context,
    private val models: ModelManager,
    private val lang: String,
    private val useGpu: Boolean,
) : AiEngine {
    private val sttExec = Executors.newSingleThreadExecutor()
    private val llmExec = Executors.newSingleThreadExecutor()
    private var cb: AiEngine.Callbacks? = null
    private var systemPrompt = ""

    private var voskModel: Model? = null
    private var recognizer: Recognizer? = null
    private var llm: LlmInference? = null
    private var session: LlmInferenceSession? = null
    private var tts: TextToSpeech? = null
    @Volatile private var sttReady = false
    @Volatile private var llmReady = false
    @Volatile private var ttsReady = false
    @Volatile private var stopped = false

    private val history = ArrayList<Pair<String, String>>() // role ("user"/"assistant") to text
    private val gen = AtomicInteger(0)                     // bumps on every new reply or interruption
    @Volatile private var speakingUntil = 0L               // elapsedRealtime when queued AI audio finishes
    @Volatile private var thinking = false
    @Volatile private var answered = false                 // ignore ringing tones before pickup
    private val uttFiles = ConcurrentHashMap<String, File>()
    private val uttGen = ConcurrentHashMap<String, Int>()
    private var uttCounter = 0

    override fun start(systemPrompt: String, cb: AiEngine.Callbacks) {
        this.cb = cb
        this.systemPrompt = systemPrompt + "\n\nVery important for this phone call: reply with only one or two short " +
            "spoken sentences, no lists, no emojis, no stage directions. When the conversation is over and you have " +
            "said goodbye, add the marker [END] at the very end of your reply."
        cb.onStatus("Loading offline AI (first time can take ~10 s)…")
        sttExec.execute {
            try {
                val path = models.voskModelPath(lang) ?: throw IllegalStateException("speech model missing")
                voskModel = Model(path)
                recognizer = Recognizer(voskModel, 16000f)
                sttReady = true
                checkReady()
            } catch (e: Throwable) { cb.onStatus("Offline speech recognition failed: ${e.message}") }
        }
        llmExec.execute {
            try {
                val opts = LlmInference.LlmInferenceOptions.builder()
                    .setModelPath(models.llmFile.absolutePath)
                    .setMaxTokens(2048)
                    .setMaxTopK(40)
                    .setPreferredBackend(if (useGpu) LlmInference.Backend.GPU else LlmInference.Backend.CPU)
                    .build()
                llm = LlmInference.createFromOptions(ctx, opts)
                llmReady = true
                checkReady()
            } catch (e: Throwable) { cb.onStatus("Offline language model failed: ${e.message}. Try turning off GPU in settings.") }
        }
        tts = TextToSpeech(ctx) { status ->
            if (status == TextToSpeech.SUCCESS) {
                val r = tts?.setLanguage(if (lang == "it") Locale.ITALIAN else Locale.US) ?: TextToSpeech.ERROR
                if (r == TextToSpeech.LANG_MISSING_DATA || r == TextToSpeech.LANG_NOT_SUPPORTED) {
                    cb.onStatus("Offline voice for ${if (lang == "it") "Italian" else "English"} is missing: install it in Android Settings > Text-to-speech.")
                }
                tts?.setSpeechRate(1.05f)
                tts?.setOnUtteranceProgressListener(object : UtteranceProgressListener() {
                    override fun onStart(utteranceId: String) {}
                    override fun onDone(utteranceId: String) = deliverUtterance(utteranceId)
                    @Deprecated("Deprecated in Java")
                    override fun onError(utteranceId: String) { uttFiles.remove(utteranceId)?.delete() }
                })
                ttsReady = true
                checkReady()
            } else cb.onStatus("Text-to-speech engine unavailable on this phone.")
        }
    }

    private fun checkReady() {
        if (sttReady && llmReady && ttsReady && !stopped) {
            cb?.onStatus("Offline AI ready and listening.")
            cb?.onReady()
        }
    }

    // ---------------- listening ----------------
    override fun sendAudio(pcm: ByteArray) {
        if (stopped) return
        sttExec.execute {
            val rec = recognizer ?: return@execute
            if (!sttReady || stopped) return@execute
            if (rec.acceptWaveForm(pcm, pcm.size)) {
                val text = JSONObject(rec.result).optString("text").trim()
                if (text.isNotEmpty() && answered) onUtterance(text)
            } else {
                // Barge-in: if they clearly start talking while the AI speaks, stop the AI.
                val partial = JSONObject(rec.partialResult).optString("partial").trim()
                if (partial.split(" ").size >= 3 && SystemClock.elapsedRealtime() < speakingUntil) interrupt()
            }
        }
    }

    private fun onUtterance(text: String) {
        cb?.onTranscript("them", text)
        synchronized(history) { history.add("user" to text) }
        respond()
    }

    override fun kickoff(): Boolean {
        if (!(sttReady && llmReady && ttsReady) || stopped) return false
        answered = true
        synchronized(history) { history.add("user" to "(The call just connected. Greet them and give your opening line now.)") }
        respond()
        return true
    }

    private fun interrupt() {
        gen.incrementAndGet()
        try { session?.cancelGenerateResponseAsync() } catch (_: Throwable) {}
        tts?.stop()
        speakingUntil = 0
        cb?.onInterrupt()
    }

    // ---------------- thinking ----------------
    private fun buildPrompt(): String {
        val sb = StringBuilder("<|im_start|>system\n").append(systemPrompt).append("<|im_end|>\n")
        val recent = synchronized(history) { history.takeLast(14).toList() }
        for ((role, text) in recent) sb.append("<|im_start|>").append(role).append('\n').append(text).append("<|im_end|>\n")
        sb.append("<|im_start|>assistant\n")
        return sb.toString()
    }

    private fun respond() {
        val myGen = gen.incrementAndGet()
        llmExec.execute {
            val engine = llm ?: return@execute
            if (stopped || myGen != gen.get()) return@execute
            thinking = true
            try {
                session?.close()
                val empty = PromptTemplates.builder().setUserPrefix("").setUserSuffix("").setModelPrefix("")
                    .setModelSuffix("").setSystemPrefix("").setSystemSuffix("").build()
                val s = LlmInferenceSession.createFromOptions(engine,
                    LlmInferenceSession.LlmInferenceSessionOptions.builder()
                        .setTopK(40).setTemperature(0.7f).setPromptTemplates(empty).build())
                session = s
                s.addQueryChunk(buildPrompt())
                val full = StringBuilder()
                var spokenUpTo = 0
                var finished = false
                s.generateResponseAsync { partial, done ->
                    if (myGen != gen.get() || finished) return@generateResponseAsync
                    full.append(partial)
                    var text = full.toString()
                    val stop = text.indexOf("<|im_end|>").let { if (it < 0) text.indexOf("<|im_start|>") else it }
                    val reachedStop = stop >= 0
                    if (reachedStop) text = text.substring(0, stop)
                    // speak each finished sentence as soon as it's ready
                    val boundary = Regex("[.!?…](\\s|$)").findAll(text).lastOrNull()?.range?.last?.plus(1) ?: 0
                    if (boundary > spokenUpTo) { speak(text.substring(spokenUpTo, boundary), myGen); spokenUpTo = boundary }
                    if (done || reachedStop) {
                        finished = true
                        if (text.length > spokenUpTo) speak(text.substring(spokenUpTo), myGen)
                        val clean = text.replace("[END]", "").trim()
                        synchronized(history) { history.add("assistant" to clean) }
                        if (clean.isNotEmpty()) cb?.onTranscript("ai", clean)
                        if (text.contains("[END]")) {
                            Thread {
                                Thread.sleep(800)
                                while (!stopped && SystemClock.elapsedRealtime() < speakingUntil) Thread.sleep(200)
                                if (!stopped && myGen == gen.get()) cb?.onEndCall()
                            }.start()
                        }
                    }
                }.get()
            } catch (e: Throwable) {
                if (myGen == gen.get()) cb?.onStatus("Offline AI error: ${e.message}")
            } finally { thinking = false }
        }
    }

    // ---------------- speaking ----------------
    private fun speak(raw: String, myGen: Int) {
        val text = raw.replace("[END]", "").replace(Regex("[*_#`~]"), "").trim()
        if (text.isEmpty() || myGen != gen.get()) return
        val t = tts ?: return
        val id = "u${++uttCounter}"
        val f = File(ctx.cacheDir, "$id.wav")
        uttFiles[id] = f
        uttGen[id] = myGen
        t.synthesizeToFile(text, Bundle(), f, id)
    }

    private fun deliverUtterance(id: String) {
        val f = uttFiles.remove(id) ?: return
        val g = uttGen.remove(id)
        try {
            if (g != gen.get() || stopped) return
            val (rate, pcm) = readWav(f.readBytes()) ?: return
            val bytesPerSec = rate * 2
            val now = SystemClock.elapsedRealtime()
            speakingUntil = maxOf(speakingUntil, now) + pcm.size * 1000L / bytesPerSec
            // send in ~0.4 s chunks so an interruption cuts in quickly
            val chunk = (bytesPerSec * 0.4).toInt() and 1.inv()
            var i = 0
            while (i < pcm.size) {
                val end = minOf(pcm.size, i + chunk)
                cb?.onAudio(Base64.encodeToString(pcm, i, end - i, Base64.NO_WRAP), rate)
                i = end
            }
        } finally { f.delete() }
    }

    /** Returns sample rate and 16-bit mono PCM from a WAV file. */
    private fun readWav(b: ByteArray): Pair<Int, ByteArray>? {
        if (b.size < 44 || String(b, 0, 4) != "RIFF") return null
        val bb = ByteBuffer.wrap(b).order(ByteOrder.LITTLE_ENDIAN)
        var pos = 12
        var rate = 22050
        var channels = 1
        while (pos + 8 <= b.size) {
            val id = String(b, pos, 4)
            val size = bb.getInt(pos + 4)
            if (id == "fmt ") { channels = bb.getShort(pos + 10).toInt(); rate = bb.getInt(pos + 12) }
            if (id == "data") {
                val len = minOf(size.takeIf { it > 0 } ?: (b.size - pos - 8), b.size - pos - 8)
                var pcm = b.copyOfRange(pos + 8, pos + 8 + len)
                if (channels == 2) { // downmix to mono
                    val out = ByteArray(pcm.size / 2)
                    var j = 0
                    var k = 0
                    while (k + 3 < pcm.size) { out[j] = pcm[k]; out[j + 1] = pcm[k + 1]; j += 2; k += 4 }
                    pcm = out
                }
                return rate to pcm
            }
            pos += 8 + size + (size and 1)
        }
        return null
    }

    override fun stop() {
        stopped = true
        gen.incrementAndGet()
        try { session?.cancelGenerateResponseAsync() } catch (_: Throwable) {}
        tts?.stop(); tts?.shutdown(); tts = null
        llmExec.execute {
            try { session?.close() } catch (_: Throwable) {}
            try { llm?.close() } catch (_: Throwable) {}
            session = null; llm = null
        }
        sttExec.execute {
            try { recognizer?.close(); voskModel?.close() } catch (_: Throwable) {}
            recognizer = null; voskModel = null
        }
        llmExec.shutdown(); sttExec.shutdown()
        cb = null
    }
}
