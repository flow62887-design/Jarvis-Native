# جارفيس 5.0 — تقرير المرحلة 3: إعادة كتابة الواجهة بـ Compose (عيب 16)

> التاريخ: 2026-11-30. النطاق: الواجهة فقط (`ui/` + `MainActivity.kt`).
> لم يُبنَ شيء محلياً (لا Java/Gradle/Android SDK هنا) — كل التحقق بالمراجعة
> الدقيقة فقط، ولم يُدَّعَ أي بناء أو اختبار.

## النتيجة

- **12 ملفاً** (~2,620 سطر): `MainActivity.kt` أُعيدت كتابتها + 11 ملفاً جديداً تحت `ui/`.
- لا ملف واحد خارج `ui/` + `MainActivity.kt` اتلمس؛ المرجع `jarvis-src-4.21.7` ومكتبات APK لم تُمسّ.
- لا مفتاح API ولا كلمة سر ولا قيمة سرية في أي ملف (تم الفحص).
- لا زر وهمي واحد (عيب 6): كل زر/مفتاح في الشاشات الأربع ينفّذ فعلاً حقيقياً.
- لا ذكر لملف `build.sh` ولا قراءته ولا نسخه في أي مكان؛ المشروع Gradle كما هو.
- لم يُدفع أي شيء إلى GitHub.

## خريطة الملفات

| الملف | السطور | الدور |
|---|---|---|
| `MainActivity.kt` (أُعيدت كتابتها) | 221 | غلاف نحيف: تسجيل مستقبل البث + ViewModel + NavHost |
| `ui/JarvisViewModel.kt` | 337 | ViewModel + StateFlow؛ Intents للخدمة + بثّها + سجل المحادثة + مستوى المايك |
| `ui/ConversationScreen.kt` | 289 | شاشة المحادثة: سجل فقاعي + أورب + بدء/إيقاف + كتابة أمر + تبديل المحرك |
| `ui/Orb.kt` | 198 | الأورب الحي من `SpeechGate.lastRms` (حلقة نابضة + أعمدة موجة + تنفّس) |
| `ui/SettingsScreen.kt` | 734 | الإعدادات: مفتاح/شخصية/صوت/استماع/SpeakerLock/بطارية/موديل/استهلاك/سجل/تخزين |
| `ui/DiagnosticsScreen.kt` | 218 | التشخيصات: DiagnosticRunner + فحوصات سريعة + عارض ملفات |
| `ui/SpeakerLockScreen.kt` | 316 | تسجيل الصوت والتحقق منه (تسجيل حقيقي + `embed`/`saveEnrollment`/`verifySample`) |
| `ui/Prefs.kt` | 83 | نقطة واحدة لكل مفاتيح prefs (لا اسم مفتاح نصاً في أي شاشة) |
| `ui/UiCommon.kt` | 57 | `SectionTitle` + `SettingRow` المشتركان |
| `ui/theme/Color.kt` | 59 | ألوان الأورب القديم (حلقة 7FB6D9، موجة A8D8EA، توهج 17324D، مايك 12293D) |
| `ui/theme/Theme.kt` | 36 | ثيم داكن Material3 |
| `ui/theme/Type.kt` | 72 | خطوط عربية: خط النظام + ارتفاع سطور أكبر |

## كيف تتصل كل شاشة بطبقات المرحلة 2

- **MainActivity**: يسجّل مستقبل بثّ `VoiceService.BROADCAST` عبر
  `ContextCompat.registerReceiver(..., RECEIVER_NOT_EXPORTED)` (عيب 10 — العلم
  المصدَّر لا يُستخدم أبداً)، ويحوّل كل بثّ (`type`/`text`) إلى
  `JarvisViewModel.onServiceEvent`. التنقّل `NavHost`: `conversation` /
  `settings` / `diagnostics` / `speaker_lock`، مع شريط تنقّل سفلي للثلاث الأولى.
  RTL مفعّل على كل الواجهة عبر `LocalLayoutDirection`.
- **JarvisViewModel**: يرسل Intents للخدمة فقط (`ACTION_START` / `ACTION_STOP` /
  `ACTION_WAKE_ON` / `ACTION_WAKE_OFF`) — لا منطق صوتي فيه. يجمع نصوص البث
  الجزئية (`user`/`model`) في مخزن مؤقت ويثبّتها كسطور عند `turn` (نفس منطق
  MainActivity القديمة). يستطلع `SpeechGate.lastRms` كل 120ms في Flow مستقل
  حتى لا يعيد رسم الشاشة كلها. عند الفتح يحمّل آخر 40 دوراً من Room
  (Live + أوفلاين معاً، مرتبة زمنياً) فسجل المحادثة لا يبدأ فارغاً.
  `refresh()` تُستدعى في `onResume` (المفتاح، التسجيل الصوتي، المفاتيح).
- **ConversationScreen**: سجل فقاعي (LazyColumn يتمرير تلقائي لآخر سطر) +
  الأورب + زر بدء/إيقاف يطلب إذن المايك أولاً عند الحاجة + مبدّل وضع المحرك
  (يعيد تشغيل الجلسة الشغالة بعد التبديل) + مفتاح الاستماع الدائم + حقل كتابة أمر.
- **Orb**: منقول سلوكياً من `OrbView.java`: الحلقة + 48 شرطة + فقاعة متموّجة
  (72 نقطة، نفس المعادلة والطور 2.2 راد/ث) + توهج + أيقونة مايك، وبنفس الألوان.
  الجديد الحقيقي: حلقة نابضة تتسع مع RMS + 24 عمود موجة أسفل الأورب ارتفاعها
  من RMS + تنفّس هادئ ±3% عند الصمت (بلا موجة مفتعلة).
- **SettingsScreen**: مفتاح Gemini (حقل مقنّع، حفظ عبر `SecureKeyStore` فقط،
  ويُعرض "محفوظ/غير محفوظ" فقط — القيمة لا تظهر أبداً)؛ الشخصية (`persona`،
  بلوك الأمان يُضاف قبلها دائماً — عيب 8)؛ الصوت (`voice`، قائمة LiveSession
  القديمة الثمانية)؛ الاستماع الدائم؛ فلتر الكلام (`gateLevel`/`pttMode` —
  يقرأهما `OfflineStt.start` فعلاً)؛ SpeakerLock (تفعيل يرفض بلا تسجيل،
  حساسية `THRESHOLD_LABELS`، نافذة `spkWin` بخطوات 5 ثوانٍ 5..90)؛ حالة
  الموديل من `OfflineStt.checkReadiness`؛ الاستهلاك (الحد + عتبة 80% +
  علامة وصول تحذير من رسائل الحالة)؛ سجل الأوامر (`command_log.txt`، آخر
  100 سطر + مسح حقيقي بعد تأكيد)؛ التخزين (قائمة حقيقية من assets +
  filesDir مع الأحجام، وحذف النسخ المنزّلة فقط — تُنسخ من جديد عند الحاجة).
- **DiagnosticsScreen**: زر "تشغيل الفحص الكامل" يشغّل `DiagnosticRunner.run`
  (الخطوات 1..5: جهاز، ملفات موديل، سرعة STT حقيقية، شبكة، بدء TTS) وتظهر
  سطوره كما تصل؛ فحوصات سريعة (الموديل + 4 أذونات من النظام)؛ عارض ملفات
  `diagnostic.txt` + `jarvis_errors.log` (ملف JarvisLog المحدود 64KB).
  **ملاحظة صريحة**: لا يوجد ملف `crash.log` في المرحلة 2 — الشاشة تعرضه إن
  وُجد، وإلا تقول بوضوح إنه غير موجود وأن سجل الأخطاء الفعلي هو
  `jarvis_errors.log` (لا محتوى مختلق).
- **SpeakerLockScreen**: تسجيل حقيقي 3 ثوانٍ 16kHz أحادي → `SpeakerLock.embed`
  → `saveEnrollment` (بصمة مشفرة — عيب 13أ)؛ تحقق بعينة 2.5 ثانية عبر
  `verifySample` مع عرض النتيجة من `SpeakerLock.lastScore`؛ قفل النافذة يدوياً
  (`lockNow`)؛ مسح التسجيل (`clearEnrollment` — يطفي التحقق أيضاً).

## مفاتيح prefs المستخدمة (ملف "jarvis" — كلها من `ui/Prefs.kt`)

| المفتاح | النوع/الافتراضي | المصدر/المستهلك |
|---|---|---|
| `alwaysListening` | Boolean false | مشترك مع `VoiceService` + `BootReceiver` (نفس الثابت) |
| `engineMode` | String "offline" | مشترك مع `VoiceService` (نفس الثابت) |
| `voice` | String "Kore" | مشترك مع `VoiceService` (نفس الثابت) |
| `persona` | String "" | يقرأه `LiveSession.readPersona` |
| `spkLock` | Boolean false | يقرأه `SpeakerLock.enabled` |
| `spkSens` | Int 1 | يقرأه `SpeakerLock.threshold` |
| `spkWin` | Int 20 | يقرأه `SpeakerLock.windowSeconds` |
| `gateLevel` | Int 0 | يقرأه `OfflineStt.start` |
| `pttMode` | Boolean false | يقرأه `OfflineStt.start` |
| `quietHoursEnabled` | Boolean false | قراءة/كتابة فقط (السلوك لعامل البطارية) |
| `quietStart` | Int 23 | قراءة/كتابة فقط |
| `quietEnd` | Int 7 | قراءة/كتابة فقط |
| `stopOnLowBattery` | Boolean true | قراءة/كتابة فقط |
| `listenScreenOnOnly` | Boolean false | قراءة/كتابة فقط |
| `dutyCycleEnabled` | Boolean false | قراءة/كتابة فقط |

المفتاح السرّي وحده خارج هذه القائمة: مفتاح Gemini في `SecureKeyStore`
(`jarvis_secure_prefs` المشفّر) — لا يمرّ عبر prefs العادي أبداً.

## قيود صريحة — تحتاج عاملاً آخر (لم أتجاوز نطاقي)

1. **الأمر المكتوب لا يُنفَّذ بعد**: `VoiceService.onStartCommand` في
   `ACTION_START` يستدعي `startSession(voice, null)` ولا يقرأ أي extra.
   الواجهة تثبّت النص في السجل وتبدأ جلسة حاملةً إياه في extra `"initialText"`
   (نفس اسم معامل `startSession`)، فيعمل الأمر المكتوب كاملاً فور إضافة سطر
   واحد في `VoiceService` يقرأ الـ extra ويمرّره — بلا أي تغيير في الواجهة.
   حتى ذلك الحين: النص يبدأ الجلسة ويُقال صوتياً، وهذا مكتوب في الواجهة نفسها
   وفي كود `sendTypedCommand` (لم أخترع قناة اتصال وهمية — `onBind` ترجع null
   ولا يوجد Messenger/AIDL للجلسة الجارية).
2. **الرقم الحي للتوكنات غير معروض**: `LiveSession.usageTracker` خاص ولا
   يبثّه `VoiceService`، فالواجهة تعرض الحد (100,000) وعتبة 80% وعلامة وصول
   تحذير من رسائل الحالة فقط. الرقم الحي يحتاج accessor أو بثّاً من LiveSession.
3. **لا ملف `crash.log`**: سجل الأخطاء الفعلي هو `jarvis_errors.log`
   (وثابت اسمه خاص في `JarvisLog` فاستخدمت الشاشة الاسم حرفياً مع تعليق).
   إن أُريد عارض أعطال موحّد، يُفضَّل تعريض الثابت أو توحيد الاسم في المرحلة 4.
4. **نافذة SpeakerLock (20 ث) والأوامر القصيرة**: ما زالت كما هي في المرحلة 2؛
   تقصير النافذة/إلغاؤها وإعادة التحقق لكل فعل حسّاس عمل عامل SpeakerLock الكامل.
5. **ViewModel**: يُنشأ عبر `ViewModelProvider` + مصنع يدوي (لا `viewModel()`
   الـ composable) لأن `lifecycle-viewmodel-compose` ليست في catalog الاعتماديات؛
   `lifecycle-viewmodel` نفسه يأتي transitively مع `activity-compose` — إن رفض
   CI ذلك، الحل إضافة الاعتماد صراحةً في `libs.versions.toml` (سطر واحد).

## ما زال يحتاجه CI / الجهاز (لم يُبنَ شيء هنا)

- تجميع Gradle + `testDebugUnitTest` (اختبارات المرحلة 2 الـ 44 ما زالت كما هي).
- التأكد من: `ContextCompat.registerReceiver(..., RECEIVER_NOT_EXPORTED)` على
  API 26..35؛ `ExposedDropdownMenuBox` وقائمة الصوت المنسدلة؛ `Slider` بخطوات 22؛ استطلاع `lastRms` لا يستهلك
  بطارية ملحوظاً؛ تسجيل SpeakerLock يعمل على جهاز حقيقي (ONNX + المايك)؛
  قائمة assets في شاشة التخزين تطابق الـ 8 ملفات الفعلية + `campplus.onnx`.
- اختبار على موبايل: بدء/إيقاف جلسة، الاستماع الدائم بعد ريستارت، تبديل
  أوفلاين/أونلاين، حفظ المفتاح (وما يظهر أبداً)، تسجيل صوت + تحقق، فحص
  التشخيصات الكامل، حذف النسخ المنزّلة ثم إعادة نسخها عند أول استخدام.
