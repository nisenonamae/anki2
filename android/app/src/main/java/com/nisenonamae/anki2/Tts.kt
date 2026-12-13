package com.nisenonamae.anki2

import android.content.Context
import android.os.Bundle
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import org.json.JSONArray
import org.json.JSONObject
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger

/** 端末の読み上げ(TextToSpeech)。ページの speechSynthesis の代わり */
class Tts(ctx: Context) {
    private val states = ConcurrentHashMap<Int, String>()
    private val ids = AtomicInteger(0)
    private val waiting = mutableListOf<() -> Unit>()
    @Volatile private var ready = false
    private var tts: TextToSpeech? = null

    init {
        tts = TextToSpeech(ctx.applicationContext) { status ->
            synchronized(waiting) {
                ready = status == TextToSpeech.SUCCESS
                if (ready) {
                    tts?.setOnUtteranceProgressListener(object : UtteranceProgressListener() {
                        override fun onStart(id: String) { key(id)?.let { states[it] = "speaking" } }
                        override fun onDone(id: String) { key(id)?.let { states[it] = "done" } }
                        @Deprecated("old API")
                        override fun onError(id: String) { key(id)?.let { states[it] = "error" } }
                        override fun onError(id: String, errorCode: Int) { key(id)?.let { states[it] = "error" } }
                        override fun onStop(id: String, interrupted: Boolean) { key(id)?.let { states[it] = "done" } }
                    })
                    waiting.forEach { it() }
                } else {
                    states.keys.forEach { states[it] = "error" }
                }
                waiting.clear()
            }
        }
    }

    private fun key(id: String) = id.removePrefix("u").toIntOrNull()

    fun voicesJson(): String {
        if (!ready) return "[]"
        val a = JSONArray()
        try {
            tts?.voices?.sortedBy { it.name }?.forEach { v ->
                if (v.features?.contains(TextToSpeech.Engine.KEY_FEATURE_NOT_INSTALLED) == true) return@forEach
                a.put(JSONObject().put("name", v.name).put("lang", v.locale.toLanguageTag()).put("local", !v.isNetworkConnectionRequired))
            }
        } catch (_: Exception) {}
        return a.toString()
    }

    fun speak(text: String, lang: String, voice: String, rate: Float, pitch: Float): Int {
        val id = ids.incrementAndGet()
        states[id] = "pending"
        val job = {
            val t = tts
            if (t == null) states[id] = "error"
            else try {
                val v = if (voice.isNotEmpty()) t.voices?.firstOrNull { it.name == voice } else null
                if (v != null) t.voice = v
                else if (lang.isNotEmpty()) t.language = Locale.forLanguageTag(lang)
                t.setSpeechRate(rate.coerceIn(0.1f, 10f))
                t.setPitch(pitch.coerceIn(0.1f, 2f))
                if (t.speak(text, TextToSpeech.QUEUE_ADD, Bundle(), "u$id") != TextToSpeech.SUCCESS) states[id] = "error"
            } catch (e: Exception) { states[id] = "error" }
        }
        synchronized(waiting) { if (ready) job() else waiting.add(job) }
        return id
    }

    /** pending / speaking / done / error / gone */
    fun state(id: Int): String {
        val s = states[id] ?: return "gone"
        if (s == "done" || s == "error") states.remove(id)
        return s
    }

    fun cancel() {
        synchronized(waiting) { waiting.clear() }
        try { tts?.stop() } catch (_: Exception) {}
        states.keys.forEach { k -> if (states[k] == "pending" || states[k] == "speaking") states[k] = "done" }
    }

    fun shutdown() { try { tts?.shutdown() } catch (_: Exception) {} }
}
