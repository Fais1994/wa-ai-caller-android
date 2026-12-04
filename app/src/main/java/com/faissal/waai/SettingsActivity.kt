package com.faissal.waai

import android.graphics.Color
import android.os.Bundle
import android.speech.tts.TextToSpeech
import android.text.InputType
import android.widget.Button
import android.widget.CheckBox
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.RadioButton
import android.widget.RadioGroup
import android.widget.ScrollView
import android.widget.TextView
import androidx.appcompat.app.AppCompatActivity
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import org.json.JSONArray
import org.json.JSONObject
import java.text.DateFormat
import java.util.Date
import java.util.Locale

class SettingsActivity : AppCompatActivity() {
    private lateinit var prefs: Prefs
    private lateinit var msg: TextView
    private var tts: TextToSpeech? = null

    private fun dp(v: Int) = (v * resources.displayMetrics.density).toInt()
    private fun label(t: String, size: Float = 14f) = TextView(this).apply { text = t; textSize = size; setPadding(0, dp(14), 0, dp(2)) }
    private fun radio(group: RadioGroup, t: String, id: Int) = RadioButton(this).apply { text = t; this.id = id; group.addView(this) }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        prefs = Prefs(this)
        val col = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(dp(16), dp(16), dp(16), dp(32)) }

        col.addView(label("WA AI Caller settings", 20f))

        col.addView(label("AI voice engine"))
        val engine = RadioGroup(this)
        radio(engine, "On-device (offline, private; slower, simpler voice)", 1)
        radio(engine, "Gemini Live (cloud, free key; natural voice)", 2)
        engine.check(if (prefs.engine == "gemini") 2 else 1)
        col.addView(engine)

        col.addView(label("Call language (for on-device speech)"))
        val lang = RadioGroup(this)
        radio(lang, "Italiano", 11); radio(lang, "English", 12)
        lang.check(if (prefs.lang == "en") 12 else 11)
        col.addView(lang)

        col.addView(label("Your name (the AI says it calls on your behalf)"))
        val owner = EditText(this).apply { setText(prefs.ownerName); hint = "Faissal" }
        col.addView(owner)

        col.addView(label("Gemini API key (only for Gemini Live)"))
        val key = EditText(this).apply {
            setText(prefs.apiKey); hint = "from aistudio.google.com/apikey"
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
        }
        col.addView(key)
        col.addView(label("Gemini Live model"))
        val model = EditText(this).apply { setText(prefs.geminiModel) }
        col.addView(model)
        col.addView(label("Gemini voice (Puck, Charon, Kore, Fenrir, Aoede, Leda, Orus, Zephyr)"))
        val voice = EditText(this).apply { setText(prefs.voice) }
        col.addView(voice)

        col.addView(label("Maximum call length (minutes)"))
        val maxMin = EditText(this).apply { setText(prefs.maxMinutes.toString()); inputType = InputType.TYPE_CLASS_NUMBER }
        col.addView(maxMin)
        val monitor = CheckBox(this).apply { text = "Play the AI's voice on this phone too (listen in)"; isChecked = prefs.monitor }
        col.addView(monitor)
        val gpu = CheckBox(this).apply { text = "Run the offline language model on the GPU (faster, experimental: untick if the app crashes)"; isChecked = prefs.useGpu }
        col.addView(gpu)

        fun save() {
            prefs.engine = if (engine.checkedRadioButtonId == 2) "gemini" else "local"
            prefs.lang = if (lang.checkedRadioButtonId == 12) "en" else "it"
            prefs.ownerName = owner.text.toString().trim()
            prefs.apiKey = key.text.toString().trim()
            prefs.geminiModel = model.text.toString().trim().ifEmpty { "gemini-3.1-flash-live-preview" }
            prefs.voice = voice.text.toString().trim().ifEmpty { "Puck" }
            prefs.maxMinutes = maxMin.text.toString().toIntOrNull()?.coerceIn(1, 30) ?: 5
            prefs.monitor = monitor.isChecked
            prefs.useGpu = gpu.isChecked
        }

        msg = TextView(this).apply { setPadding(0, dp(10), 0, 0); setTextColor(Color.parseColor("#1F7A4D")) }
        val models = ModelManager(this)

        col.addView(Button(this).apply { text = "Save"; setOnClickListener { save(); msg.text = "Saved." } })
        col.addView(Button(this).apply {
            text = "Download offline models (~1.7 GB, use Wi-Fi)"
            setOnClickListener {
                save()
                isEnabled = false
                val l = prefs.lang
                Thread {
                    try {
                        models.downloadAll(l) { what, f -> runOnUiThread { msg.text = "$what: ${(f * 100).toInt()}%" } }
                    } catch (e: Exception) { runOnUiThread { msg.text = "Download failed: ${e.message}" } }
                    runOnUiThread { isEnabled = true }
                }.start()
            }
        })
        col.addView(Button(this).apply {
            text = "Test offline voice"
            setOnClickListener {
                save()
                tts?.shutdown()
                tts = TextToSpeech(this@SettingsActivity) { st ->
                    if (st == TextToSpeech.SUCCESS) {
                        val isIt = prefs.lang == "it"
                        val r = tts?.setLanguage(if (isIt) Locale.ITALIAN else Locale.US)
                        if (r == TextToSpeech.LANG_MISSING_DATA || r == TextToSpeech.LANG_NOT_SUPPORTED)
                            runOnUiThread { msg.text = "That voice isn't installed: Android Settings > General management > Text-to-speech." }
                        else tts?.speak(if (isIt) "Ciao, sono l'assistente di ${prefs.ownerName.ifBlank { "Faissal" }}." else
                            "Hi, I'm ${prefs.ownerName.ifBlank { "Faissal" }}'s assistant.", TextToSpeech.QUEUE_FLUSH, null, "test")
                    }
                }
            }
        })
        col.addView(Button(this).apply {
            text = "Test Gemini key"
            setOnClickListener { save(); testGemini() }
        })
        col.addView(msg)

        col.addView(label("Status of offline models", 16f))
        col.addView(TextView(this).apply {
            text = "Language model: ${if (models.llmReady()) "ready" else "not downloaded"}\n" +
                "Speech (Italiano): ${if (models.voskModelPath("it") != null) "ready" else "not downloaded"}\n" +
                "Speech (English): ${if (models.voskModelPath("en") != null) "ready" else "not downloaded"}"
        })

        col.addView(label("Recent AI calls", 16f))
        val hist = try { JSONArray(prefs.history) } catch (e: Exception) { JSONArray() }
        if (hist.length() == 0) col.addView(TextView(this).apply { text = "None yet." })
        for (i in 0 until hist.length()) {
            val c = hist.getJSONObject(i)
            col.addView(TextView(this).apply {
                setTextIsSelectable(true)
                setPadding(0, dp(8), 0, dp(8))
                text = "${DateFormat.getDateTimeInstance().format(Date(c.optLong("at")))}: ${c.optString("reason")}\n" +
                    "Brief: ${c.optString("brief").ifBlank { "(none)" }}\n${c.optString("transcript")}"
            })
        }

        setContentView(ScrollView(this).apply { addView(col) })
    }

    private fun testGemini() {
        if (prefs.apiKey.isBlank()) { msg.text = "Enter a Gemini API key first."; return }
        msg.text = "Connecting to Gemini…"
        val url = "wss://generativelanguage.googleapis.com/ws/google.ai.generativelanguage.v1beta.GenerativeService.BidiGenerateContent?key=" + prefs.apiKey
        OkHttpClient().newWebSocket(Request.Builder().url(url).build(), object : WebSocketListener() {
            override fun onOpen(webSocket: WebSocket, response: Response) {
                webSocket.send(JSONObject().put("setup", JSONObject().put("model", "models/${prefs.geminiModel}")
                    .put("generationConfig", JSONObject().put("responseModalities", JSONArray().put("AUDIO")))).toString())
            }
            override fun onMessage(webSocket: WebSocket, text: String) = check(webSocket, text)
            override fun onMessage(webSocket: WebSocket, bytes: okio.ByteString) = check(webSocket, bytes.utf8())
            fun check(ws: WebSocket, t: String) {
                if (t.contains("setupComplete")) { runOnUiThread { msg.text = "Gemini works with ${prefs.geminiModel}." }; ws.close(1000, null) }
            }
            override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                runOnUiThread { msg.text = "Gemini failed: ${t.message}" }
            }
            override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
                if (code != 1000) runOnUiThread { msg.text = "Gemini refused ($code): $reason" }
            }
        })
    }

    override fun onDestroy() { tts?.shutdown(); super.onDestroy() }
}
