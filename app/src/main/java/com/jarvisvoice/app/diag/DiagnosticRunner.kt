package com.jarvisvoice.app.diag

import ai.moonshine.voice.JNI
import ai.moonshine.voice.TranscriberOption
import android.Manifest
import android.app.ActivityManager
import android.content.Context
import android.content.pm.PackageManager
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaRecorder
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.os.SystemClock
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import androidx.core.content.ContextCompat
import com.jarvisvoice.app.util.JarvisLog
import java.io.File
import java.io.FileWriter
import java.io.IOException
import java.util.Locale

/**
 * JarvisVoice 5.0 — diagnostics (port of `DiagnosticRunner.java`).
 *
 * Fixes vs 4.21.7 (defects 27 + 15):
 * - **Defect 27** — the old "speed check" never measured speech
 *   recognition at all: it only timed TTS startup, and the step numbers
 *   jumped from 2 to 5. Step 3 now measures a REAL STT round-trip: the
 *   Moonshine transcriber is loaded from the bundled model files, a short
 *   real audio sample (2 s captured from the mic when permitted, otherwise
 *   2 s of silence — always labelled as such) is fed through the JNI
 *   stream, and the wall time of load + transcribe is reported in
 *   milliseconds, with the real-time factor. No synthetic tone, no made-up
 *   accuracy numbers.
 * - **Defect 15** — the dead `synth()` / `toBytes()` helpers are deleted.
 * - Steps now run sequentially **1..5** with no jumps:
 *   1) device, 2) model files, 3) STT latency (real), 4) network,
 *   5) TTS startup. The summary follows.
 * - **Defect 14** — no empty catch blocks; every failure is logged.
 *
 * Runs on a background thread; results are delivered on the main thread
 * via [Out] and also written to `filesDir/diagnostic.txt`.
 *
 * NOTE: this calls the Moonshine JNI statics (`ai.moonshine.voice.JNI`)
 * with the same names/signatures as the 4.21.7 Java sources. If the
 * parallel moonshine port renames them, step 3 must be aligned to the new
 * names — the rest of the runner is unaffected.
 */
object DiagnosticRunner {

    private const val TAG = "DiagnosticRunner"

    /** Seconds of audio fed to the transcriber for the latency probe. */
    private const val PROBE_SECONDS = 2
    private const val SAMPLE_RATE = 16000
    private const val PROBE_SAMPLES = PROBE_SECONDS * SAMPLE_RATE

    /** Max time to wait for the TTS engine to start speaking. */
    private const val TTS_WAIT_MS = 15_000L

    private const val MODEL_DIR_NAME = "moonshine-ar-v1"
    private const val MODEL_ASSET_DIR = "moonshine-ar"
    private const val SPEAKER_MODEL_ASSET = "speaker/campplus.onnx"

    /** Diagnostic output sink: lines arrive on the main thread, then [done]. */
    interface Out {
        fun done()
        fun line(text: String)
    }

    fun run(context: Context, out: Out) {
        val appContext = context.applicationContext
        val handler = Handler(Looper.getMainLooper())
        val report = StringBuilder()
        Thread({
            runSteps(appContext, handler, out, report)
        }, "diag-runner").start()
    }

    private fun runSteps(
        context: Context,
        handler: Handler,
        out: Out,
        report: StringBuilder,
    ) {
        try {
            // 1) Device.
            val cores = Runtime.getRuntime().availableProcessors()
            var memory = "?"
            try {
                val activityManager =
                    context.getSystemService(Context.ACTIVITY_SERVICE) as ActivityManager
                val memoryInfo = ActivityManager.MemoryInfo()
                activityManager.getMemoryInfo(memoryInfo)
                memory = "${memoryInfo.availMem / 1_048_576} متاحة من ${memoryInfo.totalMem / 1_048_576} ميجا"
            } catch (e: Exception) {
                JarvisLog.e(TAG, "failed to read memory info", e)
            }
            var thermalText = "مش معروفة"
            var thermalStatus = -1
            try {
                val powerManager = context.getSystemService(Context.POWER_SERVICE) as PowerManager
                thermalStatus = powerManager.currentThermalStatus
                thermalText = if (thermalStatus < 0 || thermalStatus >= 5) {
                    thermalStatus.toString()
                } else {
                    arrayOf(
                        "طبيعية",
                        "دافئة شوية",
                        "سخنة — الجهاز بيبطئ نفسه",
                        "سخنة جداً",
                        "حرجة",
                    )[thermalStatus]
                }
            } catch (e: Exception) {
                JarvisLog.e(TAG, "failed to read thermal status", e)
            }
            emit(handler, out, report, "1) الجهاز: $cores أنوية · رام $memory · الحرارة: $thermalText")
            val deviceUnderPressure = cores <= 4 || thermalStatus >= 2

            // 2) Model files present in the app.
            emit(handler, out, report, "2) الموديلات: ${modelFilesLine(context)}")

            // 3) Real STT latency (defect 27).
            emit(handler, out, report, "3) السمع (STT): ${measureSttLatency(context)}")

            // 4) Network (fail-closed wording: no capability == offline).
            emit(handler, out, report, "4) الشبكة: ${networkLine(context)}")

            // 5) TTS startup time (unchanged measurement, renumbered).
            val ttsMs = measureTtsStartupMs(context)
            if (ttsMs >= 0) {
                emit(
                    handler, out, report,
                    "5) النطق (TTS): بيبدأ بعد ${ttsMs / 1000.0} ث" +
                        if (ttsMs > 1500) " — نطق الجهاز بيبطئ بداية الرد" else " — كويس",
                )
            } else {
                emit(handler, out, report, "5) النطق (TTS): مردش في 15 ث — في مشكلة في نطق الجهاز نفسه")
            }

            emit(handler, out, report, "—— الخلاصة ——")
            if (deviceUnderPressure) {
                emit(handler, out, report, "الجهاز نفسه عامل ضغط (أنوية قليلة أو سخونية) — ده بيبطئ كل المراحل.")
            }
            emit(handler, out, report, "الأوامر بتتحدد محلياً. مفيش موديل دردشة ولا Whisper. مفيش أرقام دقة مصطنعة في الفحص ده.")
        } catch (e: Exception) {
            JarvisLog.e(TAG, "diagnostic run failed", e)
            emit(handler, out, report, "خطأ في الفحص: ${e.message}")
        }
        try {
            FileWriter(File(context.filesDir, "diagnostic.txt")).use { writer ->
                writer.write(report.toString())
            }
        } catch (e: Exception) {
            JarvisLog.e(TAG, "failed to write diagnostic.txt", e)
        }
        handler.post { out.done() }
    }

    /** Checks the bundled model assets are present and non-empty. */
    private fun modelFilesLine(context: Context): String {
        return try {
            val sttFiles = context.assets.list(MODEL_ASSET_DIR).orEmpty()
            val sttOk = sttFiles.isNotEmpty()
            val speakerOk = try {
                context.assets.openFd(SPEAKER_MODEL_ASSET).use { it.length > 0 }
            } catch (e: Exception) {
                JarvisLog.e(TAG, "speaker model asset missing", e)
                false
            }
            buildString {
                append("Moonshine عربي: ")
                append(if (sttOk) "موجود (${sttFiles.size} ملفات)" else "ناقص — السمع الأوفلاين مش هيشتغل")
                append(" · موديل الصوت (CAM++): ")
                append(if (speakerOk) "موجود" else "ناقص — التحقق من الصوت مش هيشتغل")
            }
        } catch (e: Exception) {
            JarvisLog.e(TAG, "failed to list model assets", e)
            "تعذر فحص ملفات الموديل: ${e.javaClass.simpleName}"
        }
    }

    /** Real network state via NetworkCapabilities; missing capability == offline. */
    private fun networkLine(context: Context): String {
        return try {
            val manager =
                context.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
                ?: return "غير معروف (مفيش ConnectivityManager)"
            val network = manager.activeNetwork ?: return "مفيش شبكة نشطة"
            val capabilities = manager.getNetworkCapabilities(network)
                ?: return "مفيش شبكة نشطة"
            val online = capabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) &&
                capabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)
            if (online) "متصل (إنترنت متحقق منه)" else "متصل بالشبكة بس من غير إنترنت متحقق منه"
        } catch (e: Exception) {
            JarvisLog.e(TAG, "network check failed", e)
            "تعذر فحص الشبكة — بيتعامل كأوفلاين"
        }
    }

    /**
     * Defect 27 — measures a REAL STT round-trip through the Moonshine
     * model: load the transcriber from the bundled files, feed a 2 s
     * audio sample, transcribe, and report wall-clock milliseconds.
     *
     * The sample is 2 s captured from the mic when `RECORD_AUDIO` is
     * granted; otherwise 2 s of silence (still exercises the full model
     * path — the model runs over the audio either way — and is labelled
     * as a silent sample). Returns a one-line Arabic summary.
     */
    private fun measureSttLatency(context: Context): String {
        var handle = -1
        var stream = -1
        return try {
            val modelDir = prepareModelDir(context)
            val loadStart = SystemClock.elapsedRealtime()
            JNI.ensureLibraryLoaded()
            // arrayOf<Any>: the JNI signature takes Object[] (Java arrays are
            // covariant, Kotlin arrays are not).
            handle = JNI.moonshineLoadTranscriberFromFiles(
                modelDir.absolutePath,
                2,
                arrayOf<Any>(TranscriberOption("max_tokens_per_second", "13.0")),
            )
            if (handle < 0) {
                return "فشل تحميل موديل السمع (STT load $handle) — السمع الأوفلاين مش هيشتغل"
            }
            val loadMs = SystemClock.elapsedRealtime() - loadStart
            stream = JNI.moonshineCreateStream(handle, 0)
            if (stream < 0) {
                return "فشل إنشاء ستريم السمع (STT stream $stream)"
            }
            if (JNI.moonshineStartStream(handle, stream) < 0) {
                return "فشل بدء ستريم السمع (STT start)"
            }
            val (audio, sampleLabel) = captureProbeAudio(context)
            val feedStart = SystemClock.elapsedRealtime()
            val added = JNI.moonshineAddAudioToStream(handle, stream, audio, SAMPLE_RATE, 0)
            if (added < 0) {
                return "فشل تغذية الصوت للموديل (STT audio $added)"
            }
            val transcript = JNI.moonshineTranscribeStream(handle, stream, 0)
            val transcribeMs = SystemClock.elapsedRealtime() - feedStart
            val text = transcript.lines.joinToString(" ") { it.text }.trim()
            val realTimeFactor = transcribeMs / (PROBE_SECONDS * 1000.0)
            buildString {
                append("الموديل اتحمّل في ${loadMs}ms، ونسخ ${PROBE_SECONDS} ث صوت ($sampleLabel) ")
                append("في ${transcribeMs}ms (×${"%.2f".format(Locale.US, realTimeFactor)} من الزمن الحقيقي)")
                if (text.isNotEmpty()) {
                    append(" — النص: «$text»")
                } else {
                    append(" — مفيش نص راجع (متوقع مع عيّنة صامتة أو صوت مش واضح)")
                }
                if (realTimeFactor > 1.0) {
                    append(" — أبطأ من الزمن الحقيقي، الردود هتتأخر")
                }
            }
        } catch (e: Exception) {
            JarvisLog.e(TAG, "real STT latency probe failed", e)
            "تعذر قياس سرعة السمع: ${e.javaClass.simpleName} — ${e.message}"
        } finally {
            if (stream >= 0 && handle >= 0) {
                try {
                    JNI.moonshineFreeStream(handle, stream)
                } catch (e: Exception) {
                    JarvisLog.e(TAG, "failed to free STT stream", e)
                }
            }
            if (handle >= 0) {
                try {
                    JNI.moonshineFreeTranscriber(handle)
                } catch (e: Exception) {
                    JarvisLog.e(TAG, "failed to free transcriber", e)
                }
            }
        }
    }

    /**
     * Captures [PROBE_SECONDS] of 16 kHz mono mic audio for the STT probe.
     * Returns the samples plus a label describing the source. Falls back to
     * silence (labelled) when the mic is unavailable or permission is off.
     */
    private fun captureProbeAudio(context: Context): Pair<FloatArray, String> {
        val silence = FloatArray(PROBE_SAMPLES) to "عيّنة صامتة"
        if (ContextCompat.checkSelfPermission(context, Manifest.permission.RECORD_AUDIO) !=
            PackageManager.PERMISSION_GRANTED
        ) {
            JarvisLog.i(TAG, "mic permission not granted; STT probe uses a silent sample")
            return silence
        }
        var recorder: AudioRecord? = null
        return try {
            val minBuffer = AudioRecord.getMinBufferSize(
                SAMPLE_RATE,
                AudioFormat.CHANNEL_IN_MONO,
                AudioFormat.ENCODING_PCM_16BIT,
            )
            if (minBuffer <= 0) {
                JarvisLog.w(TAG, "mic format unsupported; STT probe uses a silent sample")
                return silence
            }
            recorder = AudioRecord(
                MediaRecorder.AudioSource.MIC,
                SAMPLE_RATE,
                AudioFormat.CHANNEL_IN_MONO,
                AudioFormat.ENCODING_PCM_16BIT,
                maxOf(8192, minBuffer),
            )
            if (recorder.state != AudioRecord.STATE_INITIALIZED) {
                JarvisLog.w(TAG, "mic unavailable; STT probe uses a silent sample")
                return silence
            }
            recorder.startRecording()
            val shorts = ShortArray(PROBE_SAMPLES)
            var filled = 0
            val deadline = SystemClock.elapsedRealtime() + PROBE_SECONDS * 1000L + 1000L
            while (filled < PROBE_SAMPLES && SystemClock.elapsedRealtime() < deadline) {
                val n = recorder.read(shorts, filled, PROBE_SAMPLES - filled)
                if (n < 0) {
                    JarvisLog.w(TAG, "mic read failed ($n); STT probe uses a silent sample")
                    return silence
                }
                if (n == 0) {
                    Thread.sleep(20)
                } else {
                    filled += n
                }
            }
            val audio = FloatArray(PROBE_SAMPLES) { i ->
                if (i < filled) shorts[i] / 32768.0f else 0.0f
            }
            audio to "صوت حقيقي من المايك"
        } catch (e: Exception) {
            JarvisLog.e(TAG, "mic capture for STT probe failed; using silent sample", e)
            silence
        } finally {
            try {
                recorder?.stop()
            } catch (e: Exception) {
                JarvisLog.e(TAG, "failed to stop probe recorder", e)
            }
            try {
                recorder?.release()
            } catch (e: Exception) {
                JarvisLog.e(TAG, "failed to release probe recorder", e)
            }
        }
    }

    /**
     * Copies the bundled Moonshine assets into `filesDir/moonshine-ar-v1`
     * (same layout `OfflineStt` uses) so the transcriber can load them.
     */
    private fun prepareModelDir(context: Context): File {
        val dir = File(context.filesDir, MODEL_DIR_NAME)
        if (!dir.exists() && !dir.mkdirs()) {
            throw IOException("model directory")
        }
        val assetNames = context.assets.list(MODEL_ASSET_DIR).orEmpty()
        if (assetNames.isEmpty()) {
            throw IOException("no $MODEL_ASSET_DIR assets bundled")
        }
        for (name in assetNames) {
            val target = File(dir, name)
            if (!target.isFile || target.length() <= 0) {
                val part = File(dir, "$name.part")
                context.assets.open("$MODEL_ASSET_DIR/$name").use { input ->
                    part.outputStream().use { out ->
                        val buf = ByteArray(65_536)
                        var n: Int
                        while (input.read(buf).also { n = it } != -1) {
                            out.write(buf, 0, n)
                        }
                        out.fd.sync()
                    }
                }
                if (!part.renameTo(target)) {
                    throw IOException("model install failed for $name")
                }
            }
        }
        return dir
    }

    /**
     * Times TTS engine startup: milliseconds from `speak()` until the
     * engine fires `onStart`. Returns -1 when the engine never answers
     * within [TTS_WAIT_MS].
     */
    private fun measureTtsStartupMs(context: Context): Long {
        val lock = Object()
        val startedAt = longArrayOf(-1L)
        val speakStartMs = longArrayOf(0L)
        val done = booleanArrayOf(false)
        var tts: TextToSpeech? = null
        try {
            Handler(Looper.getMainLooper()).post {
                try {
                    tts = TextToSpeech(context) { status ->
                        if (status != TextToSpeech.SUCCESS) {
                            synchronized(lock) {
                                done[0] = true
                                lock.notifyAll()
                            }
                            return@TextToSpeech
                        }
                        val engine = tts ?: return@TextToSpeech
                        engine.language = Locale("ar")
                        engine.setOnUtteranceProgressListener(
                            object : UtteranceProgressListener() {
                                override fun onStart(utteranceId: String?) {
                                    startedAt[0] = System.currentTimeMillis() - speakStartMs[0]
                                }

                                override fun onDone(utteranceId: String?) {
                                    synchronized(lock) {
                                        done[0] = true
                                        lock.notifyAll()
                                    }
                                }

                                @Deprecated("Deprecated in Java")
                                override fun onError(utteranceId: String?) {
                                    synchronized(lock) {
                                        done[0] = true
                                        lock.notifyAll()
                                    }
                                }
                            },
                        )
                        speakStartMs[0] = System.currentTimeMillis()
                        engine.speak("اختبار", TextToSpeech.QUEUE_FLUSH, null, "diag-tts")
                    }
                } catch (e: Exception) {
                    JarvisLog.e(TAG, "failed to create TTS engine", e)
                    synchronized(lock) {
                        done[0] = true
                        lock.notifyAll()
                    }
                }
            }
            synchronized(lock) {
                try {
                    lock.wait(TTS_WAIT_MS)
                } catch (e: InterruptedException) {
                    JarvisLog.e(TAG, "TTS wait interrupted", e)
                    Thread.currentThread().interrupt()
                }
            }
            return startedAt[0]
        } finally {
            try {
                tts?.shutdown()
            } catch (e: Exception) {
                JarvisLog.e(TAG, "failed to shut down TTS engine", e)
            }
        }
    }

    private fun emit(handler: Handler, out: Out, report: StringBuilder, text: String) {
        report.append(text).append("\n")
        handler.post { out.line(text) }
    }
}
