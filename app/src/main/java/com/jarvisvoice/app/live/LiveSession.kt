package com.jarvisvoice.app.live

import android.content.Context
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.AudioTrack
import android.media.MediaRecorder
import android.media.audiofx.AcousticEchoCanceler
import android.media.audiofx.NoiseSuppressor
import android.util.Base64
import com.jarvisvoice.app.device.DeviceActions
import com.jarvisvoice.app.memory.MemoryRepository
import com.jarvisvoice.app.memory.SessionKind
import com.jarvisvoice.app.security.SecureKeyStore
import com.jarvisvoice.app.util.AudioFocusHelper
import com.jarvisvoice.app.util.JarvisLog
import com.jarvisvoice.app.voice.SpeakerLock
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.net.HttpURLConnection
import java.net.URL
import java.text.SimpleDateFormat
import java.util.Arrays
import java.util.Date
import java.util.Locale
import java.util.TimeZone
import java.util.concurrent.CountDownLatch
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.json.JSONObject

/**
 * Live voice session with the Gemini Live API over WebSocket
 * (`BidiGenerateContent`). Port of 4.21.7 `LiveSession.java`.
 *
 * Fixes applied in this port (see `JARVIS-GAPS.md`):
 * - **Defect 8 (security):** the system prompt is built by
 *   [SystemPromptBuilder], whose [SystemPromptBuilder.SAFETY_BLOCK] is ALWAYS
 *   prepended — a custom persona can never replace the safety rules again.
 * - **Defect 9 (security):** the Gemini key comes ONLY from
 *   [SecureKeyStore.getApiKey] (encrypted storage). The connection strategy
 *   that put the key in the URL (`WS_URL + apiKey`) is DELETED entirely —
 *   only the temp-token and header strategies remain, so the key never
 *   appears in a URL (and is never logged). The constructor no longer takes
 *   an API key at all.
 * - **Defect 19:** `usageMetadata` from the server is parsed into
 *   [UsageTracker]/[UsageStats] (warn at 80% of the session cap, stop the
 *   session at the cap with an Arabic message). The full installed-app list
 *   is NO LONGER sent in the system prompt — only the app count, one line.
 * - **Defect 7 (memory):** ALL `memory.txt` read/append code
 *   (`appendMemory`/`readMemory`) is deleted. Turns are stored via
 *   [MemoryRepository] with [SessionKind.LIVE] only, and the prompt context
 *   comes from [MemoryRepository.buildContextForPrompt].
 * - **Defect 12:** the silent-hang fix lives in [WsClient] (30 s read
 *   timeout + 20 s heartbeat ping + `onConnectionLost`); this session
 *   treats a lost connection like any other drop and reconnects with
 *   backoff in [runSession].
 * - **Defect 14:** no empty catch blocks — every failure is logged via
 *   [JarvisLog] with context.
 * - **Defect 15:** the dead `jsonQuote()` method is deleted.
 * - **Defect 23:** [AudioFocusHelper] is requested in [startPlayer] and
 *   abandoned in [stopPlayer], so Jarvis no longer talks over music.
 * - **Defect 13 (Phase 3):** every sensitive tool call is gated per action
 *   by [com.jarvisvoice.app.voice.SpeakerLock.SpeakerGate]
 *   ([handleToolCall] scores the just-recorded mic audio from a 2 s ring
 *   buffer before executing; a refusal is returned to the model as the
 *   tool result instead of executing). Non-sensitive tools may use the
 *   ≤5 s same-turn session only. The entry gate (VoiceService) is unchanged.
 *
 * The Gemini Live models, the `BidiGenerateContent` flow, the tool-call
 * handling, and the audio player are otherwise unchanged from 4.21.7.
 *
 * Wiring note: [memoryRepository] is nullable like in `OfflineSession` — when
 * it is null (Room not wired yet) turns are simply not stored and the prompt
 * context is empty, with a warning logged. [DeviceActions] executes tool calls
 * (`device/DeviceActions.kt`); [AudioFocusHelper] is the shared helper from
 * `util/` (created by the infra worker).
 */
class LiveSession(
    context: Context,
    voice: String,
    private val callback: Callback,
    private val memoryRepository: MemoryRepository? = null,
    private val secureKeyStore: SecureKeyStore = SecureKeyStore(context.applicationContext),
    private val usageTracker: UsageTracker = UsageTracker(),
    private val audioFocusHelper: AudioFocusHelper = AudioFocusHelper(context.applicationContext),
    private val deviceActions: DeviceActions = DeviceActions(context.applicationContext),
    /**
     * Per-action speaker gate (defect 13, Phase 3). `null` (default) uses
     * the real [SpeakerLock.DefaultSpeakerGate]; pass a fake in tests to
     * control Allow/Deny without a microphone or a voiceprint.
     */
    private val speakerGate: SpeakerLock.SpeakerGate? = null,
) {
    interface Callback {
        fun onError(message: String)
        fun onModelText(text: String)
        fun onStatus(message: String)
        fun onStopped()
        fun onTurn()
        fun onUserText(text: String)
    }

    companion object {
        private const val TAG = "LiveSession"

        const val TOKEN_URL = "https://generativelanguage.googleapis.com/v1beta/auth_tokens"

        /** Temp-token strategy endpoint (strategy 0). */
        const val WS_URL_CONSTRAINED =
            "wss://generativelanguage.googleapis.com/ws/google.ai.generativelanguage.v1beta.GenerativeService.BidiGenerateContentConstrained?access_token="

        /** Header strategy endpoint (strategy 1). No key in the URL. */
        const val WS_URL_NOKEY =
            "wss://generativelanguage.googleapis.com/ws/google.ai.generativelanguage.v1beta.GenerativeService.BidiGenerateContent"

        // NOTE (defect 9): the old WS_URL ("...BidiGenerateContent?key=") and
        // the strategy that appended the API key to the URL are DELETED.
        // The key must never appear in a URL (URLs get logged by proxies and
        // in diagnostics). Only strategies 0 (temp token) and 1 (header) exist.

        val MODELS = arrayOf(
            "models/gemini-3.8-live",
            "models/gemini-3.8-live-extended-thinking",
            "models/gemini-3.1-flash-live-preview",
            "models/gemini-2.5-flash-native-audio-preview-12-2025",
        )

        /** Strategy names shown in status messages (Arabic, as in 4.21.7). */
        private val STRATEGY_NAMES = arrayOf("توكن", "هيدر")

        /**
         * Connection attempts cycle through these (model, strategy) combos.
         * Was 6 combos in 4.21.7; the 6th (strategy 2 = key in URL) is gone
         * with defect 9, leaving 5: the temp-token strategy with all 4 models,
         * then the header strategy with the first model.
         */
        private val COMBO_STRATEGY = intArrayOf(0, 0, 0, 0, 1)
        private val COMBO_MODEL = intArrayOf(0, 1, 2, 3, 0)

        private const val MAX_FAILED_ATTEMPTS = 5
        private const val SETUP_TIMEOUT_MS = 15_000L

        fun readPersona(context: Context): String {
            return try {
                context.getSharedPreferences("jarvis", Context.MODE_PRIVATE)
                    .getString("persona", "") ?: ""
            } catch (e: Exception) {
                JarvisLog.w(TAG, "readPersona failed", e)
                ""
            }
        }

        /** Drops control characters and tool-call junk before storing a turn. */
        fun memorySafe(text: String): String {
            val trimmed = text.replace(Regex("[\\p{Cntrl}]"), " ").trim()
            if (trimmed.contains("functionCalls") || trimmed.contains("toolResponse") ||
                trimmed.contains("{\"") || trimmed.contains("set_alarm") ||
                trimmed.contains("open_app") || trimmed.contains("call_contact") ||
                trimmed.contains("set_timer")
            ) {
                return ""
            }
            return trimmed
        }

        private fun mintToken(apiKey: String): String {
            var connection: HttpURLConnection? = null
            try {
                connection = URL(TOKEN_URL).openConnection() as HttpURLConnection
                connection.requestMethod = "POST"
                connection.setRequestProperty("x-goog-api-key", apiKey)
                connection.setRequestProperty("Content-Type", "application/json")
                connection.connectTimeout = 12_000
                connection.readTimeout = 12_000
                connection.doOutput = true
                val dateFormat = SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss'Z'", Locale.US)
                dateFormat.timeZone = TimeZone.getTimeZone("UTC")
                val expire = dateFormat.format(Date(System.currentTimeMillis() + 1_800_000))
                connection.outputStream.write(
                    JSONObject().put("uses", 0).put("expireTime", expire)
                        .put("newSessionExpireTime", expire).toString()
                        .toByteArray(Charsets.UTF_8),
                )
                val responseCode = connection.responseCode
                val stream: InputStream? = if (responseCode >= 400) {
                    connection.errorStream
                } else {
                    connection.inputStream
                }
                val bodyBytes = ByteArrayOutputStream()
                if (stream != null) {
                    val buf = ByteArray(4096)
                    while (true) {
                        val read = stream.read(buf)
                        if (read <= 0) break
                        bodyBytes.write(buf, 0, read)
                    }
                    try {
                        stream.close()
                    } catch (e: Exception) {
                        JarvisLog.d(TAG, "closing token response stream failed: ${e.message}")
                    }
                }
                val body = String(bodyBytes.toByteArray(), Charsets.UTF_8)
                if (responseCode >= 400) {
                    throw Exception("HTTP $responseCode: ${body.take(120)}")
                }
                val token = JSONObject(body).optString("name", null)
                if (token.isNullOrEmpty()) throw Exception("no token in response")
                return token
            } finally {
                try {
                    connection?.disconnect()
                } catch (e: Exception) {
                    JarvisLog.d(TAG, "disconnecting token connection failed: ${e.message}")
                }
            }
        }
    }

    private val appContext: Context = context.applicationContext
    private val voice: String = voice

    @Volatile private var active = false
    private var aec: AcousticEchoCanceler? = null
    private var attemptsTotal = 0
    @Volatile private var currentCombo = 0
    @Volatile private var currentStrategy = 0
    @Volatile var endedWithFailure = false
    private var failCount = 0
    @Volatile private var framesReceived = 0
    @Volatile private var gotSetup = false
    @Volatile private var micRunning = false
    private var micThread: Thread? = null
    private var ns: NoiseSuppressor? = null
    @Volatile private var pendingText: String? = null
    private var playThread: Thread? = null
    @Volatile private var playerRunning = false
    private var recorder: AudioRecord? = null
    @Volatile private var resumeHandle: String? = null
    private var sessionThread: Thread? = null
    private var track: AudioTrack? = null
    private var ws: WsClient? = null
    @Volatile private var lastReason = "unknown"
    @Volatile private var workingCombo = -1
    @Volatile private var currentModel = MODELS[0]
    private val userBuf = StringBuilder()
    private val modelBuf = StringBuilder()
    private val playQueue = LinkedBlockingQueue<ByteArray>()

    /** Last structured memory context, refreshed before each connect attempt. */
    @Volatile private var cachedMemoryContext: String = ""

    /**
     * Defect 13 (Phase 3): ring buffer of the last ~2 s of mic PCM (float,
     * 16 kHz) so the per-action speaker gate can score the just-recorded
     * audio at the tool-execution point. Written by the mic thread, read by
     * the session thread — guarded by `synchronized(micRing)`.
     */
    private val micRing = FloatArray(32_000)
    private var micRingPos = 0
    private var micRingFill = 0

    /**
     * Defect 13 (Phase 3): id of the current Live turn. It increments on
     * every turn end, so the ≤5 s speaker session never carries over into
     * the next turn. The entry verification belongs to turn `live-0`.
     */
    private var speakerTurnCounter = 0
    private val speakerTurnId: String get() = "live-$speakerTurnCounter"

    /** The gate actually used: the injected one, or the real default. */
    private val speakerGateOrDefault: SpeakerLock.SpeakerGate by lazy {
        speakerGate ?: SpeakerLock.DefaultSpeakerGate(appContext)
    }

    private val ioScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    fun sayText(text: String) {
        pendingText = text
    }

    fun start() {
        usageTracker.startNewSession()
        active = true
        sessionThread = Thread({ runSession() }, "live-session").also { it.start() }
    }

    fun stop() {
        active = false
        stopAudio()
        ws?.close()
    }

    private fun runSession() {
        // Defect 9: the key is read from encrypted storage only. It is never
        // written to a URL, never logged, and never passed to any other place
        // except the temp-token request (as a header) and the header strategy.
        val apiKey = secureKeyStore.getApiKey()
        if (apiKey.isNullOrBlank()) {
            lastReason = "no api key"
            JarvisLog.w(TAG, "no Gemini API key in SecureKeyStore, live session cannot start")
            callback.onError("مفيش مفتاح Gemini محفوظ. دخّل المفتاح من الإعدادات الأول.")
            endedWithFailure = true
            callback.onStatus("متوقف")
            callback.onStopped()
            ioScope.cancel()
            return
        }

        while (active) {
            val latch = CountDownLatch(1)
            val combo = if (workingCombo >= 0) workingCombo else attemptsTotal % COMBO_STRATEGY.size
            attemptsTotal++
            currentCombo = combo
            val strategy = COMBO_STRATEGY[combo]
            currentStrategy = strategy
            currentModel = MODELS[COMBO_MODEL[combo]]
            val modelShort = currentModel.replace("models/gemini-", "")
            try {
                callback.onStatus("بيتصل... (${STRATEGY_NAMES[strategy]} · $modelShort)")
                framesReceived = 0
                refreshMemoryContext()
                val (url, extraHeader) = when (strategy) {
                    0 -> {
                        callback.onStatus("بيطلب توكن مؤقت...")
                        WS_URL_CONSTRAINED + mintToken(apiKey) to null
                    }
                    else -> {
                        // Strategy 1: the key travels as a header, never in the URL.
                        WS_URL_NOKEY to "x-goog-api-key: $apiKey"
                    }
                }
                val client = WsClient()
                ws = client
                client.connect(url, object : WsClient.Listener {
                    override fun onOpen() {
                        try {
                            client.sendText(setupJson())
                        } catch (e: Exception) {
                            JarvisLog.w(TAG, "sending setup failed", e)
                            lastReason = "${e.javaClass.simpleName}: ${e.message}"
                            callback.onError(lastReason)
                            latch.countDown()
                        }
                    }

                    override fun onMessage(message: String) {
                        framesReceived++
                        handleMessage(message)
                    }

                    override fun onClosed(reason: String) {
                        lastReason = reason
                        latch.countDown()
                    }

                    override fun onConnectionLost(reason: String) {
                        // Defect 12: a silently dead connection now reaches
                        // here (read timeout / failed ping) and the loop below
                        // reconnects with backoff instead of hanging forever.
                        JarvisLog.w(TAG, "connection lost: $reason")
                        lastReason = reason
                        client.close()
                        latch.countDown()
                    }

                    override fun onStage(stage: String) {
                        callback.onStatus(stage)
                    }
                }, null, extraHeader)
                callback.onStatus(
                    "بعت الإعدادات، بيستنى السيرفر... (${STRATEGY_NAMES[strategy]} · $modelShort)",
                )
                val startedAt = System.currentTimeMillis()
                while (!latch.await(1, TimeUnit.SECONDS)) {
                    if (!gotSetup && System.currentTimeMillis() - startedAt > SETUP_TIMEOUT_MS) {
                        if (client.getFrameCount() > 0) {
                            gotSetup = true
                            workingCombo = currentCombo
                            callback.onStatus("سامعك، اتكلم")
                            startMic()
                            startPlayer()
                        } else {
                            lastReason = "timeout: السيرفر مردش خلال 15 ثانية (" +
                                (if (framesReceived == 0) "ولا رد وصل خالص"
                                else "وصل $framesReceived رد مش تأكيد") +
                                "، فريمات خام: ${client.getFrameCount()}" +
                                (if (client.getFrameCount() > 0) "، آخرها: ${client.getLastFrameDesc()}" else "") +
                                "، الشهادة: ${client.getCertIssuer()}" +
                                (if (client.isDohUsed()) "، DNS احتياطي" else "") +
                                "، ${STRATEGY_NAMES[strategy]})"
                            client.close()
                            break
                        }
                    }
                }
            } catch (e: InterruptedException) {
                JarvisLog.d(TAG, "session wait interrupted: ${e.message}")
            } catch (e: Exception) {
                // Never log the API key: the message of a mintToken/connect
                // failure must not contain it (it never does — the key is only
                // ever sent as a header value, never echoed into errors).
                lastReason = e.javaClass.simpleName +
                    (if (e.message != null) ": ${e.message}" else "")
                JarvisLog.w(TAG, "session attempt failed: $lastReason", e)
                callback.onError(lastReason)
            }
            stopAudio()
            if (!gotSetup) {
                failCount++
                resumeHandle = null
            } else {
                failCount = 0
            }
            gotSetup = false
            if (active && failCount >= MAX_FAILED_ATTEMPTS) {
                endedWithFailure = true
                callback.onError(
                    "فشل الاتصال بعد $MAX_FAILED_ATTEMPTS محاولات. آخر سبب: $lastReason — " +
                        "لو مكتوب ولا رد وصل، جرّب شبكة تانية أو طفي أي VPN أو AdBlock أو Private DNS",
                )
                break
            } else if (active) {
                callback.onStatus("انقطع، بيعيد الاتصال... ($lastReason)")
                sleep(if (failCount >= 2) 5_000L else 2_000L)
            }
        }
        callback.onStatus("متوقف")
        callback.onStopped()
        ioScope.cancel()
    }

    /** Refreshes [cachedMemoryContext] from Room (defect 7). Runs on the session thread. */
    private fun refreshMemoryContext() {
        val repo = memoryRepository
        if (repo == null) {
            JarvisLog.w(TAG, "no MemoryRepository wired, prompt memory context will be empty")
            cachedMemoryContext = ""
            return
        }
        cachedMemoryContext = try {
            runBlocking { repo.buildContextForPrompt(SessionKind.LIVE) }
        } catch (e: Exception) {
            JarvisLog.w(TAG, "buildContextForPrompt failed", e)
            ""
        }
    }

    private fun flushTurn() {
        if (userBuf.isEmpty() && modelBuf.isEmpty()) return
        val repo = memoryRepository
        if (userBuf.isNotEmpty()) {
            val text = memorySafe(userBuf.toString())
            if (text.isNotEmpty() && repo != null) {
                ioScope.launch {
                    try {
                        repo.appendTurn(SessionKind.LIVE, "user", text)
                    } catch (e: Exception) {
                        JarvisLog.w(TAG, "appendTurn (user) failed", e)
                    }
                }
            }
        }
        if (modelBuf.isNotEmpty()) {
            val text = memorySafe(modelBuf.toString())
            if (text.isNotEmpty() && repo != null) {
                ioScope.launch {
                    try {
                        repo.appendTurn(SessionKind.LIVE, "assistant", text)
                    } catch (e: Exception) {
                        JarvisLog.w(TAG, "appendTurn (assistant) failed", e)
                    }
                }
            }
        }
        userBuf.setLength(0)
        modelBuf.setLength(0)
    }

    /**
     * Builds the system prompt (defect 8 + defect 19).
     *
     * The safety block and persona come from [SystemPromptBuilder] (safety
     * ALWAYS first, persona after it, memory context after that). Defect 19:
     * the full installed-app list is NOT included — only the app count, one
     * line, so the model uses `find_app` when it does not know a package.
     */
    private fun buildSystemPrompt(): String {
        val persona = readPersona(appContext)
        val base = SystemPromptBuilder.build(persona, cachedMemoryContext)
        val appCount = installedAppCount()
        return if (appCount != null) {
            base + "\n\nعدد التطبيقات المثبّتة على موبايل بوب: $appCount. " +
                "لما يطلب فتح تطبيق ومش عارف الـ package بالظبط، " +
                "استخدم أداة find_app للبحث في الجهاز كله."
        } else {
            base
        }
    }

    /** Counts installed apps for the prompt (defect 19: count only, no list). */
    private fun installedAppCount(): Int? {
        return try {
            @Suppress("DEPRECATION")
            appContext.packageManager.getInstalledApplications(0).size
        } catch (e: Exception) {
            JarvisLog.w(TAG, "installedAppCount failed", e)
            null
        }
    }

    fun debugSetupJson(): String = setupJson()

    private fun setupJson(): String {
        try {
            val setup = JSONObject()
            setup.put("model", currentModel)
            val generationConfig = JSONObject()
            generationConfig.put("responseModalities", JSONArray().put("AUDIO"))
            if (currentModel.contains("extended-thinking")) {
                generationConfig.put(
                    "thinkingConfig",
                    JSONObject().put("thinkingLevel", "low"),
                )
            }
            generationConfig.put(
                "speechConfig",
                JSONObject().put(
                    "voiceConfig",
                    JSONObject().put(
                        "prebuiltVoiceConfig",
                        JSONObject().put("voiceName", voice),
                    ),
                ),
            )
            setup.put("generationConfig", generationConfig)
            setup.put(
                "systemInstruction",
                JSONObject().put(
                    "parts",
                    JSONArray().put(JSONObject().put("text", buildSystemPrompt())),
                ),
            )
            setup.put("inputAudioTranscription", JSONObject())
            setup.put("outputAudioTranscription", JSONObject())
            val declarations = JSONArray()
            declarations.put(
                JSONObject().put("name", "open_app")
                    .put(
                        "description",
                        "Open or launch an installed Android app. Always prefer the exact package_name from the installed apps list; app_name is only a fallback.",
                    )
                    .put(
                        "parameters",
                        JSONObject().put("type", "OBJECT").put(
                            "properties",
                            JSONObject()
                                .put(
                                    "package_name",
                                    JSONObject().put("type", "STRING").put(
                                        "description",
                                        "Exact package name from the installed apps list, e.g. com.whatsapp",
                                    ),
                                )
                                .put(
                                    "app_name",
                                    JSONObject().put("type", "STRING").put(
                                        "description",
                                        "Fallback only: the app name as the user said it",
                                    ),
                                ),
                        ),
                    ),
            )
            try {
                declarations.put(
                    JSONObject().put("name", "set_alarm")
                        .put("description", "Set an alarm on the phone clock")
                        .put(
                            "parameters",
                            JSONObject().put("type", "OBJECT").put(
                                "properties",
                                JSONObject()
                                    .put("hour", JSONObject().put("type", "INTEGER").put("description", "0-23"))
                                    .put("minute", JSONObject().put("type", "INTEGER"))
                                    .put("label", JSONObject().put("type", "STRING")),
                            ).put("required", JSONArray().put("hour").put("minute")),
                        ),
                )
                declarations.put(
                    JSONObject().put("name", "set_timer")
                        .put("description", "Set a countdown timer on the phone clock")
                        .put(
                            "parameters",
                            JSONObject().put("type", "OBJECT").put(
                                "properties",
                                JSONObject()
                                    .put("minutes", JSONObject().put("type", "INTEGER").put("description", "length in minutes"))
                                    .put("label", JSONObject().put("type", "STRING")),
                            ).put("required", JSONArray().put("minutes")),
                        ),
                )
                declarations.put(
                    JSONObject().put("name", "call_contact")
                        .put("description", "Make a phone call to one of the user's contacts")
                        .put(
                            "parameters",
                            JSONObject().put("type", "OBJECT").put(
                                "properties",
                                JSONObject().put("name", JSONObject().put("type", "STRING")),
                            ).put("required", JSONArray().put("name")),
                        ),
                )
                declarations.put(
                    JSONObject().put("name", "find_app")
                        .put("description", "Search every app installed on the phone (including non-launchable system apps) by name or package. Use it whenever you are not sure of the exact package.")
                        .put(
                            "parameters",
                            JSONObject().put("type", "OBJECT").put(
                                "properties",
                                JSONObject().put("query", JSONObject().put("type", "STRING")),
                            ).put("required", JSONArray().put("query")),
                        ),
                )
                declarations.put(
                    JSONObject().put("name", "list_apps")
                        .put("description", "List every app installed on the phone, compact. Use only when Bob asks for the full list.")
                        .put(
                            "parameters",
                            JSONObject().put("type", "OBJECT").put("properties", JSONObject()),
                        ),
                )
                declarations.put(
                    JSONObject().put("name", "read_screen")
                        .put("description", "Read the text currently visible on the phone screen. Never returns password field content.")
                        .put(
                            "parameters",
                            JSONObject().put("type", "OBJECT").put("properties", JSONObject()),
                        ),
                )
                declarations.put(
                    JSONObject().put("name", "tap_on")
                        .put("description", "Tap an on-screen element by its visible text or content description.")
                        .put(
                            "parameters",
                            JSONObject().put("type", "OBJECT").put(
                                "properties",
                                JSONObject().put("target", JSONObject().put("type", "STRING")),
                            ).put("required", JSONArray().put("target")),
                        ),
                )
                declarations.put(
                    JSONObject().put("name", "type_text")
                        .put("description", "Type text into the focused input field. Refuses password fields.")
                        .put(
                            "parameters",
                            JSONObject().put("type", "OBJECT").put(
                                "properties",
                                JSONObject().put("text", JSONObject().put("type", "STRING")),
                            ).put("required", JSONArray().put("text")),
                        ),
                )
                declarations.put(
                    JSONObject().put("name", "global_action")
                        .put("description", "System navigation: back, home, recents, notifications.")
                        .put(
                            "parameters",
                            JSONObject().put("type", "OBJECT").put(
                                "properties",
                                JSONObject().put("action", JSONObject().put("type", "STRING")),
                            ).put("required", JSONArray().put("action")),
                        ),
                )
                declarations.put(
                    JSONObject().put("name", "scroll")
                        .put("description", "Scroll the current screen up or down.")
                        .put(
                            "parameters",
                            JSONObject().put("type", "OBJECT").put(
                                "properties",
                                JSONObject().put("direction", JSONObject().put("type", "STRING")),
                            ).put("required", JSONArray().put("direction")),
                        ),
                )
                setup.put(
                    "tools",
                    JSONArray().put(JSONObject().put("functionDeclarations", declarations)),
                )
                val sessionResumption = JSONObject()
                val handle = resumeHandle
                if (handle != null) {
                    sessionResumption.put("handle", handle)
                }
                setup.put("sessionResumption", sessionResumption)
                val result = JSONObject().put("setup", setup).toString()
                JSONObject(result)
                return result
            } catch (e: Exception) {
                JarvisLog.w(TAG, "setupJson tools section failed, sending empty setup", e)
                return "{\"setup\":{}}"
            }
        } catch (e: Exception) {
            JarvisLog.w(TAG, "setupJson failed, sending empty setup", e)
            return "{\"setup\":{}}"
        }
    }

    private fun handleToolCall(toolCall: JSONObject) {
        try {
            val functionCalls = toolCall.optJSONArray("functionCalls") ?: return
            val responses = JSONArray()
            for (i in 0 until functionCalls.length()) {
                val call = functionCalls.optJSONObject(i) ?: continue
                val id = call.optString("id", "")
                val name = call.optString("name", "")
                val args = call.optJSONObject("args")
                callback.onStatus("بنفّذ: $name")
                // Defect 13 (Phase 3): per-action speaker gate. A sensitive
                // tool is NEVER executed on the strength of an earlier
                // verification — it is re-scored from the just-recorded mic
                // audio right here. When the gate refuses, the refusal (not
                // a tool result) is sent back, so the model can tell the
                // user instead of the action running silently.
                val gateResult = try {
                    speakerGateOrDefault.verify(name, recentMicAudio(), speakerTurnId)
                } catch (e: Exception) {
                    JarvisLog.w(TAG, "speaker gate failed for tool $name", e)
                    SpeakerLock.GateDecision.Deny("تعذر التحقق من الصوت قبل تنفيذ $name")
                }
                val result = when (gateResult) {
                    is SpeakerLock.GateDecision.Allow -> try {
                        deviceActions.execute(name, args ?: JSONObject())
                    } catch (e: Exception) {
                        JarvisLog.w(TAG, "tool $name failed", e)
                        "فشل تنفيذ $name: ${e.message}"
                    }
                    is SpeakerLock.GateDecision.Deny -> {
                        JarvisLog.i(TAG, "speaker gate denied tool $name: ${gateResult.message}")
                        callback.onStatus(gateResult.message)
                        gateResult.message
                    }
                    is SpeakerLock.GateDecision.NeedVerification -> {
                        JarvisLog.i(TAG, "speaker gate needs verification for tool $name: ${gateResult.message}")
                        callback.onStatus(gateResult.message)
                        gateResult.message
                    }
                }
                responses.put(
                    JSONObject().put("id", id).put("name", name)
                        .put("response", JSONObject().put("result", result)),
                )
            }
            val responseJson = JSONObject()
                .put("toolResponse", JSONObject().put("functionResponses", responses))
                .toString()
            ws?.sendText(responseJson)
        } catch (e: Exception) {
            lastReason = "tool: ${e.message}"
            JarvisLog.w(TAG, "handleToolCall failed: $lastReason", e)
            callback.onError(lastReason)
        }
    }

    /**
     * Parses `usageMetadata` from a server message into [usageTracker]
     * (defect 19). Returns true when the cap was reached and the caller must
     * stop the session. Unlike 4.21.7 — which discarded `usageMetadata` with
     * an early `return` — the rest of the message is still processed.
     */
    private fun handleUsageMetadata(message: JSONObject): Boolean {
        val usage = message.optJSONObject("usageMetadata")
            ?: message.optJSONObject("serverContent")?.optJSONObject("usageMetadata")
            ?: return false
        val promptTokens = usage.optLong("promptTokenCount", 0)
        var responseTokens = usage.optLong("candidatesTokenCount", -1)
        if (responseTokens < 0) {
            val total = usage.optLong("totalTokenCount", -1)
            responseTokens = if (total >= 0) {
                (total - promptTokens).coerceAtLeast(0)
            } else {
                usage.optLong("responseTokenCount", 0)
            }
        }
        if (promptTokens <= 0 && responseTokens <= 0) return false
        usageTracker.add(promptTokens, responseTokens)
        JarvisLog.d(
            TAG,
            "usage: prompt=$promptTokens response=$responseTokens " +
                "total=${usageTracker.totalTokens}/${usageTracker.sessionTokenCap}",
        )
        return when (usageTracker.pollStatus()) {
            UsageTracker.UsageStatus.WARN -> {
                callback.onStatus(
                    "تنبيه: استهلاك الجلسة الحية وصل لـ 80% من الحد " +
                        "(${usageTracker.totalTokens} توكن من أصل ${usageTracker.sessionTokenCap}).",
                )
                false
            }
            UsageTracker.UsageStatus.CAP -> {
                callback.onError(
                    "وصلت للحد الأقصى لاستهلاك التوكنات في الجلسة " +
                        "(${usageTracker.sessionTokenCap} توكن)، فهوقف الجلسة الحية دلوقتي. " +
                        "ابدأ جلسة جديدة لو عايز تكمل.",
                )
                true
            }
            UsageTracker.UsageStatus.OK -> false
        }
    }

    private fun handleMessage(message: String) {
        try {
            val json = JSONObject(message)
            val error = json.optJSONObject("error")
            if (error != null) {
                val errorMessage = error.optString("message", error.toString())
                lastReason = errorMessage
                JarvisLog.w(TAG, "server error: $errorMessage")
                callback.onError(errorMessage)
                ws?.close()
                return
            }
            if (json.has("setupComplete")) {
                gotSetup = true
                failCount = 0
                workingCombo = currentCombo
                callback.onStatus(
                    if (currentStrategy > 0) {
                        "سامعك، اتكلم (${STRATEGY_NAMES[currentStrategy]})"
                    } else {
                        "سامعك، اتكلم"
                    },
                )
                startMic()
                startPlayer()
                val pending = pendingText
                if (!pending.isNullOrEmpty()) {
                    pendingText = null
                    try {
                        ws?.sendText(
                            JSONObject()
                                .put(
                                    "clientContent",
                                    JSONObject()
                                        .put(
                                            "turns",
                                            JSONArray().put(
                                                JSONObject().put("role", "user").put(
                                                    "parts",
                                                    JSONArray().put(
                                                        JSONObject().put("text", pending),
                                                    ),
                                                ),
                                            ),
                                        )
                                        .put("turnComplete", true),
                                )
                                .toString(),
                        )
                    } catch (e: Exception) {
                        JarvisLog.w(TAG, "sending pending text failed", e)
                    }
                }
                return
            }
            if (json.has("goAway")) {
                callback.onStatus("بيعيد الاتصال...")
                ws?.close()
                return
            }
            // Defect 19: parse usage (and enforce the cap) instead of
            // discarding it — but keep processing the rest of the message.
            if (handleUsageMetadata(json)) {
                stop()
                return
            }
            val toolCall = json.optJSONObject("toolCall")
            if (toolCall != null) {
                handleToolCall(toolCall)
                return
            }
            val resumption = json.optJSONObject("sessionResumptionUpdate")
            if (resumption != null) {
                val newHandle = resumption.optString("newHandle", null)
                if (newHandle != null) {
                    resumeHandle = newHandle
                }
                return
            }
            val serverContent = json.optJSONObject("serverContent")
            if (serverContent == null) {
                JarvisLog.d(TAG, "unexpected reply: ${message.take(120)}")
                callback.onStatus("رد غير متوقع: ${message.take(120)}")
                return
            }
            if (serverContent.optBoolean("interrupted", false)) {
                flushPlayback()
                flushTurn()
                speakerTurnCounter++ // Defect 13: new turn — the short speaker session ends here.
                callback.onTurn()
            }
            if (serverContent.optBoolean("turnComplete", false)) {
                flushTurn()
                speakerTurnCounter++ // Defect 13: new turn — the short speaker session ends here.
                callback.onTurn()
            }
            val modelTurn = serverContent.optJSONObject("modelTurn")
            val parts = modelTurn?.optJSONArray("parts")
            if (parts != null) {
                for (i in 0 until parts.length()) {
                    val part = parts.optJSONObject(i) ?: continue
                    val inlineData = part.optJSONObject("inlineData") ?: continue
                    val data = inlineData.optString("data", null) ?: continue
                    try {
                        playQueue.offer(Base64.decode(data, Base64.DEFAULT))
                    } catch (e: Exception) {
                        JarvisLog.w(TAG, "decoding model audio chunk failed", e)
                    }
                }
            }
            val inputTranscription = serverContent.optJSONObject("inputTranscription")
            if (inputTranscription != null) {
                val text = inputTranscription.optString("text", "")
                userBuf.append(text)
                callback.onUserText(text)
            }
            val outputTranscription = serverContent.optJSONObject("outputTranscription")
            if (outputTranscription != null) {
                val text = outputTranscription.optString("text", "")
                modelBuf.append(text)
                callback.onModelText(text)
            }
        } catch (e: Exception) {
            // Defect 14: the 4.21.7 outer catch here was empty — a corrupt
            // server message vanished without a trace. Log it now.
            JarvisLog.w(TAG, "handleMessage failed for: ${message.take(120)}", e)
        }
    }

    private fun startMic() {
        stopMic()
        recorder = AudioRecord(
            MediaRecorder.AudioSource.MIC,
            16_000,
            AudioFormat.CHANNEL_IN_MONO,
            AudioFormat.ENCODING_PCM_16BIT,
            maxOf(
                AudioRecord.getMinBufferSize(
                    16_000,
                    AudioFormat.CHANNEL_IN_MONO,
                    AudioFormat.ENCODING_PCM_16BIT,
                ),
                8192,
            ),
        )
        try {
            if (AcousticEchoCanceler.isAvailable()) {
                aec = AcousticEchoCanceler.create(recorder!!.audioSessionId)
                aec?.setEnabled(true)
            }
        } catch (e: Exception) {
            JarvisLog.w(TAG, "AcousticEchoCanceler setup failed", e)
        }
        try {
            if (NoiseSuppressor.isAvailable()) {
                ns = NoiseSuppressor.create(recorder!!.audioSessionId)
                ns?.setEnabled(true)
            }
        } catch (e: Exception) {
            JarvisLog.w(TAG, "NoiseSuppressor setup failed", e)
        }
        recorder!!.startRecording()
        micRunning = true
        micThread = Thread({
            val buf = ByteArray(1280)
            while (micRunning) {
                try {
                    val read = recorder!!.read(buf, 0, 1280)
                    if (read > 0) {
                        // Defect 13: keep the last ~2 s of mic audio for the
                        // per-action speaker gate at the tool-execution point.
                        feedMicRing(buf, read)
                        try {
                            val chunk = if (read == 1280) buf else Arrays.copyOf(buf, read)
                            ws?.sendText(
                                "{\"realtimeInput\":{\"audio\":{\"data\":\"" +
                                    Base64.encodeToString(chunk, Base64.NO_WRAP) +
                                    "\",\"mimeType\":\"audio/pcm;rate=16000\"}}}",
                            )
                        } catch (e: Exception) {
                            JarvisLog.w(TAG, "sending mic audio failed", e)
                            return@Thread
                        }
                    }
                } catch (e: Exception) {
                    JarvisLog.w(TAG, "mic read failed", e)
                    return@Thread
                }
            }
        }, "mic").also { it.start() }
    }

    /**
     * Defect 13 (Phase 3): feeds the verification ring buffer with the
     * just-read mic bytes (16-bit PCM, 16 kHz, mono, little-endian).
     */
    private fun feedMicRing(bytes: ByteArray, byteCount: Int) {
        val samples = byteCount / 2
        if (samples <= 0) return
        synchronized(micRing) {
            for (i in 0 until samples) {
                val lo = bytes[2 * i].toInt() and 0xFF
                val hi = bytes[2 * i + 1].toInt()
                micRing[micRingPos] = ((hi shl 8) or lo).toShort().toFloat() / 32768.0f
                micRingPos = (micRingPos + 1) % micRing.size
            }
            micRingFill = minOf(micRing.size, micRingFill + samples)
        }
    }

    /**
     * Defect 13 (Phase 3): snapshot of the recent mic audio (oldest first),
     * up to the last 2 s. Empty when the mic has not run yet — the gate then
     * falls back to the short same-turn session (non-sensitive only) or asks
     * for verification (sensitive).
     */
    fun recentMicAudio(): FloatArray {
        synchronized(micRing) {
            val out = FloatArray(micRingFill)
            for (i in out.indices) {
                out[i] = micRing[(micRingPos - micRingFill + i + micRing.size * 2) % micRing.size]
            }
            return out
        }
    }

    private fun startPlayer() {
        stopPlayer()
        // Defect 23: request audio focus before playing, so Jarvis does not
        // talk over music. A denied request is only a warning — playback
        // still starts, exactly as 4.21.7 behaved without focus.
        try {
            if (!audioFocusHelper.request()) {
                JarvisLog.w(TAG, "audio focus request denied, playing anyway")
            }
        } catch (e: Exception) {
            JarvisLog.w(TAG, "audio focus request failed", e)
        }
        track = AudioTrack.Builder()
            .setAudioAttributes(
                AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_VOICE_COMMUNICATION)
                    .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                    .build(),
            )
            .setAudioFormat(
                AudioFormat.Builder()
                    .setSampleRate(24_000)
                    .setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
                    .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                    .build(),
            )
            .setBufferSizeInBytes(
                maxOf(
                    AudioTrack.getMinBufferSize(
                        24_000,
                        AudioFormat.CHANNEL_OUT_MONO,
                        AudioFormat.ENCODING_PCM_16BIT,
                    ),
                    16_384,
                ),
            )
            .setTransferMode(AudioTrack.MODE_STREAM)
            .build()
        track!!.play()
        playerRunning = true
        playThread = Thread({
            while (playerRunning) {
                try {
                    val chunk = playQueue.take()
                    var offset = 0
                    while (offset < chunk.size && playerRunning) {
                        val written = track!!.write(chunk, offset, chunk.size - offset)
                        if (written <= 0) break
                        offset += written
                    }
                } catch (e: InterruptedException) {
                    JarvisLog.d(TAG, "player thread interrupted")
                    return@Thread
                } catch (e: Exception) {
                    JarvisLog.w(TAG, "player failed", e)
                    return@Thread
                }
            }
        }, "player").also { it.start() }
    }

    private fun flushPlayback() {
        playQueue.clear()
        val currentTrack = track
        if (currentTrack != null && playerRunning) {
            try {
                currentTrack.pause()
                currentTrack.flush()
                currentTrack.play()
            } catch (e: Exception) {
                JarvisLog.w(TAG, "flushPlayback failed", e)
            }
        }
    }

    private fun stopMic() {
        micRunning = false
        micThread?.interrupt()
        micThread = null
        recorder?.let { rec ->
            try {
                rec.stop()
            } catch (e: Exception) {
                JarvisLog.d(TAG, "recorder stop failed: ${e.message}")
            }
            try {
                rec.release()
            } catch (e: Exception) {
                JarvisLog.d(TAG, "recorder release failed: ${e.message}")
            }
        }
        recorder = null
        aec?.let { effect ->
            try {
                effect.release()
            } catch (e: Exception) {
                JarvisLog.d(TAG, "AEC release failed: ${e.message}")
            }
        }
        aec = null
        ns?.let { effect ->
            try {
                effect.release()
            } catch (e: Exception) {
                JarvisLog.d(TAG, "NoiseSuppressor release failed: ${e.message}")
            }
        }
        ns = null
    }

    private fun stopPlayer() {
        playerRunning = false
        playThread?.interrupt()
        playThread = null
        playQueue.clear()
        track?.let { audioTrack ->
            try {
                audioTrack.pause()
                audioTrack.flush()
            } catch (e: Exception) {
                JarvisLog.d(TAG, "track pause/flush failed: ${e.message}")
            }
            try {
                audioTrack.stop()
                audioTrack.release()
            } catch (e: Exception) {
                JarvisLog.d(TAG, "track stop/release failed: ${e.message}")
            }
        }
        track = null
        try {
            audioFocusHelper.abandon()
        } catch (e: Exception) {
            JarvisLog.w(TAG, "abandoning audio focus failed", e)
        }
    }

    private fun stopAudio() {
        stopMic()
        stopPlayer()
    }

    private fun sleep(millis: Long) {
        try {
            Thread.sleep(millis)
        } catch (e: InterruptedException) {
            JarvisLog.d(TAG, "sleep interrupted: ${e.message}")
        }
    }
}
