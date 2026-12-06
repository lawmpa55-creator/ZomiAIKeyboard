// SPDX-License-Identifier: GPL-3.0-only
package helium314.keyboard.latin.utils

import android.Manifest
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.media.MediaRecorder
import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.view.inputmethod.InputConnection
import android.view.inputmethod.EditorInfo
import java.util.concurrent.atomic.AtomicInteger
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
 * Translation: opens the Zomi AI Translate website (free, Gemini-powered).
 */
object ZomiVoiceInput {
    // Speech-to-text backend (Apps Script, deployed 2026-12-06, Version 3).
    // POST {"audio": base64, "mimeType": "audio/mp4", "lang": "zomi"|"en"|"my"} -> {"text": "..."}.
    private const val BACKEND_URL =
        "https://script.google.com/macros/s/AKfycbzausU-3HHT9FdrMS6_h3qgV56ExJAEuTtTF3J18I7sTdF6SIf1YjgYukIY2Rq9qhOVqQ/exec"
    private const val TRANSLATE_URL =
        "https://script.google.com/macros/s/AKfycbwMGbEOb8-hcKb-3q6WlIJI_wjc8xpzyGcemtRqW-wFmbYjIOFF3oIITtevF3HYWuXQ/exec"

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
    private var stopRequested = false

    private val generation = AtomicInteger()

    fun cancel() {
        generation.incrementAndGet()
        stopRequested = true
    }

    fun openTranslator(context: Context) {
        val intent = Intent(Intent.ACTION_VIEW, Uri.parse(TRANSLATE_URL))
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        context.startActivity(intent)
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
        val editor = latinIME.currentInputEditorInfo ?: return
        val connection = latinIME.currentInputConnection ?: return
        if (ContextCompat.checkSelfPermission(latinIME, Manifest.permission.RECORD_AUDIO)
            != PackageManager.PERMISSION_GRANTED) {
            toast(latinIME, "Microphone needed: allow it in Settings → Apps → Zomi AI Keyboard → Permissions")
            return
        }
        val lang = currentVoiceLang()
        val token = generation.incrementAndGet()
        stopRequested = false
        isRecording = true
        toast(latinIME, "Listening… tap the mic again to stop")
        Thread {
            try { recordAndTranscribe(latinIME, editor, connection, lang, token) }
            finally { isRecording = false; isUploading = false }
        }.start()
    }

    private fun isPasswordField(latinIME: LatinIME): Boolean {
        val inputType = latinIME.currentInputEditorInfo?.inputType ?: return false
        val variation = inputType and InputType.TYPE_MASK_VARIATION
        return when (inputType and InputType.TYPE_MASK_CLASS) {
            InputType.TYPE_CLASS_TEXT -> variation == InputType.TYPE_TEXT_VARIATION_PASSWORD ||
                variation == InputType.TYPE_TEXT_VARIATION_VISIBLE_PASSWORD ||
                variation == InputType.TYPE_TEXT_VARIATION_WEB_PASSWORD
            InputType.TYPE_CLASS_NUMBER -> variation == InputType.TYPE_NUMBER_VARIATION_PASSWORD
            else -> true
        }
    }

    private fun recordAndTranscribe(latinIME: LatinIME, editor: EditorInfo,
                                    connection: InputConnection, lang: String, token: Int) {
        val audioFile = File.createTempFile("zomi-voice-", ".m4a", latinIME.cacheDir)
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
            val startTime = SystemClock.elapsedRealtime()
            var lastSpeechTime = startTime
            while (true) {
                Thread.sleep(POLL_MS)
                if (stopRequested) break
                val now = SystemClock.elapsedRealtime()
                val amplitude = try { recorder?.maxAmplitude ?: 0 } catch (_: Exception) { 0 }
                if (amplitude > AMPLITUDE_THRESHOLD) lastSpeechTime = now
                if (now - startTime > MIN_SPEECH_MS && now - lastSpeechTime > SILENCE_STOP_MS) break
                if (now - startTime > MAX_RECORD_MS) break
            }
        } catch (e: Exception) {
            audioFile.delete()
            toast(latinIME, "Microphone could not start. Check Android microphone permissions.")
            return
        } finally {
            try { recorder?.stop() } catch (_: Exception) { }
            try { recorder?.release() } catch (_: Exception) { }
        }
        if (token != generation.get()) { audioFile.delete(); return }
        if (!audioFile.exists() || audioFile.length() == 0L) {
            audioFile.delete()
            toast(latinIME, "No voice heard, please try again")
            return
        }
        isUploading = true
        isRecording = false
        try {
            val base64 = Base64.encodeToString(audioFile.readBytes(), Base64.NO_WRAP)
            if (token != generation.get()) return
            val text = transcribe(base64, lang)
            if (text == null) {
                toast(latinIME, "Voice failed, please try again")
            } else if (text.isBlank()) {
                toast(latinIME, "No words heard, please try again")
            } else {
                mainHandler.post {
                    if (token == generation.get() && latinIME.currentInputEditorInfo === editor &&
                        latinIME.currentInputConnection === connection && !isPasswordField(latinIME)) {
                        latinIME.onTextInput(text)
                    }
                }
            }
        } catch (e: Exception) {
            toast(latinIME, "Voice service unavailable. Please try again.")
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
            "ctd" -> "zomi"
            else -> "en"
        }
    }

    /** POSTs the audio to the backend and returns the transcribed text, or null on failure. */
    private fun transcribe(base64Audio: String, lang: String): String? {
        val body = JSONObject()
            .put("audio", base64Audio)
            .put("mimeType", "audio/mp4")
            .put("lang", lang)
            .toString()
        val connection = (URL(BACKEND_URL).openConnection() as HttpURLConnection).apply {
            requestMethod = "POST"
            setRequestProperty("Content-Type", "application/json; charset=utf-8")
            connectTimeout = 30000
            readTimeout = 180000 // cold backend can take over 2 minutes on first use
            doOutput = true
        }
        try {
            connection.outputStream.use { it.write(body.toByteArray(Charsets.UTF_8)) }
            val code = connection.responseCode
            val response = if (code == HttpURLConnection.HTTP_OK) {
                connection.inputStream.bufferedReader().use { it.readText() }
            } else {
                return null
            }
            val json = JSONObject(response)
            if (json.has("error")) return null
            return json.optString("text", "").trim()
        } finally {
            connection.disconnect()
        }
    }

    private fun toast(context: Context, message: String) {
        mainHandler.post { Toast.makeText(context, message, Toast.LENGTH_SHORT).show() }
    }
}
