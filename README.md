# JarvisVoice 5.0

تحديث جارفيس الكامل: إصلاح كل العيوب الـ 28 + Kotlin + Jetpack Compose + Gradle.

الخطة الكاملة: `JARVIS-PLAN.md`.

## الحالة

- **المراحل 1–3: تم** — الخطة والهيكل، الإصلاحات، والتحديث (53 ملف Kotlin، 177 اختبار JUnit).
- **المرحلة 4 (البناء): الـ workflows + دليل البناء جاهزان** — `.github/workflows/` (build/emulator/make-keystore) + `BUILD-GUIDE.md`. فاضل: إنشاء ريبو **Jarvis-Native** على GitHub (خاص)، رفع الشجرة، أول بناء أخضر، APK تجريبي.

## البناء

لا بناء محلي ممكن على جهاز التطوير (لا Java/Android SDK) — البناء عبر GitHub Actions فقط.

## الأمان

- لا كلمات سر ولا مفاتيح API في هذا الريبو أبداً.
- مفتاح Gemini يدخله المستخدم داخل التطبيق ويُخزَّن مشفراً فقط.
- توقيع النشر عبر GitHub secrets (`KEYSTORE_B64` / `KEYSTORE_PASS` / `KEY_ALIAS` / `KEY_PASS`) بعد توليد keystore جديد.
