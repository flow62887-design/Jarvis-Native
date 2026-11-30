package com.jarvisvoice.app.offline

import android.app.Activity
import android.content.Context
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import android.view.WindowManager
import com.jarvisvoice.app.device.AliasStore
import com.jarvisvoice.app.device.AppResolver
import com.jarvisvoice.app.device.DeviceActions
import com.jarvisvoice.app.memory.MemoryRepository
import com.jarvisvoice.app.memory.SessionKind
import com.jarvisvoice.app.util.AudioFocusHelper
import com.jarvisvoice.app.util.JarvisLog
import com.jarvisvoice.app.voice.JarvisTts
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import org.json.JSONObject
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Offline voice session: wake-free continuous listening via [OfflineStt]
 * (Moonshine), command routing via [CommandRouter], replies via system TTS.
 *
 * Kotlin port of `OfflineSession.java` (4.21.7), with these fixes:
 * - Defect 15: the entire dead `SpeechRecognizer` path is DELETED
 *   (`listen()`, `errorName()`, `LOCALE_CHAIN`, the `sr` field) — the Moonshine
 *   branch is always taken, so the fallback could never run.
 * - Defect 21: `command_log.txt` is rotated by [LogRotator] — only the newest
 *   [LogRotator.MAX_LINES] lines are kept, on every append.
 * - Defect 23: [AudioFocusHelper] is requested before TTS speaks and abandoned
 *   when the utterance finishes, errors, or times out, so Jarvis no longer
 *   talks over music.
 * - Defect 7 (memory): ALL `memory.txt` read/append code is gone. Turns are
 *   stored via [MemoryRepository] with [SessionKind.OFFLINE] only, and
 *   [recentContext] exposes the structured context for prompts.
 *
 * The wake-word loop, TTS setup, and command execution are otherwise unchanged.
 */
class OfflineSession(
    context: Context,
    private val cb: Callback,
    private val memoryRepository: MemoryRepository? = null
) {
    interface Callback {
        fun onDebug(message: String)
        fun onError(message: String)
        fun onModelText(text: String)
        fun onStatus(message: String)
        fun onStopped()
        fun onTurn()
        fun onUserText(text: String)
    }

    companion object {
        private const val TAG = "OfflineSession"
        private const val TTS_INIT_TIMEOUT_MS = 10_000L
        private const val SPEAK_TIMEOUT_MS = 20_000L
        private const val CONFIRM_WINDOW_MS = 20_000L
        private const val APPS_CACHE_MS = 300_000L
        private const val COMMAND_LOG_FILE = "command_log.txt"
    }

    private val ctx: Context = context.applicationContext
    private val main = Handler(Looper.getMainLooper())
    private val audioFocus = AudioFocusHelper(ctx)
    private val memoryScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    @Volatile private var active = false
    @Volatile private var busy = false
    @Volatile private var speaking = false
    @Volatile private var pendingFirst: String? = null
    @Volatile private var pendingUtterance: String? = null
    private var pendingRouterAction: CommandRouter.Result? = null
    private var confirmationAt = 0L
    private var heardAt = 0L
    private var speechGeneration = 0L
    private var tts: TextToSpeech? = null
    private var ttsInitialized = false
    @Volatile private var ttsReady = false
    // Defect 24: the distinct Moonshine Jarvis voice (offline). Unavailable
    // until a TTS model bundle is added — speak() then uses system TTS.
    private val jarvisTts = JarvisTts(ctx)
    private var stt: OfflineStt? = null
    private var wakeLock: PowerManager.WakeLock? = null
    private var worker: Thread? = null
    private var cachedApps: List<AppResolver.AppEntry>? = null
    private var appsLoadedAt = 0L
    private var audioFocusHeld = false

    private fun since(): String =
        String.format(Locale.US, "%.1f", (System.currentTimeMillis() - heardAt) / 1000.0)

    fun sayText(text: String) {
        pendingFirst = text
    }

    fun start() {
        try {
            val powerManager = ctx.getSystemService(Context.POWER_SERVICE) as? PowerManager
            if (powerManager != null && wakeLock == null) {
                wakeLock = powerManager.newWakeLock(
                    PowerManager.PARTIAL_WAKE_LOCK, "jarvis:offline"
                ).also { it.acquire(3_600_000L) }
            }
            (ctx as? Activity)?.window?.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        } catch (e: Exception) {
            JarvisLog.w(TAG, "could not acquire wake lock / keep-screen-on flag", e)
        }
        active = true
        worker = Thread({ run() }, "offline-session").also { it.start() }
    }

    fun stop() {
        try {
            wakeLock?.takeIf { it.isHeld }?.release()
        } catch (e: Exception) {
            JarvisLog.w(TAG, "error releasing wake lock", e)
        }
        wakeLock = null
        try {
            (ctx as? Activity)?.window?.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        } catch (e: Exception) {
            JarvisLog.w(TAG, "could not clear keep-screen-on flag", e)
        }
        active = false
        abandonAudioFocus()
        // Defect 24: stop any Moonshine utterance, then free its synthesizer
        // (close() defers the native free until a running synthesis ends).
        jarvisTts.stop()
        Thread({ jarvisTts.close() }, "jarvis-tts-close").start()
        val toClose = stt
        stt = null
        if (toClose != null) Thread({ toClose.close() }, "vosk-close").start()
        main.removeCallbacksAndMessages(null)
        pendingRouterAction = null
        memoryScope.cancel()
        main.post {
            tts?.let { t ->
                try {
                    t.stop()
                } catch (e: Exception) {
                    JarvisLog.w(TAG, "error stopping TTS on session stop", e)
                }
                try {
                    t.shutdown()
                } catch (e: Exception) {
                    JarvisLog.w(TAG, "error shutting down TTS on session stop", e)
                }
            }
            tts = null
        }
    }

    private fun run() {
        main.post { initTts() }
    }

    private fun initTts() {
        if (!active) return
        cb.onStatus("بيجهّز النطق...")
        main.postDelayed({
            if (active && !ttsInitialized) {
                cb.onError("النطق مردش، حاول تشغيل الاستماع تاني")
                stop()
                cb.onStopped()
            }
        }, TTS_INIT_TIMEOUT_MS)
        tts = TextToSpeech(ctx) { status -> onTtsInit(status) }
        // Defect 24: prepare the Moonshine TTS voice in parallel, off the
        // main thread (model load + JNI). If no TTS model is bundled yet,
        // prepare() just logs and the engine stays on system TTS.
        Thread({ jarvisTts.prepare() }, "jarvis-tts-init").start()
    }

    private fun onTtsInit(status: Int) {
        ttsInitialized = true
        if (!active || tts == null) return
        if (status == TextToSpeech.SUCCESS) {
            val language = tts!!.setLanguage(Locale("ar"))
            ttsReady = language != TextToSpeech.LANG_MISSING_DATA &&
                language != TextToSpeech.LANG_NOT_SUPPORTED
            if (ttsReady) {
                val bundle = Bundle().apply { putFloat(TextToSpeech.Engine.KEY_PARAM_VOLUME, 0.0f) }
                tts!!.speak(" ", TextToSpeech.QUEUE_FLUSH, bundle, "warmup")
            } else {
                cb.onError("صوت العربي مش موجود في نطق الجهاز — نزّله من إعدادات النطق (TTS)")
            }
        } else {
            cb.onError("خدمة النطق مش شغالة على الجهاز")
        }
        tts?.setOnUtteranceProgressListener(object : UtteranceProgressListener() {
            override fun onStart(utteranceId: String?) {
                speaking = true
            }

            override fun onDone(utteranceId: String?) {
                speaking = false
                abandonAudioFocus()
                listenDelayed(250L)
            }

            @Deprecated("Deprecated in Java")
            override fun onError(utteranceId: String?) {
                onDone(utteranceId)
            }

            override fun onError(utteranceId: String?, errorCode: Int) {
                JarvisLog.w(TAG, "TTS utterance error for $utteranceId: code $errorCode", null)
                onDone(utteranceId)
            }
        })
        if (active) startStt()
    }

    private fun startStt() {
        if (!active) return
        // Defect 5: real readiness check up front — a missing model now fails
        // here with the file names instead of a late JNI error.
        when (val readiness = OfflineStt.checkReadiness(ctx)) {
            is OfflineReadiness.ReadinessResult.Ready -> Unit
            is OfflineReadiness.ReadinessResult.Missing -> {
                cb.onError(
                    "موديل تعرف الكلام العربي ناقص: " +
                        readiness.files.joinToString("، ") +
                        " — أعد تثبيت التطبيق"
                )
                cb.onStopped()
                return
            }
        }
        val langLabel = OfflineStt.langLabelAr(OfflineStt.getLang(ctx))
        cb.onStatus("بيجهّز تعرف الكلام الأوفلاين (Moonshine · $langLabel)...")
        Thread({
            try {
                val offlineStt = OfflineStt()
                offlineStt.init(ctx)
                stt = offlineStt
                main.post { onSttReady(offlineStt, langLabel) }
            } catch (e: Exception) {
                JarvisLog.e(TAG, "failed to load offline STT model", e)
                main.post {
                    cb.onError("فشل تحميل موديل السمع: ${e.message}")
                    cb.onStopped()
                }
            }
        }, "vosk-init").start()
    }

    private fun onSttReady(offlineStt: OfflineStt, langLabel: String) {
        if (!active) {
            Thread({ offlineStt.close() }, "cancel-init").start()
            return
        }
        offlineStt.start(object : OfflineStt.Listener {
            override fun onText(text: String) {
                if (active && !speaking) {
                    if (!busy) {
                        process(text)
                    } else if (text.trim().length > 1) {
                        pendingUtterance = text
                        cb.onDebug("لسه برد — خزّنت كلامك: «$text»")
                    }
                }
            }

            override fun onPartial(text: String) {
                if (!active || busy) return
                val shown = if (text.length > 50) "…" + text.substring(text.length - 50) else text
                cb.onDebug("بيسمع: $shown")
            }

            override fun onStatus(message: String) {
                cb.onStatus(message)
            }

            override fun onError(message: String) {
                cb.onError(message)
                stop()
                cb.onStopped()
            }
        })
        val first = pendingFirst
        pendingFirst = null
        if (first != null && first.length > 1) {
            process(first)
        } else {
            cb.onStatus("سامعك، اتكلم (Moonshine أوفلاين · $langLabel)")
        }
    }

    private fun listenDelayed(delayMs: Long) {
        main.postDelayed({
            if (active && !speaking) {
                busy = false
                val pending = pendingUtterance
                pendingUtterance = null
                val lang = stt?.getLang() ?: OfflineStt.getLang(ctx)
                cb.onStatus("سامعك، اتكلم (Moonshine أوفلاين · ${OfflineStt.langLabelAr(lang)})")
                stt?.pause(false)
                if (pending != null) process(pending)
            }
        }, delayMs)
    }

    private fun installedApps(): List<AppResolver.AppEntry> {
        if (cachedApps == null || System.currentTimeMillis() - appsLoadedAt > APPS_CACHE_MS) {
            cachedApps = try {
                AppResolver.parseSummary(DeviceActions.installedAppsSummary(ctx))
            } catch (e: Exception) {
                JarvisLog.w(TAG, "could not load installed-apps summary", e)
                emptyList()
            }
            appsLoadedAt = System.currentTimeMillis()
        }
        return cachedApps ?: emptyList()
    }

    /** Defect 7: turns go to structured Room memory (OFFLINE only), never `memory.txt`. */
    private fun rememberTurn(role: String, text: String) {
        val repo = memoryRepository ?: return
        if (text.isBlank()) return
        memoryScope.launch {
            try {
                repo.appendTurn(SessionKind.OFFLINE, role, text)
            } catch (e: Exception) {
                JarvisLog.w(TAG, "could not store offline turn in memory", e)
            }
        }
    }

    /** Structured offline context for prompts (Room, OFFLINE only). Empty when no repository. */
    suspend fun recentContext(maxChars: Int = 4000): String {
        val repo = memoryRepository ?: return ""
        return try {
            repo.buildContextForPrompt(SessionKind.OFFLINE, maxChars)
        } catch (e: Exception) {
            JarvisLog.w(TAG, "could not build offline memory context", e)
            ""
        }
    }

    private fun speakDirect(text: String) {
        cb.onModelText(text)
        cb.onTurn()
        rememberTurn("جارفيس", text)
        speak(text)
    }

    private fun logCommand(heard: String, tool: String, args: String?, note: String) {
        try {
            val time = SimpleDateFormat("HH:mm:ss", Locale.US).format(Date())
            val line = "$time | سمع: «$heard» | $tool" +
                (if (args.isNullOrEmpty()) "" else " | $args") + " | $note"
            val file = File(ctx.filesDir, COMMAND_LOG_FILE)
            val existing = if (file.exists()) file.readLines() else emptyList()
            // Defect 21: rotate on every append — keep only the newest MAX_LINES.
            val rotated = LogRotator.rotate(existing + line)
            file.writeText(rotated.joinToString("\n") + "\n")
        } catch (e: Exception) {
            JarvisLog.w(TAG, "could not append to $COMMAND_LOG_FILE", e)
        }
    }

    private fun process(text: String) {
        var utterance = text
        if (!active || utterance.trim().isEmpty()) return
        busy = true
        heardAt = System.currentTimeMillis()
        cb.onUserText(utterance)
        cb.onDebug("سمعت: «$utterance»")
        rememberTurn("بوب", utterance)
        if (CommandRouter.isStop(utterance)) {
            pendingRouterAction = null
            try {
                tts?.stop()
            } catch (e: Exception) {
                JarvisLog.w(TAG, "error stopping TTS on stop command", e)
            }
            jarvisTts.stop()
            speaking = false
            abandonAudioFocus()
            logCommand(utterance, "stop", null, "وقف الكلام/الأمر المعلق")
            speakDirect("تمام، وقفت.")
            return
        }
        val pending = pendingRouterAction
        if (pending != null) {
            pendingRouterAction = null
            if (CommandRouter.isYes(utterance) &&
                System.currentTimeMillis() - confirmationAt < CONFIRM_WINDOW_MS
            ) {
                logCommand(
                    pending.confirmQuestion ?: "", pending.tool ?: "",
                    pending.args.toString(), "تم التأكيد: «$utterance»"
                )
                val result = DeviceActions.execute(ctx, pending.tool ?: "", pending.args)
                rememberTurn("جارفيس", "أداة فورية: ${pending.tool} → ${result.take(300)}")
                speakDirect(result)
                return
            }
            if (CommandRouter.isNo(utterance) || CommandRouter.isYes(utterance)) {
                speakDirect("تمام، ملغي. لو عايز تنفذ اطلب الأمر تاني.")
                return
            } else {
                process(utterance)
                return
            }
        }
        val aliasStore = AliasStore.load(File(ctx.filesDir, "aliases.json"))
        val alias = aliasStore.lookup(CommandRouter.norm(utterance))
        if (alias != null) {
            if (alias.pkg != null) {
                // Defect 25: opening an app needs no confirmation — execute at once.
                val result = CommandRouter.Result().apply {
                    tool = "open_app"
                    args = JSONObject().apply {
                        put("app_name", alias.label ?: alias.pkg)
                        put("package_name", alias.pkg)
                    }
                }
                logCommand(utterance, result.tool ?: "", result.args.toString(), "اسم متعلم")
                cb.onStatus("بينفّذ فوراً...")
                val outcome = DeviceActions.execute(ctx, result.tool ?: "", result.args)
                rememberTurn("جارفيس", "أداة فورية: ${result.tool} → ${outcome.take(300)}")
                speakDirect(outcome)
                return
            }
            if (alias.replacement != null) {
                val replacement = alias.replacement
                logCommand(utterance, "alias", replacement, "استبدال بعبارة متعلمة")
                utterance = replacement
            }
        }
        val match = CommandRouter.match(utterance)
        if (match == null) {
            logCommand(utterance, "unknown", null, "مش مفهوم")
            speakDirect("مش فاهم")
            return
        }
        cb.onStatus("بينفّذ فوراً...")
        cb.onDebug("راوتر محلي: ${match.tool} (فوري، +${since()} ث)")
        if ("reply" == match.tool) {
            logCommand(utterance, "reply", null, "تحية")
            speakDirect(match.args.optString("text", "أهلاً!"))
            return
        }
        if ("open_app" == match.tool && !match.args.has("package_name")) {
            val appName = match.args.optString("app_name")
            val resolution = AppResolver.resolve(appName, installedApps(), aliasStore.all())
            // `Resolution.app` is a var, so it cannot be smart-cast after a
            // null check — copy it to a local val once and use that.
            val app = resolution.app
            if (resolution.ambiguous && app != null) {
                val sb = StringBuilder(app.label)
                for (alt in resolution.alternatives) sb.append(" ولا ").append(alt.label)
                logCommand(utterance, "open_app", appName, "مبهَم: $sb")
                speakDirect("مش متأكد قصدك أنهي: $sb؟ قول: افتح والاسم.")
                return
            }
            if (app != null) {
                try {
                    match.args.put("package_name", app.pkg)
                    match.args.put("app_name", app.label)
                } catch (e: Exception) {
                    JarvisLog.w(TAG, "could not attach resolved app to open_app args", e)
                }
            }
        }
        if (!match.needsConfirm) {
            logCommand(utterance, match.tool ?: "", match.args.toString(), "تنفيذ فوري")
            var outcome = DeviceActions.execute(ctx, match.tool ?: "", match.args)
            if ("read_screen" == match.tool && outcome.length > 300) {
                outcome = outcome.substring(0, 300) + "..."
            }
            rememberTurn("جارفيس", "أداة فورية: ${match.tool} → ${outcome.take(300)}")
            speakDirect(outcome)
            return
        }
        pendingRouterAction = match
        confirmationAt = System.currentTimeMillis()
        speakDirect(match.confirmQuestion ?: "موافق؟")
    }

    /** Defect 23: request audio focus before speaking; abandon when done / on error. */
    private fun requestAudioFocus() {
        try {
            audioFocusHeld = audioFocus.request()
            if (!audioFocusHeld) {
                JarvisLog.w(TAG, "audio focus request denied, speaking anyway", null)
            }
        } catch (e: Exception) {
            JarvisLog.w(TAG, "audio focus request failed", e)
        }
    }

    private fun abandonAudioFocus() {
        if (!audioFocusHeld) return
        audioFocusHeld = false
        try {
            audioFocus.abandon()
        } catch (e: Exception) {
            JarvisLog.w(TAG, "audio focus abandon failed", e)
        }
    }

    /**
     * Speaks a reply. Defect 24: the distinct Moonshine Jarvis voice is
     * preferred when its model is loaded ([JarvisTts] owns AudioFocus for
     * its own playback); otherwise — no TTS model bundled yet, init
     * failed, or a synthesis failed — the reply falls back to the system
     * TTS in [speakSystem]. The reply is never lost to a voice failure:
     * only when BOTH engines are unavailable does it show as text only.
     * Public behaviour is unchanged: same signature, same callbacks, same
     * listen-resume flow.
     */
    private fun speak(text: String) {
        if (!active) {
            listenDelayed(1200L)
            return
        }
        stt?.pause(true)
        val generation = ++speechGeneration
        cb.onDebug("بيتكلم الرد (${text.length} حرف، +${since()} ث من السماع)...")
        if (jarvisTts.speak(
                text,
                onDone = {
                    if (active && generation == speechGeneration) {
                        speaking = false
                        listenDelayed(250L)
                    }
                },
                onError = {
                    if (active && generation == speechGeneration) {
                        speaking = false
                        cb.onDebug("صوت Moonshine فشل — برجع لنطق الجهاز")
                        speakSystem(text, generation)
                    }
                }
            )
        ) {
            speaking = true
            postSpeakWatchdog(generation)
            return
        }
        speakSystem(text, generation)
    }

    /** The pre-24 system-TTS path, unchanged apart from being extracted. */
    private fun speakSystem(text: String, generation: Long) {
        if (!ttsReady || tts == null) {
            if (active && !ttsReady) {
                cb.onError("الرد اتكتب بس النطق مش جاهز — نزّل أو فعّل صوت العربي من إعدادات نطق الجهاز (TTS)")
                cb.onDebug("TTS مش جاهز: الرد ظهر مكتوب من غير صوت")
            }
            listenDelayed(1200L)
            return
        }
        requestAudioFocus()
        speaking = true
        if (tts!!.speak(text, TextToSpeech.QUEUE_FLUSH, null, "jarvis-reply") == TextToSpeech.ERROR) {
            speaking = false
            abandonAudioFocus()
            listenDelayed(300L)
            return
        }
        postSpeakWatchdog(generation)
    }

    /** Shared stuck-utterance watchdog for both engines (was inline in speak). */
    private fun postSpeakWatchdog(generation: Long) {
        main.postDelayed({
            if (active && speaking && generation == speechGeneration) {
                try {
                    tts?.stop()
                } catch (e: Exception) {
                    JarvisLog.w(TAG, "error stopping stuck TTS utterance", e)
                }
                jarvisTts.stop()
                speaking = false
                abandonAudioFocus()
                listenDelayed(250L)
            }
        }, SPEAK_TIMEOUT_MS)
    }
}

/**
 * Defect 21 fix — rotation for `command_log.txt`.
 *
 * PURE (no Android imports): keeps only the newest [MAX_LINES] lines.
 * [OfflineSession.logCommand] applies it on every append, so the log can no
 * longer grow without bound.
 */
object LogRotator {
    const val MAX_LINES: Int = 1000

    fun rotate(lines: List<String>, maxLines: Int = MAX_LINES): List<String> {
        if (lines.size <= maxLines) return lines
        return lines.subList(lines.size - maxLines, lines.size)
    }
}
