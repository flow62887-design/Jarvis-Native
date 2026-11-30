package com.jarvisvoice.app.voice

import ai.moonshine.voice.JNI
import ai.moonshine.voice.TranscriberOption
import android.content.Context
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioTrack
import android.os.Handler
import android.os.Looper
import com.jarvisvoice.app.util.AudioFocusHelper
import com.jarvisvoice.app.util.JarvisLog
import java.io.File
import java.io.FileOutputStream
import java.io.IOException

/**
 * Offline Jarvis voice (defect 24): speaks offline replies with the Moonshine
 * TTS synthesizer from the JNI bridge instead of the robotic system TTS.
 *
 * The JNI natives (`moonshineCreateTtsSynthesizerFromFiles`,
 * `moonshineTextToSpeech`, …) existed in 4.21.7 but were NEVER called — the
 * old [com.jarvisvoice.app.offline.OfflineSession] only ever used Android's
 * `TextToSpeech`. This wrapper wires them up, plays the synthesized PCM
 * through [AudioTrack] with [AudioFocusHelper] (defect 23), and falls back
 * to system TTS whenever Moonshine cannot speak.
 *
 * HONEST STATUS (2026-11-30, verified against the bundled assets AND the
 * APK-extracted assets): **no TTS model files are bundled anywhere.**
 * `app/src/main/assets/` contains only `moonshine-ar/` (the 8 STT files) and
 * `speaker/` (the CAM++ voiceprint model); the APK-extracted assets are
 * byte-identical in content. So on a device today this engine initialises
 * into [TtsEngine.SYSTEM] and every reply still uses system TTS — exactly
 * as before, with no behaviour change. The wrapper, the init-failure path
 * and the fallback are all implemented and ready: the moment a TTS bundle
 * is added under `assets/moonshine-tts/` (see [MODEL_ASSET_DIR]), the next
 * session speaks with the Moonshine voice with no code change. Which files
 * the bundle must contain is NOT hard-coded here — the file set varies by
 * language/voice upstream, and the native library itself reports it via
 * `moonshineGetTtsDependencies` / `moonshineGetTtsVoices` at init time
 * (logged, truncated to 500 chars). Upstream (`moonshine-voice`, TTS
 * download) a bundle is a G2P part (`g2p-config.json`,
 * `dict_filtered_heteronyms.tsv`, a G2P `model.onnx`) plus a Kokoro
 * acoustic part (`config.json`, `onnx-config.json`, a TTS `model.onnx`)
 * plus one voice file under `voices/` (e.g. `af_heart.kokorovoice` for
 * the English example) — the Arabic bundle will differ in dictionary and
 * voice, so the exact list must be taken from the dependency query for
 * the bundle actually shipped, not from this comment.
 *
 * Threading: [prepare] is synchronous and does file I/O + JNI model load,
 * so callers MUST call it off the main thread. [speak] returns immediately
 * (true = Moonshine accepted the utterance and will call one of the
 * callbacks on the main thread; false = not available, caller must use
 * system TTS). Synthesis + playback run on a dedicated worker thread.
 * [stop] cancels an in-flight utterance; [close] frees the native handle
 * (deferred until a running synthesis finishes, so the native code is
 * never freed under a live call).
 *
 * The native `.so` signatures in [JNI] are NOT touched: this file only
 * calls them. LiveSession's audio path (Gemini voices) is untouched —
 * this engine is offline-only.
 */
class JarvisTts(context: Context) {

    companion object {
        private const val TAG = "JarvisTts"

        /** Asset dir for the (not yet bundled) Moonshine TTS model files. */
        const val MODEL_ASSET_DIR = "moonshine-tts"

        /** Extracted copy of the TTS model, mirroring `OfflineStt`'s `moonshine-ar-v1`. */
        const val MODEL_FILES_DIR = "moonshine-tts-v1"

        /** Longest reply accepted for Moonshine synthesis (chars). Longer text is cut. */
        const val MAX_TEXT_CHARS = 4000

        /** Longest single synthesis chunk (chars). Replies are split at sentence ends. */
        const val MAX_CHUNK_CHARS = 200

        /** Most chunks a single reply may produce. */
        const val MAX_CHUNKS = 20
    }

    private val ctx: Context = context.applicationContext
    private val main = Handler(Looper.getMainLooper())
    private val audioFocus = AudioFocusHelper(ctx)
    private val stateMachine = JarvisTtsStateMachine()

    @Volatile private var handle: Int = -1
    @Volatile private var stopRequested: Boolean = false
    @Volatile private var synthesisActive: Boolean = false
    @Volatile private var closeRequested: Boolean = false
    @Volatile private var currentTrack: AudioTrack? = null

    /** True only when the Moonshine synthesizer is loaded and ready to speak. */
    fun isMoonshineAvailable(): Boolean =
        stateMachine.isMoonshineAvailable && handle >= 0

    /** Which engine would speak right now — for the UI to show the active voice. */
    val engine: TtsEngine get() = stateMachine.engine

    /** Short label for the active voice, for the UI. */
    fun voiceLabel(): String =
        if (isMoonshineAvailable()) "Moonshine (أوفلاين)" else "نطق الجهاز"

    /**
     * Loads the Moonshine TTS synthesizer from the bundled model files.
     * Synchronous — MUST be called off the main thread. Safe to call more
     * than once; a second call is a no-op while the engine is ready.
     * Never throws: every failure is logged and leaves the engine in
     * [TtsEngine.SYSTEM] fallback, so the caller can keep using system TTS.
     */
    fun prepare() {
        if (isMoonshineAvailable()) return
        stateMachine.onPrepareStarted()
        try {
            val names = listAssetsRecursive(MODEL_ASSET_DIR)
            when (val readiness = TtsModelReadiness.check(names)) {
                is TtsModelReadiness.Result.Missing -> {
                    stateMachine.onModelMissing()
                    JarvisLog.w(
                        TAG,
                        "no Moonshine TTS model in assets/$MODEL_ASSET_DIR — " +
                            "offline replies stay on system TTS until a TTS bundle is added there"
                    )
                    return
                }
                is TtsModelReadiness.Result.Ready -> {
                    val dir = prepareAssets(readiness.files)
                    JNI.ensureLibraryLoaded()
                    // The native layer is the authority on which files a TTS
                    // bundle needs and which voices it offers — log both so
                    // the first device run shows the real answer.
                    try {
                        val deps = JNI.moonshineGetTtsDependencies(
                            dir.absolutePath, emptyArray<TranscriberOption>()
                        )
                        if (deps.isNotBlank()) {
                            JarvisLog.i(TAG, "TTS dependencies: ${deps.take(500)}")
                        }
                    } catch (e: Exception) {
                        JarvisLog.w(TAG, "moonshineGetTtsDependencies failed", e)
                    }
                    try {
                        val voices = JNI.moonshineGetTtsVoices(
                            dir.absolutePath, emptyArray<TranscriberOption>()
                        )
                        if (voices.isNotBlank()) {
                            JarvisLog.i(TAG, "TTS voices: ${voices.take(500)}")
                        }
                    } catch (e: Exception) {
                        JarvisLog.w(TAG, "moonshineGetTtsVoices failed", e)
                    }
                    // No voice option is passed: the native default voice is
                    // used until a real bundle + its voices string are known
                    // from device logs (voice selection is a follow-up).
                    val h = JNI.moonshineCreateTtsSynthesizerFromFiles(
                        dir.absolutePath,
                        readiness.files.toTypedArray(),
                        emptyArray<TranscriberOption>()
                    )
                    if (h < 0) {
                        stateMachine.onInitFailed()
                        val detail = try {
                            JNI.moonshineErrorToString(h)
                        } catch (_: Exception) {
                            "unknown error"
                        }
                        JarvisLog.e(
                            TAG,
                            "moonshineCreateTtsSynthesizerFromFiles failed: $h ($detail)"
                        )
                        return
                    }
                    handle = h
                    stateMachine.onInitSucceeded()
                    JarvisLog.i(
                        TAG,
                        "Moonshine TTS synthesizer ready " +
                            "(handle=$h, ${readiness.files.size} files)"
                    )
                }
            }
        } catch (t: Throwable) {
            stateMachine.onInitFailed()
            JarvisLog.e(TAG, "Moonshine TTS init failed — falling back to system TTS", t)
        }
    }

    /**
     * Speaks [text] with the Moonshine voice.
     *
     * Returns false when Moonshine is unavailable (no model, init failed,
     * or a previous synthesis failed) or the text is blank — the caller
     * MUST then speak with system TTS. Returns true when the utterance was
     * accepted: exactly one of [onDone] / [onError] is invoked later on the
     * main thread. [onError] means the utterance did not play (or did not
     * finish) and the caller should fall back to system TTS for this text;
     * the engine is also demoted to [TtsEngine.SYSTEM] so later utterances
     * go straight to the fallback instead of retrying a broken synthesizer.
     * [stop] cancels an accepted utterance; then [onDone] is invoked
     * (not [onError]) so the session resumes listening instead of
     * re-speaking a stopped reply through the fallback.
     */
    fun speak(text: String, onDone: () -> Unit, onError: () -> Unit): Boolean {
        if (!isMoonshineAvailable()) return false
        val chunks = TtsTextChunker.split(text, MAX_CHUNK_CHARS, MAX_CHUNKS)
        if (chunks.isEmpty()) return false
        stopRequested = false
        closeRequested = false
        Thread({
            synthesisActive = true
            try {
                // Synthesize every chunk first, then play once: a failure
                // mid-utterance must fall back to system TTS for the WHOLE
                // reply instead of double-speaking a half-played one.
                val pcmChunks = ArrayList<PcmChunk>(chunks.size)
                for (part in chunks) {
                    if (stopRequested) {
                        main.post { onDone() }
                        return@Thread
                    }
                    val h = handle
                    if (h < 0) throw IOException("TTS synthesizer was closed mid-utterance")
                    val result = JNI.moonshineTextToSpeech(
                        h, part, emptyArray<TranscriberOption>()
                    )
                    val samples = result.samples
                    val rate = result.sampleRateHz
                    if (samples == null || samples.isEmpty() || rate <= 0) {
                        throw IOException(
                            "empty synthesis result for a ${part.length}-char chunk"
                        )
                    }
                    pcmChunks.add(PcmChunk(rate, samples))
                }
                val pcm = PcmChunkAssembler.assemble(pcmChunks)
                    ?: throw IOException("could not assemble TTS chunks (sample-rate mismatch)")
                if (stopRequested) {
                    main.post { onDone() }
                    return@Thread
                }
                if (!playPcm16(
                        PcmChunkAssembler.toPcm16(pcm),
                        pcmChunks.first().sampleRateHz
                    )
                ) {
                    throw IOException("AudioTrack playback failed")
                }
                main.post { onDone() }
            } catch (t: Throwable) {
                if (stopRequested) {
                    // Cancelled on purpose (e.g. user said "وقف") — not a
                    // failure, and must NOT trigger the system-TTS fallback.
                    main.post { onDone() }
                    return@Thread
                }
                stateMachine.onSynthesisFailed()
                JarvisLog.e(
                    TAG,
                    "Moonshine TTS synthesis/playback failed — caller falls back to system TTS",
                    t
                )
                cleanupTrack()
                abandonFocus()
                main.post { onError() }
            } finally {
                synthesisActive = false
                if (closeRequested) freeHandle()
            }
        }, "jarvis-tts").start()
        return true
    }

    /** Cancels an in-flight utterance, if any. Safe to call when idle. */
    fun stop() {
        stopRequested = true
        val h = handle
        if (h >= 0) {
            try {
                JNI.moonshineTtsCancel(h)
            } catch (e: Exception) {
                JarvisLog.w(TAG, "moonshineTtsCancel failed", e)
            }
        }
        // Unblocks a thread stuck in AudioTrack.write(); release is left to
        // the playback thread's finally block to avoid a double-release race.
        try {
            currentTrack?.stop()
        } catch (e: Exception) {
            JarvisLog.w(TAG, "error stopping AudioTrack on TTS stop", e)
        }
    }

    /**
     * Frees the native synthesizer. If a synthesis is running, the free is
     * deferred to that worker thread's finally block — the handle is never
     * freed underneath a live native call. After [close], [prepare] may be
     * called again to re-initialise.
     */
    fun close() {
        closeRequested = true
        stop()
        if (!synthesisActive) freeHandle()
    }

    private fun freeHandle() {
        val h = handle
        handle = -1
        if (h >= 0) {
            try {
                JNI.moonshineFreeTtsSynthesizer(h)
            } catch (e: Exception) {
                JarvisLog.w(TAG, "moonshineFreeTtsSynthesizer failed", e)
            }
        }
        stateMachine.onClosed()
    }

    /** Plays 16-bit PCM through AudioTrack; false on failure or cancellation. */
    private fun playPcm16(pcm: ShortArray, sampleRateHz: Int): Boolean {
        val minBuf = AudioTrack.getMinBufferSize(
            sampleRateHz, AudioFormat.CHANNEL_OUT_MONO, AudioFormat.ENCODING_PCM_16BIT
        )
        if (minBuf <= 0) {
            JarvisLog.w(TAG, "unsupported TTS sample rate: $sampleRateHz Hz")
            return false
        }
        // Defect 23: request focus before playing, same as LiveSession's player.
        val focusGranted = try {
            audioFocus.request()
        } catch (e: Exception) {
            JarvisLog.w(TAG, "audio focus request failed", e)
            false
        }
        if (!focusGranted) {
            JarvisLog.w(TAG, "audio focus request denied, playing anyway")
        }
        val track = AudioTrack.Builder()
            .setAudioAttributes(
                AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_ASSISTANT)
                    .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                    .build()
            )
            .setAudioFormat(
                AudioFormat.Builder()
                    .setSampleRate(sampleRateHz)
                    .setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
                    .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                    .build()
            )
            .setBufferSizeInBytes(maxOf(minBuf, 16_384))
            .setTransferMode(AudioTrack.MODE_STREAM)
            .build()
        currentTrack = track
        return try {
            track.play()
            var offset = 0
            while (offset < pcm.size && !stopRequested) {
                val written = track.write(pcm, offset, pcm.size - offset)
                if (written <= 0) break
                offset += written
            }
            val playedFully = offset >= pcm.size
            try {
                track.stop()
            } catch (e: Exception) {
                JarvisLog.w(TAG, "error stopping AudioTrack after playback", e)
            }
            playedFully
        } catch (e: Exception) {
            JarvisLog.w(TAG, "AudioTrack playback failed", e)
            false
        } finally {
            try {
                track.release()
            } catch (e: Exception) {
                JarvisLog.w(TAG, "error releasing AudioTrack", e)
            }
            if (currentTrack === track) currentTrack = null
            abandonFocus()
        }
    }

    private fun abandonFocus() {
        try {
            audioFocus.abandon()
        } catch (e: Exception) {
            JarvisLog.w(TAG, "audio focus abandon failed", e)
        }
    }

    private fun cleanupTrack() {
        val track = currentTrack
        currentTrack = null
        if (track != null) {
            try {
                track.stop()
            } catch (_: Exception) {
                // Already stopped/released by the playback thread — ignore.
            }
            try {
                track.release()
            } catch (_: Exception) {
                // Already released — ignore.
            }
        }
    }

    /** Recursively lists files under an asset dir, as paths relative to it. */
    private fun listAssetsRecursive(dir: String): List<String> {
        val out = ArrayList<String>()
        // The Elvis narrows the try-expression to non-null, but a `val`
        // declared as `Array<String>?` is NOT smart-cast at later use
        // sites — declare it non-null so the for-loop below compiles.
        val names: Array<String> = try {
            ctx.assets.list(dir)
        } catch (e: IOException) {
            JarvisLog.w(TAG, "could not list $dir assets", e)
            null
        } ?: return out
        for (name in names) {
            val path = "$dir/$name"
            val children: Array<String>? = try {
                ctx.assets.list(path)
            } catch (_: IOException) {
                null
            }
            // assets.list() returns an empty array for a file, children for a dir.
            if (children.isNullOrEmpty()) {
                out.add(path.removePrefix("$MODEL_ASSET_DIR/"))
            } else {
                out.addAll(listAssetsRecursive(path))
            }
        }
        return out
    }

    /**
     * Copies the TTS model assets to internal storage (atomic `.part` +
     * rename), mirroring `OfflineStt.prepareAssets` — the native loader
     * takes a filesystem path, not an asset path. Only missing/empty files
     * are copied, so a second session start is cheap.
     */
    @Throws(IOException::class)
    private fun prepareAssets(files: List<String>): File {
        val dir = File(ctx.filesDir, MODEL_FILES_DIR)
        if (!dir.exists() && !dir.mkdirs()) throw IOException("model directory")
        for (name in files) {
            val target = File(dir, name)
            if (!target.isFile || target.length() <= 0) {
                target.parentFile?.mkdirs()
                val part = File(dir, "$name.part")
                part.parentFile?.mkdirs()
                ctx.assets.open("$MODEL_ASSET_DIR/$name").use { input ->
                    FileOutputStream(part).use { out ->
                        val buf = ByteArray(65536)
                        while (true) {
                            val n = input.read(buf)
                            if (n == -1) break
                            out.write(buf, 0, n)
                        }
                        out.fd.sync()
                    }
                }
                if (!part.renameTo(target)) throw IOException("model install failed: $name")
            }
        }
        return dir
    }
}

/** Which engine speaks offline replies right now. */
enum class TtsEngine {
    /** Moonshine TTS voice (only when a TTS model is bundled and loaded). */
    MOONSHINE,

    /** Android system TextToSpeech — the fallback, and the current reality. */
    SYSTEM
}

/**
 * PURE (no Android imports): readiness of the Moonshine TTS model.
 *
 * Unlike the STT side ([com.jarvisvoice.app.offline.OfflineReadiness]),
 * there is NO hard-coded required-file list here — the TTS bundle's file
 * set varies by language/voice and is reported by the native library
 * itself at init time. Presence is therefore "the asset dir lists at
 * least one file"; the native dependency query is the real gate.
 */
object TtsModelReadiness {

    sealed interface Result {
        data class Ready(val files: List<String>) : Result
        data object Missing : Result
    }

    fun check(assetNames: List<String>?): Result {
        val names = assetNames?.filter { it.isNotBlank() }?.sorted() ?: emptyList()
        return if (names.isEmpty()) Result.Missing else Result.Ready(names)
    }
}

/**
 * PURE (no Android imports): splits a reply into synthesis chunks.
 *
 * Sentences are split at `.` / `!` / `؟` / newline, packed greedily up to
 * [maxChars] per chunk; a single over-long sentence is hard-split at word
 * boundaries (comma preferred, then space, then mid-word as a last
 * resort). Blank input yields no chunks; over-long input is truncated to
 * [JarvisTts.MAX_TEXT_CHARS] first, then capped at [maxChunks] chunks.
 * Chunk order is the text order — the player must play them in list order.
 */
object TtsTextChunker {

    private val SENTENCE_BOUNDARY = Regex("(?<=[.!؟\n])\\s+")

    fun split(
        text: String,
        maxChars: Int = JarvisTts.MAX_CHUNK_CHARS,
        maxChunks: Int = JarvisTts.MAX_CHUNKS
    ): List<String> {
        val clean = text.trim()
        if (clean.isEmpty()) return emptyList()
        val bounded = if (clean.length > JarvisTts.MAX_TEXT_CHARS) {
            clean.substring(0, JarvisTts.MAX_TEXT_CHARS)
        } else {
            clean
        }
        val sentences = SENTENCE_BOUNDARY.split(bounded)
            .map { it.trim() }
            .filter { it.isNotEmpty() }
        val chunks = ArrayList<String>()
        val current = StringBuilder()
        fun flush() {
            if (current.isNotBlank()) {
                chunks.add(current.toString().trim())
                current.setLength(0)
            }
        }
        for (sentence in sentences) {
            if (sentence.length > maxChars) {
                flush()
                var rest = sentence
                while (rest.length > maxChars) {
                    // Prefer a comma, then a space, both in the back half
                    // (a cut too early wastes the chunk); else hard-cut.
                    val comma = rest.lastIndexOf("، ", maxChars)
                    val space = rest.lastIndexOf(' ', maxChars)
                    val cut = when {
                        comma > maxChars / 2 -> comma + 1
                        space > maxChars / 2 -> space
                        else -> maxChars
                    }
                    chunks.add(rest.substring(0, cut).trim())
                    rest = rest.substring(cut).trim()
                }
                if (rest.isNotEmpty()) current.append(rest)
            } else if (current.isEmpty()) {
                current.append(sentence)
            } else if (current.length + 1 + sentence.length <= maxChars) {
                current.append(' ').append(sentence)
            } else {
                flush()
                current.append(sentence)
            }
        }
        flush()
        return chunks.take(maxChunks)
    }
}

/** One synthesized chunk: float PCM at [sampleRateHz]. Plain class on purpose. */
class PcmChunk(val sampleRateHz: Int, val samples: FloatArray)

/**
 * PURE (no Android imports): assembles synthesized PCM chunks, in order,
 * into one buffer, and converts float PCM to 16-bit PCM for [AudioTrack].
 */
object PcmChunkAssembler {

    /**
     * Concatenates [chunks] in list order. Returns null when the list is
     * empty, all chunks are empty, any sample rate is invalid, or the
     * chunks disagree on sample rate — the caller treats null as a
     * synthesis failure and falls back to system TTS.
     */
    fun assemble(chunks: List<PcmChunk>): FloatArray? {
        if (chunks.isEmpty()) return null
        val rate = chunks.first().sampleRateHz
        if (rate <= 0) return null
        if (chunks.any { it.sampleRateHz != rate }) return null
        val total = chunks.sumOf { it.samples.size }
        if (total == 0) return null
        val out = FloatArray(total)
        var pos = 0
        for (chunk in chunks) {
            chunk.samples.copyInto(out, pos)
            pos += chunk.samples.size
        }
        return out
    }

    /** Float PCM in [-1, 1] → 16-bit PCM; out-of-range samples are clamped, never wrapped. */
    fun toPcm16(samples: FloatArray): ShortArray =
        ShortArray(samples.size) { i ->
            (samples[i] * 32767f).toInt().coerceIn(-32768, 32767).toShort()
        }
}

/**
 * PURE (no Android imports): the Moonshine TTS engine state machine.
 *
 * Starts in [State.UNINITIALIZED] (system TTS). Only a successful init
 * moves it to [State.MOONSHINE_READY]; any failure — missing model, failed
 * load, failed synthesis — moves it back to [State.SYSTEM_FALLBACK], so a
 * broken synthesizer is never retried on every utterance. [prepare] may
 * run again from [State.SYSTEM_FALLBACK] (e.g. after a model is added);
 * [close] resets a ready engine to [State.UNINITIALIZED].
 */
class JarvisTtsStateMachine {

    enum class State {
        UNINITIALIZED,
        INITIALIZING,
        MOONSHINE_READY,
        SYSTEM_FALLBACK
    }

    var state: State = State.UNINITIALIZED
        private set

    val isMoonshineAvailable: Boolean get() = state == State.MOONSHINE_READY

    val engine: TtsEngine
        get() = if (isMoonshineAvailable) TtsEngine.MOONSHINE else TtsEngine.SYSTEM

    fun onPrepareStarted() {
        if (state == State.UNINITIALIZED || state == State.SYSTEM_FALLBACK) {
            state = State.INITIALIZING
        }
    }

    fun onModelMissing() {
        state = State.SYSTEM_FALLBACK
    }

    fun onInitSucceeded() {
        if (state == State.INITIALIZING) state = State.MOONSHINE_READY
    }

    fun onInitFailed() {
        state = State.SYSTEM_FALLBACK
    }

    fun onSynthesisFailed() {
        state = State.SYSTEM_FALLBACK
    }

    fun onClosed() {
        if (state == State.MOONSHINE_READY || state == State.INITIALIZING) {
            state = State.UNINITIALIZED
        }
    }
}
