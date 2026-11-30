package com.jarvisvoice.app.ui

import android.app.Application
import android.content.Intent
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.jarvisvoice.app.live.UsageTracker
import com.jarvisvoice.app.memory.MemoryDatabase
import com.jarvisvoice.app.memory.MemoryRepository
import com.jarvisvoice.app.memory.SessionKind
import com.jarvisvoice.app.security.SecureKeyStore
import com.jarvisvoice.app.service.VoiceService
import com.jarvisvoice.app.util.JarvisLog
import com.jarvisvoice.app.voice.SpeakerLock
import com.jarvisvoice.app.voice.SpeechGate
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** طرف واحد في المحادثة. */
enum class TranscriptRole {
    USER,
    JARVIS,
    SYSTEM,
}

/** سطر واحد في سجل المحادثة. */
data class TranscriptLine(
    val role: TranscriptRole,
    val text: String,
    val timeMillis: Long = System.currentTimeMillis(),
)

/** وضع المحرك كما يظهر في الواجهة (القيم النصية هي قيم prefs نفسها). */
enum class EngineMode(val prefValue: String, val labelAr: String) {
    OFFLINE("offline", "أوفلاين"),
    AUTO("auto", "تلقائي"),
    ONLINE("online", "أونلاين");

    companion object {
        fun fromPref(value: String?): EngineMode =
            entries.firstOrNull { it.prefValue == value } ?: OFFLINE
    }
}

/** حالة الواجهة كاملة — مصدر واحد للحقيقة تشترك فيه الشاشات. */
data class JarvisUiState(
    val status: String = "متوقف",
    val statusIsError: Boolean = false,
    val debugLine: String = "",
    val transcript: List<TranscriptLine> = emptyList(),
    val listening: Boolean = false,
    val alwaysListening: Boolean = false,
    val engineMode: EngineMode = EngineMode.OFFLINE,
    val apiKeySaved: Boolean = false,
    val speakerLockEnabled: Boolean = false,
    val speakerEnrolled: Boolean = false,
    /** وصل تحذير استهلاك 80% في رسالة حالة أثناء جلسة حية (عيب 19). */
    val usageWarned: Boolean = false,
)

/**
 * ViewModel الواجهة — يربط Compose بـ VoiceService (عيب 16).
 *
 * - لا يملك أي منطق صوتي: يرسل Intents للخدمة فقط
 *   (ACTION_START / ACTION_STOP / ACTION_WAKE_ON / ACTION_WAKE_OFF)
 *   ويستقبل بثّها عبر [onServiceEvent] (يسجّله MainActivity).
 * - مستوى المايك يُقرأ من [SpeechGate.lastRms] مباشرة (عيب ب-6) في
 *   حلقة استطلاع خفيفة كل 120ms، في Flow مستقل حتى لا يعيد رسم
 *   الشاشة كلها مع كل إطار صوت.
 * - سجل المحادثة يُبنى من بثّ الخدمة (user/model/turn) مثل الكود القديم:
 *   النصوص الجزئية تتراكم في مخزن مؤقت وتُثبَّت كسطر عند "turn".
 * - عند الفتح يُحمَّل آخر 40 دوراً من ذاكرة Room المنظمة
 *   (Live وأوفلاين معاً، مرتبة زمنياً) فسجل المحادثة لا يبدأ فارغاً.
 *
 * ملاحظة صريحة: إجمالي التوكنات الحي للجلسة الجارية يعيش داخل
 * LiveSession.usageTracker وهو private ولا يبثّه VoiceService، فالواجهة
 * لا تستطيع عرضه رقمياً. ما تعرضه هو الحد (UsageTracker) + علامة وصول
 * تحذير 80% من رسائل الحالة. إن أراد المنسق الرقم الحي فالمطلوب accessor
 * أو بثّ من LiveSession — ليس تعديلاً في الواجهة.
 */
class JarvisViewModel(application: Application) : AndroidViewModel(application) {

    companion object {
        private const val TAG = "JarvisViewModel"

        /** أصوات Gemini Live المتاحة (نفس قائمة MainActivity القديمة). */
        val VOICES = listOf(
            "Kore", "Puck", "Charon", "Aoede", "Fenrir", "Leda", "Zephyr", "Orus",
        )

        /** حد توكنات الجلسة الحية (عيب 19) — يعرض في الإعدادات. */
        const val SESSION_TOKEN_CAP: Long = UsageTracker.DEFAULT_SESSION_TOKEN_CAP

        /** نسبة التحذير من الحد. */
        const val WARN_FRACTION: Double = UsageTracker.WARN_FRACTION
    }

    private val appContext = getApplication<Application>().applicationContext
    private val secureKeyStore = SecureKeyStore(appContext)

    private val _uiState = MutableStateFlow(loadInitialState())
    val uiState: StateFlow<JarvisUiState> = _uiState.asStateFlow()

    /** مستوى المايك الحي (0..~0.3) — يتابعه الأورب فقط. */
    private val _micLevel = MutableStateFlow(0f)
    val micLevel: StateFlow<Float> = _micLevel.asStateFlow()

    /** مخزن مؤقت لنصوص البث الجزئية (نفس منطق MainActivity القديمة). */
    private val userBuffer = StringBuilder()
    private val modelBuffer = StringBuilder()

    init {
        viewModelScope.launch {
            while (true) {
                _micLevel.value = SpeechGate.lastRms
                delay(120)
            }
        }
        loadHistory()
    }

    private fun loadInitialState(): JarvisUiState {
        val prefs = JarvisPrefs.prefs(appContext)
        return JarvisUiState(
            alwaysListening = prefs.getBoolean(JarvisPrefs.KEY_ALWAYS_LISTENING, false),
            engineMode = EngineMode.fromPref(
                prefs.getString(JarvisPrefs.KEY_ENGINE_MODE, "offline"),
            ),
            apiKeySaved = secureKeyStore.getApiKey()?.isNotEmpty() == true,
            speakerLockEnabled = SpeakerLock.enabled(appContext),
            speakerEnrolled = SpeakerLock.isEnrolled(appContext),
        )
    }

    /** إعادة قراءة الحالات القابلة للتغير من خارج الواجهة (عند العودة للواجهة). */
    fun refresh() {
        _uiState.update {
            it.copy(
                apiKeySaved = secureKeyStore.getApiKey()?.isNotEmpty() == true,
                speakerLockEnabled = SpeakerLock.enabled(appContext),
                speakerEnrolled = SpeakerLock.isEnrolled(appContext),
                alwaysListening = JarvisPrefs.getBoolean(
                    appContext, JarvisPrefs.KEY_ALWAYS_LISTENING, false,
                ),
                engineMode = EngineMode.fromPref(
                    JarvisPrefs.getString(appContext, JarvisPrefs.KEY_ENGINE_MODE, "offline"),
                ),
            )
        }
    }

    /** آخر 40 دوراً من Room (Live + أوفلاين) مرتبة زمنياً. */
    private fun loadHistory() {
        viewModelScope.launch(Dispatchers.IO) {
            try {
                val repo = MemoryRepository(
                    MemoryDatabase.create(appContext).memoryDao(),
                )
                val turns = (
                    repo.getRecentTurns(SessionKind.LIVE, 40) +
                        repo.getRecentTurns(SessionKind.OFFLINE, 40)
                    ).sortedBy { it.createdAt }.takeLast(40)
                if (turns.isEmpty()) return@launch
                val lines = turns.mapNotNull { turn ->
                    val role = when (turn.role) {
                        "user", "بوب" -> TranscriptRole.USER
                        "assistant", "جارفيس" -> TranscriptRole.JARVIS
                        else -> return@mapNotNull null
                    }
                    TranscriptLine(role, turn.text, turn.createdAt)
                }
                if (lines.isNotEmpty()) {
                    withContext(Dispatchers.Main) {
                        _uiState.update { it.copy(transcript = lines) }
                    }
                }
            } catch (e: Exception) {
                JarvisLog.w(TAG, "could not load conversation history from Room", e)
            }
        }
    }

    /**
     * يستقبل بثّ VoiceService (النوع "type" والنص "text").
     * الأنواع هي نفسها في VoiceService.send: status/user/model/turn/stopped/debug.
     */
    fun onServiceEvent(type: String, text: String) {
        when (type) {
            "status" -> _uiState.update {
                it.copy(
                    status = text,
                    statusIsError = text.startsWith("خطأ:") || text.startsWith("فشل"),
                    usageWarned = it.usageWarned || text.contains("80%"),
                )
            }
            "user" -> userBuffer.append(text)
            "model" -> modelBuffer.append(text)
            "turn" -> flushTurn()
            "debug" -> _uiState.update { it.copy(debugLine = text) }
            "stopped" -> {
                flushTurn()
                _uiState.update { it.copy(listening = false, status = "متوقف") }
            }
        }
    }

    /** يثبّت المخزن المؤقت كسطور محادثة (عند "turn" أو "stopped"). */
    private fun flushTurn() {
        val newLines = mutableListOf<TranscriptLine>()
        if (userBuffer.isNotEmpty()) {
            newLines += TranscriptLine(TranscriptRole.USER, userBuffer.toString())
            userBuffer.setLength(0)
        }
        if (modelBuffer.isNotEmpty()) {
            newLines += TranscriptLine(TranscriptRole.JARVIS, modelBuffer.toString())
            modelBuffer.setLength(0)
        }
        if (newLines.isNotEmpty()) {
            _uiState.update { it.copy(transcript = (it.transcript + newLines).takeLast(200)) }
        }
    }

    /** رسالة حالة من الواجهة نفسها (مثل رفض إذن). */
    fun setStatus(text: String, isError: Boolean = false) {
        _uiState.update { it.copy(status = text, statusIsError = isError) }
    }

    // --- التحكم في الخدمة (Intents حقيقية، لا أزرار وهمية) ---

    /** يبدأ جلسة صوتية واحدة (ACTION_START). */
    fun startSession() {
        sendServiceIntent(VoiceService.ACTION_START)
        _uiState.update { it.copy(listening = true, status = "بيبدأ...") }
    }

    /** يوقف أي جلسة واستماع دائم (ACTION_STOP). */
    fun stopSession() {
        sendServiceIntent(VoiceService.ACTION_STOP)
        _uiState.update { it.copy(listening = false, status = "متوقف") }
    }

    /**
     * مفتاح الاستماع الدائم: يكتب نفس مفتاح الخدمة ويُرسل WAKE_ON/OFF
     * فوراً حتى يسري التغيير من غير إعادة تشغيل.
     */
    fun setAlwaysListening(enabled: Boolean) {
        JarvisPrefs.putBoolean(appContext, JarvisPrefs.KEY_ALWAYS_LISTENING, enabled)
        sendServiceIntent(
            if (enabled) VoiceService.ACTION_WAKE_ON else VoiceService.ACTION_WAKE_OFF,
        )
        _uiState.update { it.copy(alwaysListening = enabled) }
    }

    /** يبدّل وضع المحرك؛ إن كانت جلسة شغالة تُعاد بعد التبديل. */
    fun setEngineMode(mode: EngineMode) {
        val wasListening = _uiState.value.listening
        JarvisPrefs.putString(appContext, JarvisPrefs.KEY_ENGINE_MODE, mode.prefValue)
        _uiState.update { it.copy(engineMode = mode) }
        if (wasListening) {
            viewModelScope.launch {
                sendServiceIntent(VoiceService.ACTION_STOP)
                delay(400)
                sendServiceIntent(VoiceService.ACTION_START)
            }
        }
    }

    /**
     * أمر مكتوب: يُثبَّت في السجل ويبدأ جلسة صوتية حاملاً النص في extra
     * "initialText" (نفس الاسم الذي تمرّره كلمة الإيقاظ في الخدمة).
     *
     * قيد صريح: نسخة VoiceService الحالية لا تقرأ هذا الـ extra في
     * ACTION_START (تستدعي startSession(voice, null))، فالنص المكتوب
     * اليوم يبدأ الجلسة ويُقال صوتياً — تنفيذ الأمر المكتوب نفسه يحتاج
     * سطراً واحداً في VoiceService.onStartCommand يقرأ الـ extra ويمرّره
     * لـ startSession، وهو ملف يملكه عامل الخدمة. الـ extra موجود هنا
     * حتى يعمل الأمر المكتوب كاملاً فور إضافة ذلك السطر بلا تغيير في الواجهة.
     */
    fun sendTypedCommand(text: String) {
        val trimmed = text.trim()
        if (trimmed.isEmpty()) return
        _uiState.update {
            it.copy(transcript = (it.transcript + TranscriptLine(TranscriptRole.USER, trimmed)).takeLast(200))
        }
        val intent = Intent(appContext, VoiceService::class.java).apply {
            action = VoiceService.ACTION_START
            putExtra("initialText", trimmed)
        }
        try {
            appContext.startService(intent)
            _uiState.update { it.copy(listening = true, status = "بيبدأ...") }
        } catch (e: Exception) {
            JarvisLog.e(TAG, "failed to start VoiceService for typed command", e)
            setStatus("تعذّر بدء الجلسة: ${e.message}", isError = true)
        }
    }

    private fun sendServiceIntent(action: String) {
        try {
            val intent = Intent(appContext, VoiceService::class.java).apply { this.action = action }
            appContext.startService(intent)
        } catch (e: Exception) {
            JarvisLog.e(TAG, "failed to send $action to VoiceService", e)
            setStatus("تعذّر إرسال الأمر للخدمة: ${e.message}", isError = true)
        }
    }

    // --- مفتاح Gemini (عبر SecureKeyStore فقط — لا قيمة تُعرض أبداً) ---

    fun saveApiKey(key: String) {
        val trimmed = key.trim()
        if (trimmed.isEmpty()) return
        secureKeyStore.setApiKey(trimmed)
        _uiState.update { it.copy(apiKeySaved = true) }
    }

    fun clearApiKey() {
        secureKeyStore.clearApiKey()
        _uiState.update { it.copy(apiKeySaved = false) }
    }

    // --- SpeakerLock (الحالة فقط؛ التسجيل في SpeakerLockScreen) ---

    /** يفعّل/يطفي SpeakerLock — التفعيل يرفض إن لم يكن هناك تسجيل صوت. */
    fun setSpeakerLockEnabled(enabled: Boolean): Boolean {
        if (enabled && !SpeakerLock.isEnrolled(appContext)) return false
        JarvisPrefs.putBoolean(appContext, JarvisPrefs.KEY_SPK_LOCK, enabled)
        _uiState.update { it.copy(speakerLockEnabled = enabled) }
        return true
    }
}
