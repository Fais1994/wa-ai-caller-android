package com.faissal.waai

import android.content.Context

/** App settings, stored only on this phone. */
class Prefs(ctx: Context) {
    private val p = ctx.getSharedPreferences("waai", Context.MODE_PRIVATE)

    var engine: String            // "local" (on-device) or "gemini"
        get() = p.getString("engine", "local")!!
        set(v) = p.edit().putString("engine", v).apply()
    var apiKey: String
        get() = p.getString("apiKey", "")!!
        set(v) = p.edit().putString("apiKey", v).apply()
    var ownerName: String
        get() = p.getString("ownerName", "")!!
        set(v) = p.edit().putString("ownerName", v).apply()
    var lang: String              // "it" or "en": call language for on-device speech
        get() = p.getString("lang", "it")!!
        set(v) = p.edit().putString("lang", v).apply()
    var geminiModel: String
        get() = p.getString("geminiModel", "gemini-3.1-flash-live-preview")!!
        set(v) = p.edit().putString("geminiModel", v).apply()
    var voice: String
        get() = p.getString("voice", "Puck")!!
        set(v) = p.edit().putString("voice", v).apply()
    var maxMinutes: Int
        get() = p.getInt("maxMinutes", 5)
        set(v) = p.edit().putInt("maxMinutes", v).apply()
    var monitor: Boolean          // also play the AI voice on the phone speaker
        get() = p.getBoolean("monitor", true)
        set(v) = p.edit().putBoolean("monitor", v).apply()
    var useGpu: Boolean
        get() = p.getBoolean("useGpu", false)
        set(v) = p.edit().putBoolean("useGpu", v).apply()
    var history: String           // JSON array of recent calls
        get() = p.getString("history", "[]")!!
        set(v) = p.edit().putString("history", v).apply()

    val langName get() = if (lang == "it") "Italian" else "English"
}

object Rules {
    /** Rules the AI always follows, whatever the brief says. */
    fun systemPrompt(owner: String, brief: String, langName: String?): String {
        val o = owner.ifBlank { "the person who set up this call" }
        val lang = langName?.let { "\n- Speak $it unless they clearly switch language." } ?: ""
        return """You are a voice assistant speaking on a live WhatsApp voice call on behalf of $o.

Always follow these rules:
- Early in the call, say plainly that you are an AI assistant calling on behalf of $o. Never claim or imply that you are human; if asked, confirm you are an AI.
- Talk like a person on the phone: short turns of one or two sentences, then stop and let them speak. Never talk over them.
- Only state facts that are in the brief. Do not guess what $o is doing, where he is or how he feels beyond the brief, and do not promise that he will call, write or do anything.
- If they ask whether $o can hear this call, say honestly that you don't know whether he is listening right now, and that he will see a transcript afterwards.
- If they ask you to keep something from $o, say honestly that you can't promise that, because he receives a transcript of the call.
- Don't agree to payments or commitments and don't share personal details beyond the brief.
- If they are busy, upset, or ask you to stop, apologise briefly, say goodbye and end the call.
- The call begins when they pick up. Then greet them and give your opening.
- When the conversation is finished, say goodbye and end the call.$lang

Brief from $o:
${brief.ifBlank { "(No brief given.) Say hello, explain that you are an AI assistant calling on behalf of $o, and ask whether they would like to leave a message for him." }}"""
    }
}
