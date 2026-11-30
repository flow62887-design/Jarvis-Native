package com.jarvisvoice.app.ui.theme

import androidx.compose.ui.graphics.Color

/**
 * ألوان جارفيس 5.0 — منقولة من هوية OrbView القديمة (زجاج داكن + سماوي).
 *
 * مرجع الألوان الأصلي (OrbView.java، قراءة فقط):
 * - الحلقة: rgb(127, 182, 217)
 * - الفقاعة/الموجة: rgb(168, 216, 234)
 * - التوهج: rgb(23, 50, 77)
 * - المايك: rgb(18, 41, 61)
 */
object JarvisColors {
    /** لون الحلقة في الأورب القديم. */
    val CyanRing = Color(0xFF7FB6D9)

    /** لون موجة الأورب. */
    val CyanWave = Color(0xFFA8D8EA)

    /** توهج الأورب. */
    val GlowNavy = Color(0xFF17324D)

    /** لون المايك الداكن في الأورب القديم. */
    val MicDark = Color(0xFF12293D)

    /** خلفية التطبيق — زجاج داكن. */
    val Background = Color(0xFF05080D)

    /** سطح البطاقات الزجاجي. */
    val Surface = Color(0xFF0E1620)

    /** سطح أفتح قليلاً (فقاعات جارفيس، حقول الإدخال). */
    val SurfaceHigh = Color(0xFF16222E)

    /** نص أساسي فاتح. */
    val TextPrimary = Color(0xFFDCE6EE)

    /** نص ثانوي. */
    val TextSecondary = Color(0xFF8FA3B3)

    /** حدود خفيفة. */
    val Line = Color(0xFF22303D)

    /** فقاعة المستخدم. */
    val UserBubble = Color(0xFF1B3A52)

    /** فقاعة جارفيس. */
    val JarvisBubble = Color(0xFF16222E)

    /** أخضر (جاهز/متصل). */
    val OkGreen = Color(0xFF4CAF7D)

    /** أصفر تحذيري. */
    val WarnAmber = Color(0xFFFFC94D)

    /** أحمر خطأ. */
    val ErrorRed = Color(0xFFFF6B5E)
}
