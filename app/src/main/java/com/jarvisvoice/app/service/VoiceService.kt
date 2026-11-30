package com.jarvisvoice.app.service

import android.Manifest
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.SharedPreferences
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.os.BatteryManager
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.PowerManager
import android.os.SystemClock
import androidx.core.content.ContextCompat
import com.jarvisvoice.app.MainActivity
import com.jarvisvoice.app.R
import com.jarvisvoice.app.live.LiveSession
import com.jarvisvoice.app.memory.MemoryDatabase
import com.jarvisvoice.app.memory.MemoryRepository
import com.jarvisvoice.app.offline.OfflineReadiness
import com.jarvisvoice.app.offline.OfflineSession
import com.jarvisvoice.app.offline.OfflineStt
import com.jarvisvoice.app.security.SecureKeyStore
import com.jarvisvoice.app.util.JarvisLog
import com.jarvisvoice.app.voice.SpeakerLock
import com.jarvisvoice.app.voice.WakeWord
import java.util.Calendar

/**
 * JarvisVoice 5.0 — foreground voice service (port of `VoiceService.java`).
 *
 * Owns the always-listening wake-word loop and the Live / offline sessions.
 * The service is [Service.START_STICKY]: if the system kills it, Android
 * restarts it with a `null` intent, and [onStartCommand] restores the
 * previous state from preferences instead of stopping (defect 11).
 *
 * Fixes vs 4.21.7 (see `JARVIS-GAPS.md`):
 * - **Defect 11** — a `null` intent (or an intent with no action) now
 *   restores state: if always-listening was enabled ([KEY_ALWAYS_LISTENING])
 *   the wake-word loop resumes; otherwise the service stops itself.
 *   [BootReceiver] handles the reboot case with the same preference.
 * - **Defect 22** — [isOnline] uses [NetworkCapabilities]
 *   (`NET_CAPABILITY_INTERNET` + `NET_CAPABILITY_VALIDATED`) and fails
 *   closed: any exception or missing capability returns `false` (the old
 *   code used the deprecated `getActiveNetworkInfo()` and returned `true`
 *   on exception, so it tried Live with no network at all).
 * - **Defect 9** — the Gemini API key is no longer read from / written to
 *   the plain `jarvis` prefs. It lives in [SecureKeyStore] (encrypted).
 *   A key left in plain prefs by 4.21.7 is migrated once into the secure
 *   store and deleted from plain prefs.
 * - **Defect 14** — no empty catch blocks; every failure is logged.
 * - **Defect 18** — battery guard ([BatteryGuard] + [BatterySettings]):
 *   the wake-word loop pauses during quiet hours (default 23:00–07:00),
 *   on low battery (≤ 15% and not charging), while the screen is off
 *   (opt-in), and during the off-phase of optional duty cycling
 *   (20s on / 10s off, off by default). A pause never interrupts a Live
 *   or offline turn in progress — the turn finishes first, and only then
 *   does the loop stay paused instead of restarting. The foreground
 *   notification names the pause reason. The partial WakeLock is now
 *   1 hour (not 10) and is released while paused; the guard's 1-second
 *   tick re-acquires it while listening. Honest limit: there is NO light
 *   keyword-spotter model in the APK — the wake word still runs the full
 *   Moonshine streaming model while it listens, so this cuts *when* it
 *   listens, not the cost of listening itself.
 *
 * Everything else (foreground notification, wake-word wiring, Live/offline
 * switching, Live-failure fallback to offline in `auto` mode) is unchanged
 * behaviour from the Java original.
 */
class VoiceService : Service() {

    companion object {
        const val TAG = "VoiceService"

        const val ACTION_START = "com.jarvisvoice.app.START"
        const val ACTION_STOP = "com.jarvisvoice.app.STOP"
        const val ACTION_WAKE_OFF = "com.jarvisvoice.app.WAKE_OFF"
        const val ACTION_WAKE_ON = "com.jarvisvoice.app.WAKE_ON"
        const val BROADCAST = "com.jarvisvoice.app.EVENT"

        /** Plain (non-secret) prefs file, unchanged from 4.21.7. */
        const val PREFS_NAME = "jarvis"

        /**
         * Whether always-listening was enabled when the service last ran.
         * Read by [BootReceiver] after a reboot and by [onStartCommand]
         * when the system restarts the service with a `null` intent.
         * Phase 3's settings UI must read/write this exact key.
         */
        const val KEY_ALWAYS_LISTENING = "alwaysListening"

        /** Engine mode: `offline`, `online` or `auto`. Default `offline`. */
        const val KEY_ENGINE_MODE = "engineMode"

        /** Gemini Live voice name. Default `Kore`. Not a secret. */
        const val KEY_VOICE = "voice"

        /** Legacy plain-prefs API-key entry (4.21.7) — migrated, never written. */
        private const val KEY_API_KEY_PLAIN = "apiKey"

        private const val CHANNEL_ID = "jarvis_channel"
        private const val NOTIFICATION_ID = 1

        /** WakeLock held while listening.
         *
         * Defect 18: was 10 h in 4.21.7. Now 1 h (matching the offline
         * session's own lock): the battery guard's tick re-acquires it
         * while the wake loop is listening, and it is released outright
         * whenever listening is paused, so a paused service holds no lock.
         */
        private const val WAKE_LOCK_TIMEOUT_MS = 3_600_000L

        /** Battery-guard re-evaluation tick while always-listening is on. */
        private const val GUARD_TICK_MS = 1_000L
    }

    private var liveSession: LiveSession? = null
    private var offlineSession: OfflineSession? = null

    /** Structured memory (defect 7): one Room database for the whole service, passed to both sessions. */
    private val memoryRepository: MemoryRepository by lazy {
        MemoryRepository(MemoryDatabase.create(applicationContext).memoryDao())
    }
    private var wakeEnabled = false
    private var wakeLock: PowerManager.WakeLock? = null
    private var wakeWord: WakeWord? = null

    private val mainHandler = Handler(Looper.getMainLooper())
    private var wakeRetryAttempt = 0
    private val wakeRetryRunnable = Runnable {
        if (wakeEnabled) {
            JarvisLog.i(TAG, "retrying wake-word loop after error (attempt ${wakeRetryAttempt + 1})")
            startWake()
        }
    }

    // ---- Defect 18 (battery guard): live inputs for BatteryGuard --------
    // Unknown battery level (-1) never counts as low (see BatteryGuard).
    private var batteryLevelPercent: Int = -1
    private var isCharging: Boolean = false
    private var screenOn: Boolean = true
    // Whether the guard currently has the wake loop paused, and why.
    private var guardPaused: Boolean = false
    private var guardPauseReason: BatteryGuard.PauseReason? = null
    // Duty-cycle anchor: the moment the current listening stretch started
    // (elapsedRealtime). 0 means "not anchored yet" — treated as ON phase.
    private var dutyCycleAnchorMs: Long = 0L
    private var guardReceiverRegistered: Boolean = false
    private var foregroundStarted: Boolean = false

    /**
     * Defect 18 — battery/screen events that can pause or resume listening.
     * Every event just refreshes the cached state and re-evaluates the
     * guard; the decision itself lives in [BatteryGuard].
     */
    private val guardReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent?) {
            when (intent?.action) {
                Intent.ACTION_BATTERY_CHANGED -> updateBatteryFromIntent(intent)
                // LOW / OKAY carry no level themselves; BATTERY_CHANGED
                // already delivered the new level — just re-evaluate.
                Intent.ACTION_BATTERY_LOW, Intent.ACTION_BATTERY_OKAY -> Unit
                Intent.ACTION_POWER_CONNECTED -> isCharging = true
                Intent.ACTION_POWER_DISCONNECTED -> isCharging = false
                Intent.ACTION_SCREEN_OFF -> screenOn = false
                Intent.ACTION_SCREEN_ON -> screenOn = true
            }
            evaluateGuard()
        }
    }

    /**
     * Defect 18 — re-evaluates the guard every [GUARD_TICK_MS] while
     * always-listening is on. The tick is what catches quiet-hours
     * boundaries and duty-cycle phase flips, which arrive with no
     * broadcast; it only runs while the loop is enabled, and each pass is
     * just a prefs read + a pure decision (no work is done here).
     */
    private val guardRunnable: Runnable = Runnable {
        if (wakeEnabled) {
            evaluateGuard()
            mainHandler.postDelayed(guardRunnable, GUARD_TICK_MS)
        }
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val action = intent?.action
        // Defect 11: the system restarts a START_STICKY service with a null
        // intent after killing it. The old code called stopSelf() here, so
        // the service never came back. Restore the saved state instead.
        if (action == null) {
            return restoreAfterRestart()
        }
        if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED &&
            action != ACTION_STOP
        ) {
            send("status", "محتاج إذن المايك من التطبيق")
            stopSelf()
            return START_NOT_STICKY
        }
        when (action) {
            ACTION_STOP -> {
                setAlwaysListening(false)
                wakeEnabled = false
                stopWake()
                stopAll()
                return START_NOT_STICKY
            }
            ACTION_WAKE_OFF -> {
                setAlwaysListening(false)
                wakeEnabled = false
                stopGuardTick()
                unregisterGuardReceivers()
                stopWake()
                send("status", "الاستماع الدائم متوقف")
                if (liveSession == null && offlineSession == null) {
                    releaseLock()
                    foregroundStarted = false
                    stopForeground(STOP_FOREGROUND_REMOVE)
                    stopSelf()
                }
                return START_NOT_STICKY
            }
            ACTION_WAKE_ON -> {
                if ("online" == engineMode() && resolveApiKey().isEmpty()) {
                    send("status", "لازم تحفظ مفتاح API الأول")
                    return START_NOT_STICKY
                }
                setAlwaysListening(true)
                wakeEnabled = true
                startForegroundNotification()
                // Defect 18: read the live battery/screen state BEFORE
                // starting the loop, so startWake() can refuse at once
                // (e.g. phone already on low battery at 2 a.m.).
                registerGuardReceivers()
                startGuardTick()
                acquireLock()
                if (liveSession == null && offlineSession == null) {
                    startWake()
                }
                return START_STICKY
            }
            else -> {
                // ACTION_START (or any other action): start one session.
                // An apiKey supplied with the intent is stored encrypted
                // (LiveSession reads it from SecureKeyStore itself — its
                // constructor no longer takes a key, defect 9).
                val apiKeyExtra = intent?.getStringExtra("apiKey")
                val voiceExtra = intent?.getStringExtra("voice")
                // Phase 3 integration: the typed command from the Compose UI
                // arrives as "initialText" (JarvisViewModel.sendTypedCommand).
                val initialTextExtra = intent?.getStringExtra("initialText")
                if (!apiKeyExtra.isNullOrEmpty()) {
                    SecureKeyStore(applicationContext).setApiKey(apiKeyExtra)
                }
                val voice = when {
                    !voiceExtra.isNullOrEmpty() -> voiceExtra
                    else -> prefs().getString(KEY_VOICE, "Kore") ?: "Kore"
                }
                prefs().edit().putString(KEY_VOICE, voice).apply()
                stopWake()
                startForegroundNotification()
                acquireLock()
                if (liveSession == null) {
                    startSession(voice, initialTextExtra)
                } else if (!initialTextExtra.isNullOrEmpty()) {
                    // A session is already running: speak the typed text
                    // into it instead of dropping it.
                    liveSession?.sayText(initialTextExtra)
                        ?: offlineSession?.sayText(initialTextExtra)
                }
                return START_STICKY
            }
        }
    }

    /**
     * Defect 11 — restore after the system killed and restarted the service.
     * If always-listening was on, resume the wake-word loop; otherwise stop.
     */
    private fun restoreAfterRestart(): Int {
        val alwaysListening = prefs().getBoolean(KEY_ALWAYS_LISTENING, false)
        if (!alwaysListening) {
            JarvisLog.i(TAG, "restarted by system but always-listening is off; stopping")
            stopSelf()
            return START_NOT_STICKY
        }
        if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            send("status", "محتاج إذن المايك من التطبيق")
            stopSelf()
            return START_NOT_STICKY
        }
        wakeEnabled = true
        startForegroundNotification()
        registerGuardReceivers()
        startGuardTick()
        acquireLock()
        if (liveSession == null && offlineSession == null) {
            startWake()
        }
        JarvisLog.i(TAG, "restarted by system; always-listening restored, wake loop resumed")
        return START_STICKY
    }

    private fun prefs(): SharedPreferences =
        getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    private fun setAlwaysListening(enabled: Boolean) {
        try {
            prefs().edit().putBoolean(KEY_ALWAYS_LISTENING, enabled).apply()
        } catch (e: Exception) {
            JarvisLog.e(TAG, "failed to persist always-listening=$enabled", e)
        }
    }

    private fun engineMode(): String =
        prefs().getString(KEY_ENGINE_MODE, "offline") ?: "offline"

    /**
     * Returns the Gemini API key from encrypted storage, migrating a legacy
     * plain-prefs key left by 4.21.7 once (defect 9). Never logs the key.
     */
    private fun resolveApiKey(): String {
        val store = SecureKeyStore(applicationContext)
        try {
            store.getApiKey()?.takeIf { it.isNotEmpty() }?.let { return it }
        } catch (e: Exception) {
            JarvisLog.e(TAG, "failed to read API key from secure storage", e)
        }
        val legacy = try {
            prefs().getString(KEY_API_KEY_PLAIN, "")
        } catch (e: Exception) {
            JarvisLog.e(TAG, "failed to read legacy plain-prefs API key", e)
            null
        }
        if (!legacy.isNullOrEmpty()) {
            try {
                store.setApiKey(legacy)
                prefs().edit().remove(KEY_API_KEY_PLAIN).apply()
                JarvisLog.i(TAG, "migrated legacy API key into encrypted storage")
            } catch (e: Exception) {
                JarvisLog.e(TAG, "failed to migrate legacy API key", e)
            }
            return legacy
        }
        return ""
    }

    /**
     * Defect 22 — online check via [NetworkCapabilities], failing closed.
     * The old code used the deprecated `getActiveNetworkInfo()` and returned
     * `true` on any exception, so "auto" mode tried Live with no network.
     */
    private fun isOnline(): Boolean {
        return try {
            val connectivityManager =
                getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
                ?: return false
            val network = connectivityManager.activeNetwork ?: return false
            val capabilities = connectivityManager.getNetworkCapabilities(network)
                ?: return false
            capabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) &&
                capabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)
        } catch (e: Exception) {
            JarvisLog.w(TAG, "network check failed; assuming offline (fail closed)", e)
            false
        }
    }

    private fun startSession(voice: String, initialText: String?) {
        if (liveSession != null || offlineSession != null) {
            return
        }
        val mode = engineMode()
        if ("offline" == mode || ("auto" == mode && !isOnline())) {
            startOffline(initialText)
        } else {
            startLive(voice, initialText)
        }
    }

    private fun startLive(voice: String, initialText: String?) {
        if (liveSession != null) {
            return
        }
        // Defect 13 (basics): gate the Live path on speaker verification.
        // If SpeakerLock is enabled and the speaker is not currently
        // verified, do not start the Live session — ask for verification
        // first. The actual voice-capture verification flow is Phase 3
        // (see SpeakerLock.verifySample / gateLiveEntry).
        when (val gate = SpeakerLock.gateLiveEntry(applicationContext)) {
            is SpeakerLock.LiveGate.NeedsVerification -> {
                send("status", gate.message)
                JarvisLog.i(TAG, "Live start blocked by SpeakerLock; asking for verification")
                if (wakeEnabled) {
                    startWake()
                } else {
                    releaseLock()
                    foregroundStarted = false
                    stopForeground(STOP_FOREGROUND_REMOVE)
                }
                send("stopped", "")
                return
            }
            is SpeakerLock.LiveGate.Allowed -> {
                // Proceed.
            }
        }
        liveSession = LiveSession(applicationContext, voice, object : LiveSession.Callback {
            override fun onStatus(text: String) {
                send("status", text)
            }

            override fun onUserText(text: String) {
                send("user", text)
            }

            override fun onModelText(text: String) {
                send("model", text)
            }

            override fun onTurn() {
                send("turn", "")
            }

            override fun onError(text: String) {
                send("status", "خطأ: $text")
            }

            override fun onStopped() {
                val failed = liveSession?.endedWithFailure == true
                liveSession = null
                if (!failed || "online" == engineMode() || !isOfflineReady()) {
                    if (wakeEnabled) {
                        startWake()
                    } else {
                        releaseLock()
                        foregroundStarted = false
                        stopForeground(STOP_FOREGROUND_REMOVE)
                    }
                } else {
                    send("status", "الأونلاين فشل — بشغّل الوضع الأوفلاين...")
                    startOffline(null)
                }
                send("stopped", "")
            }
        }, memoryRepository = memoryRepository)
        if (!initialText.isNullOrEmpty() && initialText.length > 1) {
            liveSession?.sayText(initialText)
        }
        liveSession?.start()
    }

    private fun startOffline(initialText: String?) {
        if (offlineSession != null) {
            return
        }
        // Defect 5: the old anyReady() always returned true. The offline
        // worker replaced it with a real check naming the missing files.
        when (val readiness = OfflineStt.checkReadiness(this)) {
            is OfflineReadiness.ReadinessResult.Ready -> {
                // Proceed.
            }
            is OfflineReadiness.ReadinessResult.Missing -> {
                val missing = readiness.files.joinToString("، ")
                send("status", "موديل الأوفلاين ناقص ($missing) — نزّله من التطبيق الأول")
                JarvisLog.w(TAG, "offline model files missing: $missing")
                if (wakeEnabled) {
                    startWake()
                } else {
                    releaseLock()
                    foregroundStarted = false
                    stopForeground(STOP_FOREGROUND_REMOVE)
                }
                send("stopped", "")
                return
            }
        }
        offlineSession = OfflineSession(applicationContext, object : OfflineSession.Callback {
            override fun onStatus(text: String) {
                send("status", text)
            }

            override fun onUserText(text: String) {
                send("user", text)
            }

            override fun onModelText(text: String) {
                send("model", text)
            }

            override fun onTurn() {
                send("turn", "")
            }

            override fun onError(text: String) {
                send("status", "خطأ: $text")
            }

            override fun onDebug(text: String) {
                send("debug", text)
            }

            override fun onStopped() {
                offlineSession = null
                if (wakeEnabled) {
                    startWake()
                } else {
                    releaseLock()
                    foregroundStarted = false
                    stopForeground(STOP_FOREGROUND_REMOVE)
                }
                send("stopped", "")
            }
        }, memoryRepository = memoryRepository)
        if (!initialText.isNullOrEmpty() && initialText.length > 1) {
            offlineSession?.sayText(initialText)
        }
        offlineSession?.start()
    }

    /**
     * Real offline-model readiness (defect 5): the old `anyReady()` always
     * returned `true`. Delegates to [OfflineStt.checkReadiness].
     */
    private fun isOfflineReady(): Boolean {
        return OfflineStt.checkReadiness(this) is OfflineReadiness.ReadinessResult.Ready
    }

    private fun startWake() {
        stopWake()
        // Defect 18 — the guard's choke point. Every path that (re)starts
        // the wake loop comes through here (WAKE_ON, restart-restore,
        // session end, error retry), so a PAUSED decision refuses the start
        // in all of them and the loop stays off until the guard clears.
        // A session that just ended therefore does NOT restart listening
        // during quiet hours / on low battery / with the screen off.
        val decision = currentDecision()
        if (decision.state == BatteryGuard.ListenState.PAUSED) {
            guardPaused = true
            guardPauseReason = decision.reason
            updateForegroundNotification()
            send("status", "الاستماع متوقف مؤقتاً — ${decision.reason?.labelAr() ?: ""}")
            JarvisLog.i(TAG, "wake-word loop paused by battery guard: ${decision.reason}")
            return
        }
        guardPaused = false
        guardPauseReason = null
        // Anchor the duty cycle at the start of this listening stretch.
        dutyCycleAnchorMs = SystemClock.elapsedRealtime()
        wakeRetryAttempt = 0
        send("status", "بستنى كلمة «يا جارفس»...")
        wakeWord = WakeWord(this, object : WakeWord.Listener {
            override fun onWake(heard: String) {
                wakeRetryAttempt = 0
                val apiKey = resolveApiKey()
                val voice = prefs().getString(KEY_VOICE, "Kore") ?: "Kore"
                if ("online" != engineMode() || apiKey.isNotEmpty()) {
                    send("status", "سمعت «يا جارفس»، بيفتح المحادثة...")
                    stopWake()
                    startSession(voice, heard)
                    return
                }
                send("status", "لازم تحفظ مفتاح API الأول")
            }

            override fun onError(text: String) {
                send("status", "الاستماع: $text")
                // The wake loop is the heart of always-listening: a
                // transient mic/STT error must not kill it silently.
                // Retry with exponential backoff (see RestartBackoff).
                if (wakeEnabled) {
                    wakeRetryAttempt++
                    val delay = RestartBackoff.delayMs(wakeRetryAttempt)
                    JarvisLog.w(TAG, "wake-word error, retrying in ${delay}ms: $text")
                    mainHandler.postDelayed(wakeRetryRunnable, delay)
                }
            }
        })
        wakeWord?.start()
        // Defect 18: the lock was released while paused — re-acquire it
        // for this listening stretch (no-op if already held).
        acquireLock()
        updateForegroundNotification()
    }

    private fun stopWake() {
        mainHandler.removeCallbacks(wakeRetryRunnable)
        wakeWord?.let {
            try {
                it.stop()
            } catch (e: Exception) {
                JarvisLog.e(TAG, "failed to stop wake-word listener", e)
            }
        }
        wakeWord = null
    }

    // ---- Defect 18 (battery guard) helpers -------------------------------

    /**
     * The guard's current decision, from the saved settings plus the live
     * battery / charging / screen state and the duty-cycle phase.
     */
    private fun currentDecision(): BatteryGuard.ListenDecision {
        val settings = BatterySettings.load(prefs())
        val now = Calendar.getInstance()
        val nowMinutes = now.get(Calendar.HOUR_OF_DAY) * 60 + now.get(Calendar.MINUTE)
        val dutyOnPhase = dutyCycleAnchorMs == 0L ||
            BatteryGuard.isDutyCycleOnPhase(
                SystemClock.elapsedRealtime() - dutyCycleAnchorMs,
            )
        return BatteryGuard.shouldListenNow(
            quietHoursEnabled = settings.quietHoursEnabled,
            quietStartHour = settings.quietStart,
            quietEndHour = settings.quietEnd,
            stopOnLowBattery = settings.stopOnLowBattery,
            batteryLevelPercent = batteryLevelPercent,
            isCharging = isCharging,
            listenScreenOnOnly = settings.listenScreenOnOnly,
            screenOn = screenOn,
            dutyCycleEnabled = settings.dutyCycleEnabled,
            dutyCycleOnPhase = dutyOnPhase,
            nowMinutes = nowMinutes,
        )
    }

    /**
     * Applies the guard's decision to the wake-word loop.
     *
     * - LISTENING: keep the WakeLock held; if the loop was paused, resume
     *   it (unless a session is running — the loop restarts when it ends).
     * - PAUSED: stop the wake loop and release the WakeLock — BUT never
     *   touch a Live/offline session in progress. The wake loop is already
     *   stopped while a session runs, so pausing mid-turn just records
     *   the pause; when the session ends, `startWake()` re-checks the
     *   guard and stays paused instead of restarting. That is how a turn
     *   is never killed mid-sentence by a battery event.
     */
    private fun evaluateGuard() {
        if (!wakeEnabled) return
        val decision = currentDecision()
        if (decision.state == BatteryGuard.ListenState.LISTENING) {
            val wasPaused = guardPaused
            guardPaused = false
            guardPauseReason = null
            acquireLock()
            updateForegroundNotification()
            if (wasPaused && liveSession == null && offlineSession == null &&
                wakeWord == null
            ) {
                JarvisLog.i(TAG, "battery guard cleared; resuming wake-word loop")
                startWake()
            }
            return
        }
        val wasPaused = guardPaused
        guardPaused = true
        guardPauseReason = decision.reason
        if (liveSession == null && offlineSession == null) {
            stopWake()
            releaseLock()
            updateForegroundNotification()
        } else {
            // Turn in progress: defer the pause until the session ends
            // (its onStopped -> startWake() re-checks the guard).
            JarvisLog.i(
                TAG,
                "battery guard wants pause (${decision.reason}) but a turn " +
                    "is in progress; deferring until the session ends",
            )
        }
        if (!wasPaused) {
            JarvisLog.i(TAG, "wake-word loop paused by battery guard: ${decision.reason}")
            send("status", "الاستماع متوقف مؤقتاً — ${decision.reason?.labelAr() ?: ""}")
        }
    }

    private fun updateBatteryFromIntent(intent: Intent) {
        val level = intent.getIntExtra(BatteryManager.EXTRA_LEVEL, -1)
        val scale = intent.getIntExtra(BatteryManager.EXTRA_SCALE, 100)
        if (level >= 0 && scale > 0) {
            batteryLevelPercent = level * 100 / scale
        }
        val status = intent.getIntExtra(BatteryManager.EXTRA_STATUS, -1)
        isCharging = status == BatteryManager.BATTERY_STATUS_CHARGING ||
            status == BatteryManager.BATTERY_STATUS_FULL
    }

    /**
     * Registers the battery/screen receiver and snapshots the current
     * state at once (sticky `BATTERY_CHANGED` + `PowerManager.isInteractive`).
     * Registered `RECEIVER_NOT_EXPORTED` (defect 10 lesson) — these are
     * system broadcasts, and no other app may spoof a pause/resume.
     */
    private fun registerGuardReceivers() {
        if (guardReceiverRegistered) return
        try {
            val powerManager = getSystemService(Context.POWER_SERVICE) as? PowerManager
            screenOn = powerManager?.isInteractive ?: true
            // Sticky read: the current level/charging state, immediately.
            registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
                ?.let { updateBatteryFromIntent(it) }
            val filter = IntentFilter().apply {
                addAction(Intent.ACTION_BATTERY_CHANGED)
                addAction(Intent.ACTION_BATTERY_LOW)
                addAction(Intent.ACTION_BATTERY_OKAY)
                addAction(Intent.ACTION_POWER_CONNECTED)
                addAction(Intent.ACTION_POWER_DISCONNECTED)
                addAction(Intent.ACTION_SCREEN_ON)
                addAction(Intent.ACTION_SCREEN_OFF)
            }
            ContextCompat.registerReceiver(
                this, guardReceiver, filter, ContextCompat.RECEIVER_NOT_EXPORTED,
            )
            guardReceiverRegistered = true
            // Anchor the duty cycle at the start of this listening stretch.
            dutyCycleAnchorMs = SystemClock.elapsedRealtime()
        } catch (e: Exception) {
            JarvisLog.e(TAG, "failed to register battery-guard receiver", e)
        }
    }

    private fun unregisterGuardReceivers() {
        if (!guardReceiverRegistered) return
        guardReceiverRegistered = false
        try {
            unregisterReceiver(guardReceiver)
        } catch (e: Exception) {
            JarvisLog.w(TAG, "battery-guard receiver was not registered", e)
        }
    }

    private fun startGuardTick() {
        mainHandler.removeCallbacks(guardRunnable)
        mainHandler.postDelayed(guardRunnable, GUARD_TICK_MS)
    }

    private fun stopGuardTick() {
        mainHandler.removeCallbacks(guardRunnable)
    }

    /** Foreground notification text: names the pause reason when paused. */
    private fun notificationText(): String =
        if (guardPaused) {
            "متوقف مؤقتاً — ${guardPauseReason?.labelAr() ?: "توفير البطارية"}"
        } else {
            "سامعك في الخلفية"
        }

    /** Rebuilds the foreground notification with the current guard state. */
    private fun updateForegroundNotification() {
        if (!foregroundStarted) return
        try {
            val notificationManager =
                getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            notificationManager.notify(NOTIFICATION_ID, buildNotification())
        } catch (e: Exception) {
            JarvisLog.e(TAG, "failed to update foreground notification", e)
        }
    }

    private fun acquireLock() {
        try {
            if ((wakeLock == null || wakeLock?.isHeld != true)) {
                val powerManager = getSystemService(Context.POWER_SERVICE) as? PowerManager
                if (powerManager != null) {
                    wakeLock = powerManager.newWakeLock(
                        PowerManager.PARTIAL_WAKE_LOCK,
                        "jarvis:voice",
                    )
                    wakeLock?.acquire(WAKE_LOCK_TIMEOUT_MS)
                }
            }
        } catch (e: Exception) {
            JarvisLog.e(TAG, "failed to acquire wake lock", e)
        }
    }

    private fun releaseLock() {
        try {
            if (wakeLock?.isHeld == true) {
                wakeLock?.release()
            }
        } catch (e: Exception) {
            JarvisLog.e(TAG, "failed to release wake lock", e)
        }
        wakeLock = null
    }

    private fun send(type: String, text: String) {
        try {
            val intent = Intent(BROADCAST).apply {
                setPackage(packageName)
                putExtra("type", type)
                putExtra("text", text)
            }
            sendBroadcast(intent)
        } catch (e: Exception) {
            JarvisLog.e(TAG, "failed to send broadcast type=$type", e)
        }
    }

    /** Builds the foreground notification (text reflects the guard state). */
    private fun buildNotification(): Notification {
        val pendingIntent = PendingIntent.getActivity(
            this,
            0,
            Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        return Notification.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_launcher)
            .setContentTitle("جارفيس شغال")
            .setContentText(notificationText())
            .setContentIntent(pendingIntent)
            .setOngoing(true)
            .build()
    }

    private fun startForegroundNotification() {
        try {
            val notificationManager =
                getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            notificationManager.createNotificationChannel(
                NotificationChannel(
                    CHANNEL_ID,
                    "Jarvis",
                    NotificationManager.IMPORTANCE_DEFAULT,
                ),
            )
            val notification = buildNotification()
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                startForeground(
                    NOTIFICATION_ID,
                    notification,
                    ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE,
                )
            } else {
                startForeground(NOTIFICATION_ID, notification)
            }
            foregroundStarted = true
        } catch (e: Exception) {
            JarvisLog.e(TAG, "failed to start foreground notification", e)
        }
    }

    private fun stopAll() {
        stopWake()
        stopGuardTick()
        unregisterGuardReceivers()
        liveSession?.let {
            try {
                it.stop()
            } catch (e: Exception) {
                JarvisLog.e(TAG, "failed to stop Live session", e)
            }
        }
        liveSession = null
        offlineSession?.let {
            try {
                it.stop()
            } catch (e: Exception) {
                JarvisLog.e(TAG, "failed to stop offline session", e)
            }
        }
        offlineSession = null
        releaseLock()
        foregroundStarted = false
        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf()
        send("stopped", "")
        send("status", "متوقف")
    }

    override fun onDestroy() {
        wakeEnabled = false
        stopAll()
        super.onDestroy()
    }
}
