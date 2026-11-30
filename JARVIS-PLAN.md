# جارفيس 5.0 — خطة التحديث والإصلاح

> المرجع: `~/workspace/jarvis/JARVIS-AUDIT.md` + `~/workspace/jarvis/JARVIS-GAPS.md`
> السورس المرجعي (قراءة فقط، لا يُعدَّل أبداً): `~/workspace/jarvis/jarvis-src-4.21.7`
> المكتبات/الموديلات المستخرجة من APK 4.21.7: `~/workspace/jarvis/jarvis-apk-4.21.7`
> المشروع الجديد: `~/workspace/jarvis-native/` (هذا المجلد)

## الخلاصة

جارفيس نيتف أصلاً (Java + Views، بلا WebView)، فالمهمة ليست "تحويلاً" بل شيئان معاً — حسب اختيار المستخدم (2026-11-30):
1. **إصلاح كل العيوب الـ 28** في `JARVIS-GAPS.md` (بند أ).
2. **تحديث كامل**: Kotlin + Jetpack Compose + Gradle + GitHub Actions CI.

الإصدار الجديد: **5.0.0** (versionCode 50) — بعد 4.21.7 (versionCode 49).
الحزمة: `com.jarvisvoice.app` (بلا تغيير — عشان التحديث يركّب فوق النسخة الحالية).
minSdk 26، targetSdk 35، compileSdk 35.

## ما الذي يبقى (قلب التطبيق)

- **Live**: محادثة صوتية حية مع Gemini Live API عبر WebSocket (`BidiGenerateContent`). المفتاح يدخله المستخدم داخل التطبيق (لا يُكتب في الكود أبداً).
- **Offline**: تعرّف صوت عربي على الجهاز بموديل Moonshine عبر ONNX Runtime + JNI.
- **SpeakerLock**: تحقق من هوية المتكلم بموديل WeSpeaker CAM++.
- **كلمة الإيقاظ**: "جارفيس" (مع تصحيح سوء السماع: جوردس، جارفس، جاروس...).
- **أوامر الجهاز بالعربي**: اتصال، مؤقت، منبه، كشاف، تشغيل/كتم، سطوع، فتح تطبيقات/إعدادات، واي فاي/بلوتوث، صوت، وقت/تاريخ.
- **خدمة Accessibility** + خدمة صوتية foreground + واجهة Orb.
- المكتبات الأصلية والموديلات (من APK 4.21.7، محفوظة في `app/src/main/jniLibs` و`app/src/main/assets`).

## ما الذي يتغيّر

| المجال | قبل | بعد |
|---|---|---|
| اللغة | Java 8 | Kotlin 2.1 |
| الواجهة | Views برمجية (MainActivity مونوليث 1,916 سطر) | Jetpack Compose + MVVM |
| البناء | `build.sh` يدوي (javac + D8) | Gradle Kotlin DSL + GitHub Actions |
| التخزين | SharedPreferences نص عادي + `memory.txt` خام | EncryptedSharedPreferences + Room (ذاكرة منظمة) |
| الاختبارات | لا شيء (أدوات ديسكتوب للراوتر فقط) | JUnit على المنطق المُصلح |
| التوقيع | keystore محلي | GitHub secrets (انظر "الأمان" أدناه) |

## خريطة الملفات: قديم ← جديد

| ملف Java قديم | مكانه الجديد (Kotlin) | ملاحظات |
|---|---|---|
| `MainActivity.java` | `ui/MainActivity.kt` + `ui/screens/*` + `ui/Orb.kt` | يتفكك: شاشة محادثة + إعدادات + تشخيصات؛ الأورب يقرأ مستوى المايك فعلاً |
| `VoiceService.java` | `service/VoiceService.kt` + `service/BootReceiver.kt` | استئناف بعد البوت/القتل (عيب 11) |
| `LiveSession.java` | `live/LiveSession.kt` + `live/WsClient.kt` | heartbeat + مهلة قراءة (عيب 12)، شخصية + بلوك أمان ثابت (عيب 8)، تتبع توكنات (عيب 19) |
| `OfflineSession.java` + `OfflineStt.java` | `offline/OfflineSession.kt` + `offline/OfflineStt.kt` | فحص جاهزية حقيقي (عيب 5)، AudioFocus (عيب 23) |
| `CommandRouter.java` | `offline/CommandRouter.kt` | إزالة حد الـ 12 كلمة والنفي الشامل، تأكيد للحساس فقط (عيوب 25، 26) |
| `DeviceActions.java` | `device/DeviceActions.kt` | الكشاف (عيب 1)، يوم الأسبوع (عيب 2)، اتصال فعلي (عيب 3)، واي فاي/سطوع (عيب 4)، منبه مؤكد (عيب 20) |
| `SpeakerLock.java` + `SpeakerLockUi.java` | `voice/SpeakerLock.kt` + `voice/SpeakerLockUi.kt` (Compose) | Gate على Live أيضاً، بصمة مشفرة، إصلاح نافذة الـ 20 ثانية (عيب 13) |
| `WakeWord.java` + `SpeechGate.java` | `voice/WakeWord.kt` + `voice/SpeechGate.kt` | كما هي + موجة صوت حية في الأورب |
| `WsClient.java` | `live/WsClient.kt` | ping دوري + timeout |
| `JarvisAccessibilityService.java` | `service/JarvisAccessibilityService.kt` | كما هي |
| `DiagnosticRunner.java` | `diag/DiagnosticRunner.kt` | قياس سرعة STT حقيقي (عيب 27)، حذف الدوال الميتة |
| `AppResolver.java` + `AliasStore.java` | `device/AppResolver.kt` + `device/AliasStore.kt` | تنظيف aliases الاختبارية (عيب 28) |
| `OrbView.java` | `ui/Orb.kt` (Compose) | موجة صوت حية من `SpeechGate.lastRms` (فجوة ب-6) |
| `AppState.java` | يُحذف | boolean واحد — يُدمج في StateFlow |
| `ai/moonshine/voice/*.java` (9 ملفات) | `moonshine/*.kt` | تحويل مباشر، نفس توقيعات JNI |
| `memory.txt` | `memory/MemoryStore.kt` (Room) | حقائق منظمة + تلخيص دوري (عيب 7) |
| جديد | `memory/ProactiveEngine.kt` (WorkManager) | روتينات استباقية — المرحلة الأخيرة (فجوة ب-1) |

## العيوب الـ 28 — خطة الإصلاح

**المجموعة 1 — إصلاحات سريعة (سطر/إذن):** 1 (إذن CAMERA في الـ manifest + طلبه وقت الاستخدام)، 2 (`(DAY_OF_WEEK-1)%7`)، 6 (حذف الزرارين الوهميين أو تنفيذ منطقهم)، 10 (`RECEIVER_NOT_EXPORTED`)، 15 (حذف الكود الميت)، 21 (تدوير `command_log.txt` بحد أقصى)، 22 (targetSdk 35 + `NetworkCapabilities` بدل `getActiveNetworkInfo`)، 23 (AudioFocus)، 28 (تنظيف `BUILTIN_ALIASES`).

**المجموعة 2 — إصلاحات متوسطة:** 3 (ACTION_CALL + إذن CALL_PHONE + query واحدة بفلتر)، 4 (Settings Panel للواي فاي/البلوتوث + `panel="display"` للسطوع)، 5 (فحص حقيقي لوجود ملفات الموديل + رسالة واضحة)، 7 (ذاكرة Room: حقائق + تلخيص، فصل Live عن أوفلاين)، 8 (دمج الشخصية مع بلوك أمان ثابت لا يُستبدل)، 9 (EncryptedSharedPreferences + استثناء من الـ backup + إلغاء استراتيجية الـ URL)، 11 (BOOT_COMPLETED receiver + استعادة الحالة بدل `stopSelf`)، 12 (heartbeat/ping دوري + مهلة قراءة)، 14 (لوجز مركزي + تقارير أخطاء بدل `catch` فاضي)، 19 (عدّ التوكنات من `usageMetadata` + حد استهلاك + عدم إرسال قائمة التطبيقات الكاملة)، 20 (تأكيد تنفيذ المنبه/المؤقت أو fallback)، 25 (تأكيد للحساس فقط)، 27 (قياس سرعة STT فعلي).

**المجموعة 3 — إصلاحات كبيرة:** 13 (SpeakerLock: gate على Live، إلغاء النافذة المفتوحة أو تقصيرها، بصمة مشفرة، قبول الأوامر القصيرة)، 16 (تفكيك MainActivity — هو قلب التحديث)، 17 (Gradle + CI + اختبارات — هذه الخطة)، 18 (بطارية: keyword spotter خفيف أو duty cycling + ساعات هدوء + إيقاف عند البطارية المنخفضة)، 24 (صوت جارفيس مميز أوفلاين عبر TTS بتاع Moonshine الموجود في الـ JNI وغير مستخدم)، 26 (راوتر أوفلاين أكبر: إزالة حد الـ 12 كلمة، نفي ذكي، تذكير حقيقي، بحث حقيقي).

**المجموعة 4 — فجوات آيرون مان (بعد التحديث، بموافقة المستخدم):** ب-1 استباقية (روتين صباحي/تذكير مواعيد)، ب-2 ذاكرة عميقة، ب-3 بيت ذكي/تعدد أجهزة (قرار منتج)، ب-4 عقل أوفلاين، ب-5 محرك شخصية، ب-6 واجهة جارفيس (أورب حي + widget + شاشة قفل)، ب-7 رؤية بالكاميرا، ب-8 بحث/طقس/أخبار، ب-9 مهام متعددة الخطوات، ب-10 حساب/خدمة (قرار منتج/تكلفة).

## الأمان — قواعد صارمة

- **لا كلمات سر ولا مفاتيح API في الكود أو الوثائق أو الشات أبداً.** مفتاح Gemini يدخله المستخدم في التطبيق ويُخزَّن في EncryptedSharedPreferences فقط.
- كلمة سر الـ keystore القديمة (كانت مكتوبة نصاً في `build.sh`) **لا تُستخدم ولا تُنسخ ولا تُقتبس في أي مكان**. التوقيع للنشر يتم عبر GitHub secrets فقط: `KEYSTORE_B64` / `KEYSTORE_PASS` / `KEY_ALIAS` / `KEY_PASS` — والقيم تُضاف من المستخدم نفسه في إعدادات الريبو، بعد توليد keystore جديد عبر workflow مخصص (مثل سرّنا).
- الـ Broadcast receiver يُسجَّل `RECEIVER_NOT_EXPORTED`.
- بصمة الصوت تُخزَّن مشفرة.
- سجل الأوامر يُدوَّر بحد أقصى ولا يُرفع لأي مكان.

## البناء والاختبار

- لا Java/Android SDK على جهاز التطوير هنا — **لا بناء ولا اختبار محلي ممكن**؛ البناء عبر GitHub Actions فقط (مثل سرّنا).
- Workflows: `build.yml` (assemble debug + unit tests)، `emulator-test.yml` (smoke على API 29–36)، `make-keystore.yml` (توليد keystore جديد).
- اختبارات JUnit للمنطق المُصلح: يوم الأسبوع، توجيه الاتصال، دمج الشخصية مع بلوك الأمان، فحص جاهزية الأوفلاين، تدوير السجل، حدود الراوتر.

## المراحل

1. **الخطة + الهيكل** (هذا الملف + Gradle skeleton) — تم.
2. **الإصلاحات** — المجموعات 1–2 أولاً، ثم 3. **تم (2026-11-30):** كل سورس Java اتنقل لـ Kotlin (36 ملف، ~8,200 سطر) + إصلاحات المجموعتين 1 و2 + 44 اختبار JUnit. التفاصيل في `PHASE2-REPORT.md`.
3. **التحديث** — Kotlin + Compose + MVVM + Room. **تم (2026-11-30):** الواجهة كاملة بـ Compose (عيب 16) + إعادة عمل SpeakerLock (عيب 13) + البطارية (عيب 18) + صوت جارفيس الأوفلاين (عيب 24 — الـ wrapper جاهز لكن لا موديل TTS في الأصول) + توسعة الراوتر الكاملة (عيب 26) + `RECEIVER_NOT_EXPORTED` (عيب 10). صار المشروع 53 ملف Kotlin (~14,000 سطر) + 177 اختبار JUnit. التفاصيل في `PHASE3-REPORT.md`.
4. **البناء** — ريبو GitHub + workflows + أول بناء أخضر + APK تجريبي. **(الـ workflows + دليل البناء جاهزان — 2026-11-30: `.github/workflows/build.yml` + `emulator-test.yml` + `make-keystore.yml` + `scripts/emu-smoke.sh` + `BUILD-GUIDE.md`. فاضل: إنشاء الريبو "Jarvis-Native" + الدفع + أول بناء.)**
5. **المجموعة 4** — فقط بموافقة المستخدم على كل بند.

## ما زال يحتاجه المستخدم

- إنشاء ريبو GitHub للمشروع (بعد اكتمال المراحل 2–3).
- توليد keystore جديد عبر الـ workflow + إضافة الـ 4 secrets.
- اختبار على موبايله: كشاف، اتصال، استئناف بعد ريستارت، Live، أوفلاين، SpeakerLock.
- قرارات المجموعة 4 (استباقية؟ بيت ذكي؟ حساب؟).
