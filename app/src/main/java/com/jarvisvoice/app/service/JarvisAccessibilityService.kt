package com.jarvisvoice.app.service

import android.accessibilityservice.AccessibilityService
import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import com.jarvisvoice.app.device.DeviceActions
import com.jarvisvoice.app.util.JarvisLog
import java.util.Locale

/**
 * JarvisVoice 5.0 — accessibility service (straight port of
 * `JarvisAccessibilityService.java`, behaviour unchanged).
 *
 * Only reads the screen / taps / types when the user enabled "التحكم في
 * الشاشة" (`accessControl` pref) and the service is actually connected.
 * Password fields and anything that looks like payment data are never read
 * or written; a screen containing a long digit run (12–19 digits) is
 * refused outright.
 *
 * Config lives in `res/xml/accessibility_service_config.xml` (referenced
 * from the manifest via the `android.accessibilityservice` meta-data).
 * NOTE (found during the port): the manifest in this tree declares the
 * service but currently has NO `<meta-data android:name=
 * "android.accessibilityservice" ...>` element, and the config file was a
 * compiled binary XML left over from the APK decompile — see the report.
 * Without the meta-data the system applies default config, which does not
 * set `canRetrieveWindowContent`, so `readScreen` would fail.
 */
class JarvisAccessibilityService : AccessibilityService() {

    companion object {
        private const val TAG = "JarvisAccessibilityService"

        /** Latest connected instance, or `null` when the service is off. */
        @Volatile
        var instance: JarvisAccessibilityService? = null
            private set

        private const val MAX_TEXT_CHARS = 1200
        private const val MAX_COLLECT_CHARS = 1400
        private const val MAX_DEPTH = 40

        private fun enabled(context: Context): Boolean {
            return try {
                instance != null &&
                    context.getSharedPreferences("jarvis", Context.MODE_PRIVATE)
                        .getBoolean("accessControl", false)
            } catch (e: Exception) {
                JarvisLog.e(TAG, "failed to read accessControl preference", e)
                false
            }
        }

        private fun off(): String =
            "خدمة الوصول مش مفعّلة — من تطبيق جارفيس: شغّل مفتاح «التحكم في الشاشة» وافتح «إعدادات الوصول» وفعّل JarvisVoice"

        /** Reads the visible screen text (max [MAX_TEXT_CHARS] chars). */
        internal fun readScreen(context: Context): String {
            if (!enabled(context)) {
                return off()
            }
            val service = instance ?: return off()
            val root = try {
                service.rootInActiveWindow
            } catch (e: Exception) {
                JarvisLog.e(TAG, "failed to get root window", e)
                null
            } ?: return "مش قادر أقرا الشاشة دلوقتي"
            return try {
                val sb = StringBuilder()
                collect(root, sb, 0)
                val text = sb.toString().trim()
                when {
                    text.isEmpty() -> "الشاشة مش فيها نص مقروء"
                    text.matches(Regex("(?s).*(?:[0-9٠-٩][ -]?){12,19}.*")) ->
                        "مش هقرا الشاشة دي عشان ممكن يكون فيها بيانات دفع أو أرقام خاصة"
                    text.length > MAX_TEXT_CHARS -> text.substring(0, MAX_TEXT_CHARS)
                    else -> text
                }
            } finally {
                try {
                    root.recycle()
                } catch (e: Exception) {
                    JarvisLog.e(TAG, "failed to recycle root node", e)
                }
            }
        }

        private fun collect(node: AccessibilityNodeInfo?, sb: StringBuilder, depth: Int) {
            if (node == null || sb.length > MAX_COLLECT_CHARS || depth > MAX_DEPTH ||
                sensitive(node)
            ) {
                return
            }
            if (!sensitive(node)) {
                val text = node.text
                val description = node.contentDescription
                if (text != null && text.toString().trim().isNotEmpty()) {
                    sb.append(text.toString().trim()).append(" | ")
                } else if (description != null && description.toString().trim().isNotEmpty()) {
                    sb.append("[").append(description.toString().trim()).append("] | ")
                }
            }
            for (i in 0 until node.childCount) {
                val child = try {
                    node.getChild(i)
                } catch (e: Exception) {
                    JarvisLog.e(TAG, "failed to get child node $i", e)
                    null
                } ?: continue
                try {
                    collect(child, sb, depth + 1)
                } finally {
                    try {
                        child.recycle()
                    } catch (e: Exception) {
                        JarvisLog.e(TAG, "failed to recycle child node", e)
                    }
                }
            }
        }

        /** Taps the first clickable node whose text matches [query]. */
        internal fun tapOn(context: Context, query: String): String {
            if (!enabled(context)) {
                return off()
            }
            val service = instance ?: return off()
            val root = try {
                service.rootInActiveWindow
            } catch (e: Exception) {
                JarvisLog.e(TAG, "failed to get root window", e)
                null
            } ?: return "مش قادر أوصل للشاشة"
            return try {
                val normalized = DeviceActions.normalizeArabic(query)
                if (normalized.isEmpty()) {
                    return "قول أنهي زرار أو نص عايز تدوس عليه"
                }
                var clickable: AccessibilityNodeInfo? = findByText(root, normalized)
                if (clickable == null) {
                    return "مش لاقي «$query» على الشاشة"
                }
                while (clickable?.isClickable == false) {
                    clickable = clickable?.parent
                }
                val clicked = clickable?.isClickable == true &&
                    try {
                        clickable.performAction(AccessibilityNodeInfo.ACTION_CLICK)
                    } catch (e: Exception) {
                        JarvisLog.e(TAG, "tap action failed", e)
                        false
                    }
                if (clicked) "دست على «$query»" else "لقيت «$query» بس مش قابل للدوس"
            } finally {
                try {
                    root.recycle()
                } catch (e: Exception) {
                    JarvisLog.e(TAG, "failed to recycle root node", e)
                }
            }
        }

        private fun findByText(
            node: AccessibilityNodeInfo?,
            query: String,
        ): AccessibilityNodeInfo? {
            if (node == null) {
                return null
            }
            val text = node.text
            val description = node.contentDescription
            if ((text != null && DeviceActions.normalizeArabic(text.toString()).contains(query)) ||
                (description != null &&
                    DeviceActions.normalizeArabic(description.toString()).contains(query))
            ) {
                return node
            }
            for (i in 0 until node.childCount) {
                val child = try {
                    node.getChild(i)
                } catch (e: Exception) {
                    JarvisLog.e(TAG, "failed to get child node $i", e)
                    null
                } ?: continue
                val found = findByText(child, query)
                if (found != null) {
                    return found
                }
                try {
                    child.recycle()
                } catch (e: Exception) {
                    JarvisLog.e(TAG, "failed to recycle child node", e)
                }
            }
            return null
        }

        /** Types [text] into the focused (or first) editable field. */
        internal fun typeText(context: Context, text: String): String {
            if (!enabled(context)) {
                return off()
            }
            val service = instance ?: return off()
            val root = try {
                service.rootInActiveWindow
            } catch (e: Exception) {
                JarvisLog.e(TAG, "failed to get root window", e)
                null
            } ?: return "مش قادر أوصل للشاشة"
            return try {
                val editable = findEditable(root, true) ?: findEditable(root, false)
                if (editable == null) {
                    return "مفيش خانة كتابة مفتوحة — افتح الخانة الأول وبعدين قول أكتب"
                }
                if (sensitive(editable)) {
                    return "ممنوع أقرا أو أكتب في خانات الباسورد"
                }
                val args = Bundle().apply {
                    putCharSequence(
                        AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE,
                        text,
                    )
                }
                val done = try {
                    editable.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, args)
                } catch (e: Exception) {
                    JarvisLog.e(TAG, "set-text action failed", e)
                    false
                }
                if (done) "كتبت النص في الخانة" else "مش قادر أكتب في الخانة دي"
            } finally {
                try {
                    root.recycle()
                } catch (e: Exception) {
                    JarvisLog.e(TAG, "failed to recycle root node", e)
                }
            }
        }

        private fun sensitive(node: AccessibilityNodeInfo?): Boolean {
            if (node == null || node.isPassword) {
                return true
            }
            val haystack = (
                node.viewIdResourceName.toString() + " " +
                    node.contentDescription.toString() + " " +
                    node.hintText.toString()
                ).lowercase(Locale.ROOT)
            return haystack.matches(
                Regex(".*(?:password|passcode|card.?number|credit.?card|cvv|cvc|pin.?code|باسورد|كلمة المرور|رقم البطاقة|رمز الامان|رمز الأمان).*"),
            )
        }

        private fun findEditable(
            node: AccessibilityNodeInfo?,
            focusedOnly: Boolean,
        ): AccessibilityNodeInfo? {
            if (node == null) {
                return null
            }
            if (node.isEditable && (!focusedOnly || node.isFocused)) {
                return node
            }
            for (i in 0 until node.childCount) {
                val child = try {
                    node.getChild(i)
                } catch (e: Exception) {
                    JarvisLog.e(TAG, "failed to get child node $i", e)
                    null
                } ?: continue
                val found = findEditable(child, focusedOnly)
                if (found != null) {
                    return found
                }
                try {
                    child.recycle()
                } catch (e: Exception) {
                    JarvisLog.e(TAG, "failed to recycle child node", e)
                }
            }
            return null
        }

        /** Back / home / recents / notifications / screenshot. */
        internal fun globalAction(context: Context, command: String): String {
            if (!enabled(context)) {
                return off()
            }
            val service = instance ?: return off()
            val normalized = DeviceActions.normalizeArabic(command)
            val action = when {
                normalized.contains("back") || normalized.contains("رجوع") ||
                    normalized.contains("ورا") || normalized.contains("ارجع") ->
                    AccessibilityService.GLOBAL_ACTION_BACK
                normalized.contains("home") || normalized.contains("رييسيه") ||
                    normalized.contains("الرئيسية") -> AccessibilityService.GLOBAL_ACTION_HOME
                normalized.contains("recent") || normalized.contains("حديث") ||
                    normalized.contains("المفتوح") -> AccessibilityService.GLOBAL_ACTION_RECENTS
                normalized.contains("notif") || normalized.contains("اشعارات") ||
                    normalized.contains("إشعارات") -> AccessibilityService.GLOBAL_ACTION_NOTIFICATIONS
                normalized.contains("screenshot") || normalized.contains("سكرين") ||
                    normalized.contains("لقطه") || normalized.contains("لقطة") ->
                    AccessibilityService.GLOBAL_ACTION_TAKE_SCREENSHOT
                else -> return "أمر غير معروف: $command (المتاح: رجوع، الرئيسية، التطبيقات المفتوحة، الإشعارات)"
            }
            val done = try {
                service.performGlobalAction(action)
            } catch (e: Exception) {
                JarvisLog.e(TAG, "global action failed: $command", e)
                false
            }
            return if (done) "تم" else "مش قادر أنفّذ $command"
        }

        /** Scrolls the first scrollable node up or down. */
        internal fun scroll(context: Context, command: String): String {
            if (!enabled(context)) {
                return off()
            }
            val service = instance ?: return off()
            val root = try {
                service.rootInActiveWindow
            } catch (e: Exception) {
                JarvisLog.e(TAG, "failed to get root window", e)
                null
            } ?: return "مش قادر أوصل للشاشة"
            return try {
                val scrollable = findScrollable(root)
                    ?: return "مفيش حاجة تتحرك على الشاشة"
                val normalized = DeviceActions.normalizeArabic(command)
                val scrollAction = if (normalized.contains("up") ||
                    normalized.contains("فوق") || normalized.contains("طلع")
                ) {
                    AccessibilityNodeInfo.ACTION_SCROLL_BACKWARD
                } else {
                    AccessibilityNodeInfo.ACTION_SCROLL_FORWARD
                }
                val done = try {
                    scrollable.performAction(scrollAction)
                } catch (e: Exception) {
                    JarvisLog.e(TAG, "scroll action failed", e)
                    false
                }
                if (done) "تم" else "مش قادر أعمل سكرول"
            } finally {
                try {
                    root.recycle()
                } catch (e: Exception) {
                    JarvisLog.e(TAG, "failed to recycle root node", e)
                }
            }
        }

        private fun findScrollable(node: AccessibilityNodeInfo?): AccessibilityNodeInfo? {
            if (node == null) {
                return null
            }
            if (node.isScrollable) {
                return node
            }
            for (i in 0 until node.childCount) {
                val child = try {
                    node.getChild(i)
                } catch (e: Exception) {
                    JarvisLog.e(TAG, "failed to get child node $i", e)
                    null
                } ?: continue
                val found = findScrollable(child)
                if (found != null) {
                    return found
                }
                try {
                    child.recycle()
                } catch (e: Exception) {
                    JarvisLog.e(TAG, "failed to recycle child node", e)
                }
            }
            return null
        }
    }

    override fun onServiceConnected() {
        super.onServiceConnected()
        instance = this
        JarvisLog.i(TAG, "accessibility service connected")
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        // Intentionally empty: the service is used on demand (read/tap/type),
        // it does not react to accessibility events.
    }

    override fun onInterrupt() {
        // Nothing to interrupt: no ongoing feedback is produced.
    }

    override fun onDestroy() {
        instance = null
        JarvisLog.i(TAG, "accessibility service destroyed")
        super.onDestroy()
    }

    override fun onUnbind(intent: Intent?): Boolean {
        instance = null
        return super.onUnbind(intent)
    }
}
