package com.jarvisvoice.app.offline

import ai.moonshine.voice.JNI
import ai.moonshine.voice.TranscriberOption
import ai.moonshine.voice.Transcript
import android.content.Context
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaRecorder
import android.os.Handler
import android.os.Looper
import com.jarvisvoice.app.util.JarvisLog
import com.jarvisvoice.app.voice.SpeakerLock
import com.jarvisvoice.app.voice.SpeechGate
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.util.concurrent.Semaphore
import java.util.concurrent.TimeUnit

/**
 * Offline Arabic speech recognition (Moonshine streaming over ONNX Runtime + JNI).
 *
 * Kotlin port of `OfflineStt.java` (4.21.7). The Moonshine JNI streaming path is
 * unchanged; the only behavioural change is defect 5: the old fake `anyReady()`
 * (which always returned `true`) is gone. The loader now runs a REAL readiness
 * check ([OfflineReadiness.check]) against the bundled model assets BEFORE
 * touching JNI, and fails with a clear Arabic error naming the missing files
 * instead of a late, cryptic "STT load" JNI failure.
 *
 * Model assets live in `assets/moonshine-ar/` and are copied to
 * `<files>/moonshine-ar-v1/` on first use ([prepareAssets]).
 */
class OfflineStt {

    interface Listener {
        fun onError(message: String)
        fun onPartial(text: String)
        fun onStatus(message: String)
        fun onText(text: String)
    }

    companion object {
        private const val TAG = "OfflineStt"
        private const val RATE = 16000
        private const val MODEL_ASSET_DIR = "moonshine-ar"
        private const val MODEL_FILES_DIR = "moonshine-ar-v1"
        private val OWNER = Semaphore(1)

        fun getLang(@Suppress("UNUSED_PARAMETER") context: Context): String = "ar"

        fun langLabelAr(@Suppress("UNUSED_PARAMETER") lang: String): String = "عربي"

        /**
         * Real readiness check against the bundled assets: returns
         * [OfflineReadiness.ReadinessResult.Ready] only when every file in
         * [OfflineReadiness.REQUIRED_MODEL_FILES] is present in
         * `assets/moonshine-ar/`, otherwise
         * [OfflineReadiness.ReadinessResult.Missing] naming the absent files.
         * Callers (e.g. [OfflineSession]) should call this BEFORE starting the
         * STT worker so the user gets a clear message instead of a JNI error.
         */
        fun checkReadiness(context: Context): OfflineReadiness.ReadinessResult {
            val present: Set<String> = try {
                context.assets.list(MODEL_ASSET_DIR)?.toSet() ?: emptySet()
            } catch (e: IOException) {
                JarvisLog.w(TAG, "could not list $MODEL_ASSET_DIR assets", e)
                emptySet()
            }
            return OfflineReadiness.check { name ->
                present.contains(name.removePrefix("$MODEL_ASSET_DIR/"))
            }
        }
    }

    private lateinit var app: Context
    @Volatile private var listening = false
    private val main = Handler(Looper.getMainLooper())
    @Volatile private var paused = false
    @Volatile private var recorder: AudioRecord? = null
    private var worker: Thread? = null

    fun getLang(): String = "ar"

    fun init(context: Context) {
        app = context.applicationContext
    }

    @Synchronized
    fun start(listener: Listener) {
        if (worker != null) return
        listening = true
        paused = false
        try {
            val prefs = app.getSharedPreferences("jarvis", 0)
            SpeechGate.pttMode = prefs.getBoolean("pttMode", false)
            SpeechGate.level = prefs.getInt("gateLevel", 0)
            SpeechGate.pttHeld = false
        } catch (e: Exception) {
            JarvisLog.w(TAG, "could not read speech-gate prefs, using defaults", e)
        }
        worker = Thread({ loop(listener) }, "offline-stt").also { it.start() }
    }

    fun pause(pause: Boolean) {
        paused = pause
    }

    fun close() {
        listening = false
        main.removeCallbacksAndMessages(null)
        recorder?.let { rec ->
            try {
                rec.stop()
            } catch (e: Exception) {
                JarvisLog.w(TAG, "error stopping AudioRecord on close", e)
            }
        }
    }

    private fun status(listener: Listener, message: String) {
        main.post {
            if (listening) listener.onStatus(message)
        }
    }

    private fun fail(listener: Listener, message: String) {
        main.post { listener.onError(message) }
    }

    /** Copies the Moonshine model assets to internal storage (atomic `.part` + rename). */
    @Throws(IOException::class)
    private fun prepareAssets(): File {
        val dir = File(app.filesDir, MODEL_FILES_DIR)
        if (!dir.exists() && !dir.mkdirs()) throw IOException("model directory")
        val names = app.assets.list(MODEL_ASSET_DIR) ?: emptyArray()
        for (name in names) {
            val target = File(dir, name)
            if (!target.isFile || target.length() <= 0) {
                val part = File(dir, "$name.part")
                app.assets.open("$MODEL_ASSET_DIR/$name").use { input ->
                    FileOutputStream(part).use { out ->
                        val buf = ByteArray(65536)
                        while (true) {
                            val n = input.read(buf)
                            if (n == -1) break
                            if (!listening) throw IOException("cancelled")
                            out.write(buf, 0, n)
                        }
                        out.fd.sync()
                    }
                }
                if (!part.renameTo(target)) throw IOException("model install failed")
            }
        }
        return dir
    }

    /** The streaming loop: mic -> SpeechGate -> Moonshine JNI -> transcript lines. */
    private fun loop(listener: Listener) {
        var acquired = false
        var h = -1
        var s = -1
        var rec: AudioRecord? = null
        try {
            var tries = 0
            while (listening && !acquired && tries < 50) {
                acquired = OWNER.tryAcquire(100, TimeUnit.MILLISECONDS)
                tries++
            }
            if (!listening) return
            if (!acquired) throw IOException("السمع السابق لسه بيقفل، جرب تاني")
            status(listener, "بيجهّز السمع العربي الخفيف...")
            // Defect 5: real readiness check BEFORE any JNI call, so a missing
            // model fails here with the file names instead of "STT load" later.
            when (val readiness = checkReadiness(app)) {
                is OfflineReadiness.ReadinessResult.Ready -> Unit
                is OfflineReadiness.ReadinessResult.Missing -> throw IOException(
                    "ملفات موديل السمع العربي ناقصة: " +
                        readiness.files.joinToString("، ") +
                        " — أعد تثبيت التطبيق أو نزّل الموديل من الإعدادات"
                )
            }
            val modelDir = prepareAssets()
            if (!listening) return
            JNI.ensureLibraryLoaded()
            h = JNI.moonshineLoadTranscriberFromFiles(
                modelDir.absolutePath,
                2,
                arrayOf<Any>(TranscriberOption("max_tokens_per_second", "13.0"))
            )
            if (h < 0) throw IOException("STT load $h")
            s = JNI.moonshineCreateStream(h, 0)
            if (s < 0) throw IOException("STT stream $s")
            if (JNI.moonshineStartStream(h, s) < 0) throw IOException("STT start")
            if (!listening) return
            val minBufferSize = AudioRecord.getMinBufferSize(
                RATE, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT
            )
            if (minBufferSize <= 0) throw IOException("mic format unsupported")
            rec = AudioRecord(
                MediaRecorder.AudioSource.VOICE_RECOGNITION,
                RATE,
                AudioFormat.CHANNEL_IN_MONO,
                AudioFormat.ENCODING_PCM_16BIT,
                maxOf(8192, minBufferSize)
            )
            recorder = rec
            if (rec.state != AudioRecord.STATE_INITIALIZED) throw IOException("mic unavailable")
            if (!listening) return
            rec.startRecording()
            val gate = SpeechGate()
            val samples = ShortArray(2048)
            val seen = HashSet<Long>()
            val ring = FloatArray(160000)
            var ringPos = 0
            var ringFill = 0
            status(listener, "سامعك، اتكلم (Moonshine عربي، أوفلاين)")
            var needReset = false
            var fed = 0
            while (listening) {
                val n = rec.read(samples, 0, 2048)
                if (n < 0) {
                    if (listening) throw IOException("mic read $n")
                    break
                }
                if (n == 0) {
                    Thread.sleep(20L)
                } else if (paused) {
                    needReset = true
                } else {
                    if (needReset) {
                        JNI.moonshineFreeStream(h, s)
                        s = JNI.moonshineCreateStream(h, 0)
                        if (s < 0) throw IOException("resume stream")
                        JNI.moonshineStartStream(h, s)
                        seen.clear()
                        needReset = false
                        fed = 0
                    }
                    val floats = FloatArray(n)
                    if (gate.pass(samples, n, System.currentTimeMillis())) {
                        for (i in 0 until n) floats[i] = samples[i] / 32768.0f
                    }
                    for (i in 0 until n) {
                        ring[ringPos] = floats[i]
                        ringPos = (ringPos + 1) % ring.size
                    }
                    ringFill = minOf(ring.size, ringFill + n)
                    val added = JNI.moonshineAddAudioToStream(h, s, floats, RATE, 0)
                    if (added < 0) throw IOException("STT audio $added")
                    fed += n
                    if (fed >= 8000) {
                        val tx: Transcript? = JNI.moonshineTranscribeStream(h, s, 0)
                        if (tx?.lines != null) {
                            for (line in tx.lines) {
                                val text = line.text
                                if (text != null && text.trim().isNotEmpty()) {
                                    val trimmed = text.trim()
                                    if (line.isComplete) {
                                        if (seen.add(line.id)) {
                                            var routeIt = true
                                            if (SpeakerLock.enabled(app)) {
                                                val pcm: FloatArray =
                                                    line.audioData?.takeIf { it.isNotEmpty() }
                                                        ?: run {
                                                            val want = minOf(
                                                                ringFill,
                                                                (line.duration * 16000.0f).toInt() + 3200
                                                            )
                                                            FloatArray(want) { i ->
                                                                ring[((ringPos - want + i) % ring.size + ring.size) % ring.size]
                                                            }
                                                        }
                                                // Defect 13 (Phase 3): the gate now
                                                // classifies the routed tool, so a
                                                // sensitive action is re-verified from
                                                // this utterance's audio, while a
                                                // short non-sensitive command is scored
                                                // from whatever audio exists. The
                                                // turn id is this utterance's line id:
                                                // the 5 s session never spans turns.
                                                val tool = CommandRouter.match(trimmed)?.tool
                                                val dec = SpeakerLock.gate(
                                                    app, trimmed, pcm,
                                                    tool = tool,
                                                    turnId = "offline:${line.id}",
                                                )
                                                // `Decision.message` is a var, so it cannot be
                                                // smart-cast after a null check — copy it first.
                                                val decMessage = dec.message
                                                if (decMessage != null) status(listener, decMessage)
                                                routeIt = dec.route
                                            }
                                            if (routeIt) {
                                                main.post {
                                                    if (listening && !paused) listener.onText(trimmed)
                                                }
                                            }
                                        }
                                    } else if (line.hasTextChanged) {
                                        main.post {
                                            if (listening && !paused) listener.onPartial(trimmed)
                                        }
                                    }
                                }
                            }
                            if (seen.size > 64) {
                                JNI.moonshineFreeStream(h, s)
                                s = JNI.moonshineCreateStream(h, 0)
                                if (s < 0) throw IOException("stream reset")
                                JNI.moonshineStartStream(h, s)
                                seen.clear()
                            }
                        }
                        fed = 0
                    }
                }
            }
        } catch (t: Throwable) {
            if (listening) {
                JarvisLog.e(TAG, "offline STT loop stopped with error", t)
                fail(listener, "السمع وقف: ${t.javaClass.simpleName}، ${t.message}")
            }
        } finally {
            listening = false
            recorder = null
            if (rec != null) {
                try {
                    rec.stop()
                } catch (e: Exception) {
                    JarvisLog.w(TAG, "error stopping AudioRecord in loop cleanup", e)
                }
                try {
                    rec.release()
                } catch (e: Exception) {
                    JarvisLog.w(TAG, "error releasing AudioRecord in loop cleanup", e)
                }
            }
            if (s >= 0 && h >= 0) {
                try {
                    JNI.moonshineFreeStream(h, s)
                } catch (e: Exception) {
                    JarvisLog.w(TAG, "error freeing Moonshine stream in loop cleanup", e)
                }
            }
            if (h >= 0) {
                try {
                    JNI.moonshineFreeTranscriber(h)
                } catch (e: Exception) {
                    JarvisLog.w(TAG, "error freeing Moonshine transcriber in loop cleanup", e)
                }
            }
            if (acquired) OWNER.release()
        }
    }
}

/**
 * Defect 5 fix — REAL offline readiness check.
 *
 * The old `OfflineStt.anyReady()` returned `true` unconditionally, so a missing
 * model only surfaced later as a cryptic JNI failure. This object is PURE
 * (no Android imports): the caller supplies a `filesExist` lambda that answers
 * whether a `moonshine-ar/<file>` path exists (in assets, or in the extracted
 * files dir), so the check is unit-testable on the JVM.
 */
object OfflineReadiness {

    /** Every file the Moonshine Arabic transcriber needs, relative to `moonshine-ar/`. */
    val REQUIRED_MODEL_FILES: List<String> = listOf(
        "moonshine-ar/encoder.ort",
        "moonshine-ar/decoder_kv.ort",
        "moonshine-ar/cross_kv.ort",
        "moonshine-ar/frontend.model.ort",
        "moonshine-ar/frontend.weights.ort",
        "moonshine-ar/adapter.ort",
        "moonshine-ar/tokenizer.bin",
        "moonshine-ar/streaming_config.json"
    )

    sealed interface ReadinessResult {
        data object Ready : ReadinessResult
        data class Missing(val files: List<String>) : ReadinessResult
    }

    /**
     * Returns [ReadinessResult.Ready] when every required model file exists,
     * otherwise [ReadinessResult.Missing] listing exactly the absent files
     * (in [REQUIRED_MODEL_FILES] order).
     */
    fun check(filesExist: (String) -> Boolean): ReadinessResult {
        val missing = REQUIRED_MODEL_FILES.filterNot { filesExist(it) }
        return if (missing.isEmpty()) ReadinessResult.Ready
        else ReadinessResult.Missing(missing)
    }
}
