// SPDX-License-Identifier: GPL-3.0-only
package helium314.keyboard.latin.utils

import android.Manifest
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.media.MediaRecorder
import android.os.Handler
import android.os.Looper
import android.text.InputType
import android.util.Base64
import android.widget.Toast
import androidx.core.content.ContextCompat
import helium314.keyboard.latin.LatinIME
import helium314.keyboard.latin.RichInputMethodManager
import org.json.JSONObject
import java.io.File
import java.net.HttpURLConnection
import java.net.URL

/**
 * Zomi AI Keyboard — Gemini speech-to-text and translation.
 *
 * Voice: records with the microphone, sends the audio to the Zomi AI Keyboard
 * backend (Google Apps Script, same backend as the standalone Zomi AI Keyboard app),
 * and inserts the transcribed text at the cursor. The Gemini API key is NOT in
 * the app: it stays server-side in the Apps Script project, so the service is
 * free for users and the key stays secure.
 *
 * Translation: translates the selected text (or the sentence before the
 * cursor) inside the keyboard and replaces it — no browser needed.
 * The backend translates with Gemini; the key stays server-side.
 */
object ZomiVoiceInput {
    // Speech-to-text backend (Apps Script, deployed 2026-12-06, Version 3).
    // POST {"audio": base64, "mimeType": "audio/mp4", "lang": "zomi"|"en"|"my"} -> {"text": "..."}.
    // Translation: POST {"action": "translate", "text": "...", "source": "zomi"|"en"|"my",
    //   "target": "zomi"|"en"|"my"} -> {"translatedText": "..."}.
    private const val BACKEND_URL =
        "https://script.google.com/macros/s/AKfycbzausU-3HHT9FdrMS6_h3qgV56ExJAEuTtTF3J18I7sTdF6SIf1YjgYukIY2Rq9qhOVqQ/exec"

    private const val SILENCE_STOP_MS = 2500L
    private const val MIN_SPEECH_MS = 1500L
    private const val MAX_RECORD_MS = 60000L
    private const val POLL_MS = 100L
    private const val AMPLITUDE_THRESHOLD = 500

    private val mainHandler = Handler(Looper.getMainLooper())

    @Volatile
    private var isRecording = false
    @Volatile
    private var isUploading = false
    @Volatile
    private var isTranslating = false
    @Volatile
    private var stopRequested = false

    /** Translate the selected text (or the sentence before the cursor) and
     *  replace it with the translation, inside the keyboard — no browser.
     *  Direction: Zomi -> English, Burmese -> English, English -> Zomi. */
    fun onTranslateKey(latinIME: LatinIME) {
        if (isTranslating) {
            toast(latinIME, "Translating… please wait")
            return
        }
        val connection = latinIME.currentInputConnection
        if (connection == null) {
            toast(latinIME, "Nothing to translate")
            return
        }
        // Prefer the selected text; otherwise the sentence before the cursor.
        val selected = try { connection.getSelectedText(0)?.toString() } catch (_: Exception) { null }
        val sourceText: String
        val charsToDelete: Int
        if (!selected.isNullOrBlank()) {
            sourceText = selected
            charsToDelete = 0 // commitText replaces the selection
        } else {
            val before = try { connection.getTextBeforeCursor(500, 0)?.toString() } catch (_: Exception) { null } ?: ""
            val trimmed = before.trimEnd()
            val start = maxOf(
                trimmed.lastIndexOf('.'),
                trimmed.lastIndexOf('!'),
                trimmed.lastIndexOf('?'),
                trimmed.lastIndexOf('\n')
            ) + 1
            val rawTail = trimmed.substring(start)
            val sentence = rawTail.trim()
            if (sentence.isBlank()) {
                toast(latinIME, "Nothing to translate. Type or select some text first.")
                return
            }
            sourceText = sentence
            // trailing spaces before the cursor + the sentence tail
            charsToDelete = (before.length - trimmed.length) + rawTail.length
        }
        val source = currentVoiceLang()
        val target = if (source == "en") "zomi" else "en"
        isTranslating = true
        toast(latinIME, "Translating ${langName(source)} → ${langName(target)}…")
        Thread {
            try {
                val translated = translateText(sourceText, source, target)
                if (translated.isNullOrBlank()) {
                    toast(latinIME, "Translation failed, please try again")
                } else {
                    mainHandler.post {
                        val conn = latinIME.currentInputConnection
                        if (conn != null) {
                            if (charsToDelete > 0) conn.deleteSurroundingText(charsToDelete, 0)
                            conn.commitText(translated, 1)
                        }
                    }
                }
            } catch (e: Exception) {
                toast(latinIME, "Translation failed: ${e.message}")
            } finally {
                isTranslating = false
            }
        }.start()
    }

    private fun langName(code: String): String {
        return when (code) {
            "en" -> "English"
            "my" -> "Burmese"
            else -> "Zomi"
        }
    }

    fun onVoiceKey(latinIME: LatinIME) {
        if (isUploading) {
            toast(latinIME, "Please wait, writing your words…")
            return
        }
        if (isRecording) {
            // tap again to stop recording early
            stopRequested = true
            return
        }
        if (isPasswordField(latinIME)) return
        if (ContextCompat.checkSelfPermission(latinIME, Manifest.permission.RECORD_AUDIO)
            != PackageManager.PERMISSION_GRANTED) {
            // An input method cannot show the permission dialog itself, so ask
            // with a small activity: the user taps Allow and the next mic tap works.
            val intent = Intent(latinIME, MicPermissionActivity::class.java)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            latinIME.startActivity(intent)
            return
        }
        toast(latinIME, "Listening… tap the mic again to stop")
        Thread { recordAndTranscribe(latinIME) }.start()
    }

    private fun isPasswordField(latinIME: LatinIME): Boolean {
        val inputType = latinIME.currentInputEditorInfo?.inputType ?: return false
        val variation = inputType and InputType.TYPE_MASK_VARIATION
        return variation == InputType.TYPE_TEXT_VARIATION_PASSWORD
            || variation == InputType.TYPE_TEXT_VARIATION_VISIBLE_PASSWORD
            || variation == InputType.TYPE_TEXT_VARIATION_WEB_PASSWORD
            || variation == InputType.TYPE_NUMBER_VARIATION_PASSWORD
    }

    private fun recordAndTranscribe(latinIME: LatinIME) {
        isRecording = true
        stopRequested = false
        val audioFile = File(latinIME.cacheDir, "zomi_voice.m4a")
        var recorder: MediaRecorder? = null
        try {
            recorder = MediaRecorder().apply {
                setAudioSource(MediaRecorder.AudioSource.MIC)
                setOutputFormat(MediaRecorder.OutputFormat.MPEG_4)
                setAudioEncoder(MediaRecorder.AudioEncoder.AAC)
                setAudioEncodingBitRate(128000)
                setAudioSamplingRate(44100)
                setOutputFile(audioFile.absolutePath)
                prepare()
                start()
            }
            val startTime = System.currentTimeMillis()
            var lastSpeechTime = startTime
            while (true) {
                Thread.sleep(POLL_MS)
                if (stopRequested) break
                val now = System.currentTimeMillis()
                val amplitude = try { recorder?.maxAmplitude ?: 0 } catch (_: Exception) { 0 }
                if (amplitude > AMPLITUDE_THRESHOLD) lastSpeechTime = now
                if (now - startTime > MIN_SPEECH_MS && now - lastSpeechTime > SILENCE_STOP_MS) break
                if (now - startTime > MAX_RECORD_MS) break
            }
        } catch (e: Exception) {
            isRecording = false
            toast(latinIME, "Microphone failed: ${e.message}")
            return
        } finally {
            try { recorder?.stop() } catch (_: Exception) { }
            try { recorder?.release() } catch (_: Exception) { }
            isRecording = false
        }
        if (!audioFile.exists() || audioFile.length() == 0L) {
            toast(latinIME, "No voice heard, please try again")
            return
        }
        isUploading = true
        try {
            val base64 = Base64.encodeToString(audioFile.readBytes(), Base64.NO_WRAP)
            val lang = currentVoiceLang()
            val text = transcribe(base64, lang)
            if (text == null) {
                toast(latinIME, "Voice failed, please try again")
            } else if (text.isBlank()) {
                toast(latinIME, "No words heard, please try again")
            } else {
                mainHandler.post {
                    latinIME.currentInputConnection?.commitText(text, 1)
                }
            }
        } catch (e: Exception) {
            toast(latinIME, "Voice failed: ${e.message}")
        } finally {
            isUploading = false
            try { audioFile.delete() } catch (_: Exception) { }
        }
    }

    /** Language of the current keyboard subtype, mapped to the backend's language codes. */
    private fun currentVoiceLang(): String {
        val language = try {
            RichInputMethodManager.getInstance().currentSubtype.locale.language
        } catch (_: Exception) { null }
        return when (language) {
            "en" -> "en"
            "my" -> "my"
            else -> "zomi" // Zomi (Tedim) is the default
        }
    }

    /** POSTs the audio to the backend and returns the transcribed text, or null on failure. */
    private fun transcribe(base64Audio: String, lang: String): String? {
        val body = JSONObject()
            .put("audio", base64Audio)
            .put("mimeType", "audio/mp4")
            .put("lang", lang)
        val response = postToBackend(body) ?: return null
        val json = try { JSONObject(response) } catch (_: Exception) { return null }
        if (json.has("error")) return null
        return json.optString("text", "").trim()
    }

    /** Asks the backend to translate text. Returns the translation, or throws
     *  with the backend's error message (e.g. the daily limit is used up). */
    private fun translateText(text: String, source: String, target: String): String {
        val body = JSONObject()
            .put("action", "translate")
            .put("text", text)
            .put("source", source)
            .put("target", target)
        val response = postToBackend(body)
            ?: throw Exception("Could not reach the translation service.")
        val json = try { JSONObject(response) } catch (_: Exception) {
            throw Exception("Bad response from the translation service.")
        }
        if (json.has("error")) {
            throw Exception(json.optString("error", "Translation failed."))
        }
        val translated = json.optString("translatedText", "").trim()
        if (translated.isBlank()) throw Exception("Empty translation.")
        return translated
    }

    /** POSTs a JSON body to the backend and returns the raw response text,
     *  or null on failure. The backend answers with a redirect which the
     *  connection follows automatically. */
    private fun postToBackend(body: JSONObject): String? {
        val connection = (URL(BACKEND_URL).openConnection() as HttpURLConnection).apply {
            requestMethod = "POST"
            setRequestProperty("Content-Type", "application/json; charset=utf-8")
            connectTimeout = 30000
            readTimeout = 180000 // cold backend can take over 2 minutes on first use
            doOutput = true
        }
        try {
            connection.outputStream.use { it.write(body.toString().toByteArray(Charsets.UTF_8)) }
            if (connection.responseCode != HttpURLConnection.HTTP_OK) return null
            return connection.inputStream.bufferedReader().use { it.readText() }
        } catch (_: Exception) {
            return null
        } finally {
            connection.disconnect()
        }
    }

    private fun toast(context: Context, message: String) {
        mainHandler.post { Toast.makeText(context, message, Toast.LENGTH_SHORT).show() }
    }
}
