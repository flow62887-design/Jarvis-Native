package com.jarvisvoice.app.ui

import android.content.Context
import android.content.SharedPreferences
import com.jarvisvoice.app.service.VoiceService

/**
 * مفاتيح الإعدادات — نقطة واحدة لكل مفاتيح prefs التي تقرأها/تكتبها الواجهة.
 *
 * القاعدة: لا يُكتب اسم مفتاح نصاً في أي شاشة؛ الكل يمر من هنا.
 * المفاتيح المشتركة مع الخدمة مأخوذة من [VoiceService] نفسه لا من نسخة
 * مكررة، حتى لا ينشطر المفتاح بصمت لو تغيّر هناك.
 */
object JarvisPrefs {

    /** ملف الإعدادات العادي (غير السرّي) — نفسه في VoiceService. */
    const val PREFS_NAME: String = VoiceService.PREFS_NAME // "jarvis"

    /** الاستماع الدائم — مشترك مع VoiceService وBootReceiver. */
    const val KEY_ALWAYS_LISTENING: String = VoiceService.KEY_ALWAYS_LISTENING // "alwaysListening"

    /** وضع المحرك: "offline" | "auto" | "online" — مشترك مع VoiceService. */
    const val KEY_ENGINE_MODE: String = VoiceService.KEY_ENGINE_MODE // "engineMode"

    /** صوت Gemini Live — مشترك مع VoiceService. */
    const val KEY_VOICE: String = VoiceService.KEY_VOICE // "voice"

    /** نص الشخصية المخصصة — يقرأه LiveSession.readPersona. */
    const val KEY_PERSONA = "persona"

    /** SpeakerLock مفعّل — يقرأه SpeakerLock.enabled. */
    const val KEY_SPK_LOCK = "spkLock"

    /** حساسية SpeakerLock (فهرس 0..2) — يقرأه SpeakerLock.threshold. */
    const val KEY_SPK_SENS = "spkSens"

    // --- مفاتيح البطارية/ساعات الهدوء (عيب 18) ---
    // السلوك خلف هذه المفاتيح يملكه عامل آخر؛ الواجهة تقرأ/تكتب فقط.
    /** ساعات الهدوء مفعّلة. */
    const val KEY_QUIET_HOURS_ENABLED = "quietHoursEnabled"

    /** بداية ساعات الهدوء (ساعة 0..23). */
    const val KEY_QUIET_START = "quietStart"

    /** نهاية ساعات الهدوء (ساعة 0..23). */
    const val KEY_QUIET_END = "quietEnd"

    /** إيقاف الاستماع عند البطارية المنخفضة. */
    const val KEY_STOP_ON_LOW_BATTERY = "stopOnLowBattery"

    /** الاستماع فقط والشاشة مضاءة. */
    const val KEY_LISTEN_SCREEN_ON_ONLY = "listenScreenOnOnly"

    /** تفعيل دورة العمل (duty cycling). */
    const val KEY_DUTY_CYCLE_ENABLED = "dutyCycleEnabled"

    fun prefs(context: Context): SharedPreferences =
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    fun getBoolean(context: Context, key: String, default: Boolean): Boolean =
        prefs(context).getBoolean(key, default)

    fun putBoolean(context: Context, key: String, value: Boolean) {
        prefs(context).edit().putBoolean(key, value).apply()
    }

    fun getInt(context: Context, key: String, default: Int): Int =
        prefs(context).getInt(key, default)

    fun putInt(context: Context, key: String, value: Int) {
        prefs(context).edit().putInt(key, value).apply()
    }

    fun getString(context: Context, key: String, default: String): String =
        prefs(context).getString(key, default) ?: default

    fun putString(context: Context, key: String, value: String) {
        prefs(context).edit().putString(key, value).apply()
    }
}
