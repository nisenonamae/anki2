package com.nisenonamae.anki2

import android.content.Intent
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.speech.RecognitionListener
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import org.json.JSONArray
import org.json.JSONObject
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger

/** 端末の聞き取り(SpeechRecognizer)。ページの SpeechRecognition の代わり。結果はページが取りに来る(poll) */
class Stt(private val act: MainActivity) {
    private val main = Handler(Looper.getMainLooper())
    private val ids = AtomicInteger(0)
    private val events = ConcurrentHashMap<Int, MutableList<JSONObject>>()
    private var rec: SpeechRecognizer? = null
    private var cur = 0

    private fun push(id: Int, o: JSONObject) { events[id]?.let { synchronized(it) { it.add(o) } } }
    private fun ev(type: String) = JSONObject().put("type", type)

    fun start(lang: String, interim: Boolean, maxAlt: Int): Int {
        val id = ids.incrementAndGet()
        events[id] = mutableListOf()
        main.post {
            act.withMic { ok ->
                if (!ok) { push(id, ev("error").put("error", "not-allowed")); push(id, ev("end")); return@withMic }
                if (!SpeechRecognizer.isRecognitionAvailable(act)) { push(id, ev("error").put("error", "service-not-allowed")); push(id, ev("end")); return@withMic }
                try {
                    rec?.destroy()
                    val r = SpeechRecognizer.createSpeechRecognizer(act)
                    rec = r; cur = id
                    r.setRecognitionListener(Listener(id))
                    val i = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH)
                        .putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
                        .putExtra(RecognizerIntent.EXTRA_LANGUAGE, lang)
                        .putExtra(RecognizerIntent.EXTRA_PARTIAL_RESULTS, interim)
                        .putExtra(RecognizerIntent.EXTRA_MAX_RESULTS, maxAlt.coerceIn(1, 5))
                        .putExtra(RecognizerIntent.EXTRA_CALLING_PACKAGE, act.packageName)
                    r.startListening(i)
                } catch (e: Exception) {
                    push(id, ev("error").put("error", "audio-capture")); push(id, ev("end"))
                }
            }
        }
        return id
    }

    fun poll(id: Int): String {
        val l = events[id] ?: return "[]"
        val a = JSONArray()
        synchronized(l) { l.forEach { a.put(it) }; val ended = l.any { it.optString("type") == "end" }; l.clear(); if (ended) events.remove(id) }
        return a.toString()
    }

    fun stop(id: Int) = main.post { if (id == cur) try { rec?.stopListening() } catch (_: Exception) {} }

    fun abort(id: Int) = main.post {
        if (id == cur) { try { rec?.cancel() } catch (_: Exception) {}; finish(id, null) }
    }

    private fun finish(id: Int, error: String?) {
        if (error != null) push(id, ev("error").put("error", error))
        push(id, ev("end"))
        if (id == cur) { try { rec?.destroy() } catch (_: Exception) {}; rec = null; cur = 0 }
    }

    fun shutdown() = main.post { try { rec?.destroy() } catch (_: Exception) {}; rec = null }

    private inner class Listener(val id: Int) : RecognitionListener {
        private var done = false
        private fun results(b: Bundle?, final: Boolean) {
            val alts = b?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION) ?: return
            if (alts.isEmpty()) return
            val conf = b.getFloatArray(SpeechRecognizer.CONFIDENCE_SCORES)
            val o = ev("result").put("final", final).put("alts", JSONArray(alts))
            if (conf != null) o.put("conf", JSONArray(conf.map { it.toDouble() }))
            push(id, o)
        }
        override fun onReadyForSpeech(params: Bundle?) { push(id, ev("start")) }
        override fun onBeginningOfSpeech() { push(id, ev("speechstart")) }
        override fun onRmsChanged(rmsdB: Float) {}
        override fun onBufferReceived(buffer: ByteArray?) {}
        override fun onEndOfSpeech() { push(id, ev("speechend")) }
        override fun onPartialResults(partialResults: Bundle?) { results(partialResults, false) }
        override fun onResults(r: Bundle?) { if (done) return; done = true; results(r, true); finish(id, null) }
        override fun onError(error: Int) {
            if (done) return; done = true
            val e = when (error) {
                SpeechRecognizer.ERROR_INSUFFICIENT_PERMISSIONS -> "not-allowed"
                SpeechRecognizer.ERROR_NO_MATCH, SpeechRecognizer.ERROR_SPEECH_TIMEOUT -> "no-speech"
                SpeechRecognizer.ERROR_AUDIO -> "audio-capture"
                SpeechRecognizer.ERROR_NETWORK, SpeechRecognizer.ERROR_NETWORK_TIMEOUT -> "network"
                else -> "aborted"
            }
            finish(id, e)
        }
        override fun onEvent(eventType: Int, params: Bundle?) {}
    }
}
