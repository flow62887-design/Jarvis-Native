# جارفيس 5.0 — تقرير المرحلة 2 (النقل لـ Kotlin + إصلاحات المجموعتين 1 و2)

> التاريخ: 2026-11-30. المرجع: `JARVIS-PLAN.md` + `~/workspace/jarvis/JARVIS-GAPS.md`.
> لم يُبنَ شيء محلياً (لا Java/Gradle هنا) — كل التحقق بالمراجعة فقط.

## النتيجة

- **36 ملف Kotlin** في `app/src/main/java/` (~8,200 سطر)، منقولة من Java 4.21.7.
- **44 اختبار `@Test`** في 8 ملفات (`app/src/test/java/`) — كلها منطق خالص يعمل على JVM بدون Android.
- **كل عيوب المجموعتين 1 و2 مُصلحة** (انظر الجدول أدناه). العيب 6 (الزراران الوهميان) زال مع الـ stub — لا أزرار وهمية في الواجهة الجديدة؛ والعيب 10 (الـ receiver المفتوح) تعليمته موثقة للمرحلة 3 لأن التسجيل كان في MainActivity القديمة.
- **المرجع لم يُمسّ**: `jarvis-src-4.21.7` و`jarvis-apk-4.21.7` بدون أي تعديل. لا كلمة سر ولا مفتاح ولا قيمة سرية في أي ملف (تم الفحص).
- **تكامل تم التحقق منه**: كل الملفات متوازنة الأقواس (فحص آلي)، لا `catch` فاضي، لا بقايا `anyReady()`/`memory.txt`/`setSoTimeout(0)`/`getActiveNetworkInfo()` في الكود الحي (فقط في التوثيق)، والـ `MemoryRepository` موصَّل من `VoiceService` للجلستين.

## خريطة الملفات

| الملف الجديد | الأصل | العيوب المُصلحة فيه |
|---|---|---|
| `util/JarvisLog.kt` | جديد | 14 (لوجز مركزي + ملف أخطاء محدود 64KB) |
| `security/SecureKeyStore.kt` | جديد | 9 (مفتاح مشفر فقط) |
| `memory/MemoryStore.kt` + `memory/MemorySummarizer.kt` | جديد | 7 (ذاكرة Room منظمة، Live/أوفلاين منفصلان) |
| `moonshine/*.kt` (9 ملفات) | `ai/moonshine/voice/*.java` | نقل حرفي — توقيعات JNI متطابقة (43 دالة + 17 ثابت) |
| `device/DeviceActions.kt` | `DeviceActions.java` | 1 (كشاف بإذن)، 2 (يوم الأسبوع)، 3 (اتصال حقيقي)، 4 (Settings Panels)، 20 (منبه مؤكد) |
| `device/AppResolver.kt` + `device/AliasStore.kt` + `device/ArabicText.kt` | الأصل + جديد | 28 (تنظيف aliases الاختبارية) |
| `device/SpeakerDsp.kt` | `SpeakerDsp.java` | نقل مباشر |
| `util/AudioFocusHelper.kt` | جديد | 23 (AudioFocus) |
| `offline/OfflineStt.kt` | `OfflineStt.java` | 5 (فحص جاهزية حقيقي) |
| `offline/OfflineSession.kt` | `OfflineSession.java` | 15 (حذف مسار SpeechRecognizer)، 21 (تدوير السجل)، 23، 7 |
| `offline/CommandRouter.kt` | `CommandRouter.java` | 25 (تأكيد للحساس فقط)، 26-جزئي (لا حد 12 كلمة، نفي ضيق) |
| `voice/WakeWord.kt` + `voice/SpeechGate.kt` | الأصل | نقل مباشر |
| `live/WsClient.kt` | `WsClient.java` | 12 (timeout + ping كل 20 ثانية)، 15 (حذف الميت) |
| `live/LiveSession.kt` + `live/SystemPromptBuilder.kt` + `live/UsageTracker.kt` | `LiveSession.java` + جديد | 8 (شخصية + بلوك أمان ثابت)، 9 (حذف استراتيجية الـ URL)، 19 (عدّ التوكنات + حد)، 7 |
| `service/VoiceService.kt` + `service/BootReceiver.kt` + `service/RestartBackoff.kt` | `VoiceService.java` + جديد | 11 (استئناف بعد البوت/القتل)، 22 (NetworkCapabilities، fail-closed) |
| `service/JarvisAccessibilityService.kt` | الأصل | نقل مباشر (+ meta-data في الـ manifest كانت ناقصة — أُضيفت) |
| `diag/DiagnosticRunner.kt` | `DiagnosticRunner.java` | 27 (قياس سرعة STT حقيقي)، 15 |
| `voice/SpeakerLock.kt` | `SpeakerLock.java` | 13-أساسي (بصمة مشفرة + gate على دخول Live) |
| `MainActivity.kt` (stub) + `JarvisApp.kt` | — | كما هي (الـ stub) + سطر `JarvisLog.init` فقط |

## الاختبارات (44)

| الملف | العدد | يغطي |
|---|---|---|
| `memory/MemorySummarizerTest.kt` | 5 | تلخيص فارغ/وحيد/كبير/طويل/ترتيب |
| `device/WeekdayTest.kt` | 8 | الأيام السبعة + الترتيب + حدود |
| `device/CallRoutingTest.kt` | 5 | اتصال مباشر/إذن/رفض/غير موجود |
| `offline/OfflineReadinessTest.kt` | 4 | جاهز/ملف ناقص/الكل ناقص/مطابقة الأصول |
| `offline/LogRotationTest.kt` | 4 | 1005→1000 سطر، حدود مخصصة |
| `offline/RouterLimitsTest.kt` | 10 | 20 كلمة، نفي أول/وسط الجملة، تأكيد |
| `live/PersonaSafetyTest.kt` | 4 | شخصية فارغة/عدائية، ترتيب البلوك |
| `service/RestartBackoffTest.kt` | 4 | 1ث، مضاعفة، سقف 30ث |
| **المجموع** | **44** | — |

## إصلاحات التكامل التي عملها المنسق بعد تقارير العمّال

1. **توصيل الذاكرة**: `VoiceService` كان لا يمرّر `MemoryRepository` للجلستين (فكانتا تعملان بصمت بدون تخزين). أُضيف `lazy MemoryRepository` في الخدمة ويُمرَّر لـ `LiveSession` و`OfflineSession`.
2. **manifest**: أُضيف `<meta-data android:name="android.accessibilityservice" ...>` المفقود — بدونه `readScreen`/`tapOn` تفشل (الإعدادات الافتراضية لا تسمح بقراءة المحتوى).
3. **توحيد `norm`**: `CommandRouter.norm` كان نسخة مكررة من `ArabicText.norm` — صار يفوّض إليه (نفس المنطق حرفياً). `DeviceActions.normalizeArabic` مختلف (لا يحوّل الأرقام) فبقي مستقلاً.

## ما زال يحتاج تأكيد CI/جهاز (لم يُبنَ شيء)

- تجميع Gradle + تشغيل `testDebugUnitTest` (الاختبارات الـ 44).
- KSP: توليد كود Room (DAO/Database).
- `EncryptedSharedPreferences`/`MasterKey`/`EncryptedFile` مع security-crypto 1.1.0-alpha07.
- ربط JNI للـ `object JNI` مع `libmoonshine-jni.so` (الأسماء متطابقة — الإثبات على جهاز).
- `BootReceiver` يبدأ foreground service من `BOOT_COMPLETED` على أندرويد 12+.
- `resolveActivity` للمنبه على API 30+ قد يحتاج `<queries>` في الـ manifest (ملاحظة عامل الجهاز).
- مسار ترحيل بصمة صوت نصية قديمة إلى مشفرة.

## المتبقي للمرحلة 3

- **العيب 16**: تفكيك MainActivity — شاشة محادثة + إعدادات + تشخيصات بـ Compose + MVVM، والأورب الحي من `SpeechGate.lastRms`.
- **العيب 13 الكامل**: إلغاء/تقصير نافذة الـ 20 ثانية، قبول الأوامر القصيرة، gate لكل فعل حساس في Live.
- **العيب 18**: البطارية — keyword spotter خفيف أو duty cycling + ساعات هدوء.
- **العيب 24**: صوت جارفيس مميز أوفلاين (TTS بتاع Moonshine في الـ JNI).
- **العيب 26 الكامل**: راوتر أكبر — تذكير حقيقي، بحث حقيقي، إرسال رسائل.
- **العيب 6/10 النهائي**: الزراران الوهميان لا يعودان؛ تسجيل الـ receiver بـ `RECEIVER_NOT_EXPORTED` في الواجهة الجديدة.
- **المفتاح المشترك**: `VoiceService.KEY_ALWAYS_LISTENING = "alwaysListening"` في ملف prefs `"jarvis"` — واجهة الإعدادات في المرحلة 3 تقرأ/تكتب نفس المفتاح.
- **المرحلة 4**: ريبو GitHub + workflows (build/emulator/make-keystore) + أول بناء أخضر + APK تجريبي.
