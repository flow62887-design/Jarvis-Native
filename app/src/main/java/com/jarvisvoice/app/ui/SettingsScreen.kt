package com.jarvisvoice.app.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.Visibility
import androidx.compose.material.icons.filled.VisibilityOff
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.ExposedDropdownMenuBox
import androidx.compose.material3.ExposedDropdownMenuDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Slider
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.unit.dp
import com.jarvisvoice.app.live.LiveSession
import com.jarvisvoice.app.offline.OfflineReadiness
import com.jarvisvoice.app.offline.OfflineStt
import com.jarvisvoice.app.ui.theme.JarvisColors
import com.jarvisvoice.app.util.JarvisLog
import com.jarvisvoice.app.voice.SpeakerLock
import java.io.File
import kotlin.math.roundToInt

/**
 * شاشة الإعدادات — كل عنصر مربوط بمنطق حقيقي من المرحلة 2، بلا أي عنصر
 * وهمي (عيب 6):
 *
 * - مفتاح Gemini: يُكتب عبر SecureKeyStore فقط، ويُعرض "محفوظ/غير محفوظ"
 *   فقط — القيمة لا تظهر أبداً ولا تُسجَّل.
 * - الشخصية: prefs "persona" (يقرأها LiveSession.readPersona؛ بلوك الأمان
 *   يُضاف دائماً قبلها — عيب 8 — فالشخصية لا تستطيع إلغاءه).
 * - الصوت: prefs "voice" (قائمة LiveSession القديمة).
 * - الاستماع الدائم: نفس مفتاح VoiceService.
 * - SpeakerLock: تفعيل + حساسية + نافذة + دخول لشاشة التسجيل.
 * - فلتر الكلام (gateLevel/pttMode): يقرأهما OfflineStt.start فعلاً.
 * - ساعات الهدوء/البطارية: المفاتيح الستة المطلوبة بالظبط (السلوك خلفها
 *   لعامل آخر؛ هنا قراءة/كتابة فقط).
 * - حالة الموديل: فحص جاهزية حقيقي (OfflineStt.checkReadiness).
 * - الاستهلاك: حد الجلسة + عتبة التحذير (انظر قيد الرقم الحي في ViewModel).
 * - سجل الأوامر: قراءة حقيقية لـ filesDir/command_log.txt (مدوَّر 1000 سطر)
 *   مع زر مسح حقيقي.
 * - التخزين: قائمة حقيقية بملفات الموديلات من assets + النسخ المنزّلة في
 *   filesDir مع أحجامها، وزر حذف النسخ المنزّلة (تُنسخ من جديد عند الحاجة).
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun SettingsScreen(
    viewModel: JarvisViewModel,
    onNavigateSpeakerLock: () -> Unit,
) {
    val context = LocalContext.current
    val state by viewModel.uiState.collectAsState()

    var apiKeyInput by remember { mutableStateOf("") }
    var apiKeyVisible by remember { mutableStateOf(false) }
    var apiKeyMessage by remember { mutableStateOf("") }
    var personaText by remember {
        mutableStateOf(LiveSession.readPersona(context))
    }
    var personaMessage by remember { mutableStateOf("") }
    var voice by remember {
        mutableStateOf(JarvisPrefs.getString(context, JarvisPrefs.KEY_VOICE, "Kore"))
    }
    var voiceExpanded by remember { mutableStateOf(false) }

    var spkLockMessage by remember { mutableStateOf("") }
    var spkSens by remember {
        mutableStateOf(JarvisPrefs.getInt(context, JarvisPrefs.KEY_SPK_SENS, 1))
    }

    var gateLevel by remember {
        mutableStateOf(JarvisPrefs.getInt(context, "gateLevel", 0))
    }
    var pttMode by remember {
        mutableStateOf(JarvisPrefs.getBoolean(context, "pttMode", false))
    }

    var quietEnabled by remember {
        mutableStateOf(
            JarvisPrefs.getBoolean(context, JarvisPrefs.KEY_QUIET_HOURS_ENABLED, false),
        )
    }
    var quietStart by remember {
        mutableStateOf(JarvisPrefs.getInt(context, JarvisPrefs.KEY_QUIET_START, 23))
    }
    var quietEnd by remember {
        mutableStateOf(JarvisPrefs.getInt(context, JarvisPrefs.KEY_QUIET_END, 7))
    }
    var stopOnLowBattery by remember {
        mutableStateOf(
            JarvisPrefs.getBoolean(context, JarvisPrefs.KEY_STOP_ON_LOW_BATTERY, true),
        )
    }
    var listenScreenOnOnly by remember {
        mutableStateOf(
            JarvisPrefs.getBoolean(context, JarvisPrefs.KEY_LISTEN_SCREEN_ON_ONLY, false),
        )
    }
    var dutyCycleEnabled by remember {
        mutableStateOf(
            JarvisPrefs.getBoolean(context, JarvisPrefs.KEY_DUTY_CYCLE_ENABLED, false),
        )
    }

    var modelStatus by remember { mutableStateOf("جارٍ الفحص...") }
    var commandLog by remember { mutableStateOf<List<String>>(emptyList()) }
    var commandLogMessage by remember { mutableStateOf("") }
    var storageItems by remember { mutableStateOf<List<StorageItem>>(emptyList()) }
    var storageTotal by remember { mutableStateOf("") }
    var confirmClearLog by remember { mutableStateOf(false) }
    var confirmDeleteModels by remember { mutableStateOf(false) }

    fun refreshModelStatus() {
        modelStatus = when (val r = OfflineStt.checkReadiness(context)) {
            is OfflineReadiness.ReadinessResult.Ready ->
                "جاهز — كل ملفات موديل Moonshine العربي موجودة (${OfflineReadiness.REQUIRED_MODEL_FILES.size} ملفات)"
            is OfflineReadiness.ReadinessResult.Missing ->
                "ناقص: ${r.files.joinToString("، ")} — السمع الأوفلاين مش هيشتغل"
        }
    }

    fun refreshCommandLog() {
        try {
            val file = File(context.filesDir, "command_log.txt")
            commandLog = if (file.isFile) file.readLines().takeLast(100) else emptyList()
            commandLogMessage = if (file.isFile) {
                "آخر ${commandLog.size} سطر (الملف مدوَّر لآخر 1000 سطر)"
            } else {
                "لا يوجد سجل أوامر بعد — يُنشأ مع أول أمر أوفلاين"
            }
        } catch (e: Exception) {
            JarvisLog.e("SettingsScreen", "failed to read command_log.txt", e)
            commandLogMessage = "تعذّر قراءة سجل الأوامر: ${e.message}"
        }
    }

    fun refreshStorage() {
        storageItems = listStorage(context)
        val totalBytes = storageItems.sumOf { it.sizeBytes.coerceAtLeast(0) }
        storageTotal = "الإجمالي المعروف: ${formatBytes(totalBytes)}"
    }

    LaunchedEffect(Unit) {
        refreshModelStatus()
        refreshCommandLog()
        refreshStorage()
    }

    LazyColumn(
        modifier = Modifier
            .fillMaxSize()
            .padding(horizontal = 16.dp, vertical = 8.dp),
    ) {
        item {
            Text("الإعدادات", style = MaterialTheme.typography.headlineSmall)
        }

        // --- مفتاح Gemini ---
        item {
            SectionTitle("مفتاح Gemini (للمحادثة الحية)")
            Text(
                text = if (state.apiKeySaved) "الحالة: محفوظ ومشفّر ✓" else "الحالة: غير محفوظ — المحادثة الأونلاين مش هتشتغل",
                style = MaterialTheme.typography.bodyMedium,
                color = if (state.apiKeySaved) JarvisColors.OkGreen else JarvisColors.WarnAmber,
            )
            Row(verticalAlignment = Alignment.CenterVertically) {
                OutlinedTextField(
                    value = apiKeyInput,
                    onValueChange = { apiKeyInput = it },
                    label = { Text("مفتاح API جديد") },
                    singleLine = true,
                    visualTransformation = if (apiKeyVisible) VisualTransformation.None
                    else PasswordVisualTransformation(),
                    trailingIcon = {
                        IconButton(onClick = { apiKeyVisible = !apiKeyVisible }) {
                            Icon(
                                if (apiKeyVisible) Icons.Filled.VisibilityOff else Icons.Filled.Visibility,
                                contentDescription = if (apiKeyVisible) "إخفاء المفتاح" else "إظهار المفتاح",
                            )
                        }
                    },
                    modifier = Modifier.weight(1f),
                )
            }
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Button(onClick = {
                    if (apiKeyInput.isBlank()) {
                        apiKeyMessage = "اكتب المفتاح الأول"
                    } else {
                        viewModel.saveApiKey(apiKeyInput)
                        apiKeyInput = ""
                        apiKeyMessage = "اتحفظ مشفّراً ✓"
                    }
                }) { Text("حفظ") }
                OutlinedButton(onClick = {
                    viewModel.clearApiKey()
                    apiKeyMessage = "اتمسح المفتاح المحفوظ"
                }) { Text("مسح المحفوظ") }
            }
            if (apiKeyMessage.isNotEmpty()) {
                Text(apiKeyMessage, style = MaterialTheme.typography.bodySmall)
            }
            Text(
                text = "المفتاح يُخزَّن في EncryptedSharedPreferences فقط ولا يظهر أبداً بعد الحفظ ولا يخرج في نسخة احتياطية.",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }

        // --- الصوت والشخصية ---
        item {
            SectionTitle("الصوت والشخصية")
            ExposedDropdownMenuBox(
                expanded = voiceExpanded,
                onExpandedChange = { voiceExpanded = it },
            ) {
                OutlinedTextField(
                    value = voice,
                    onValueChange = {},
                    readOnly = true,
                    label = { Text("صوت Gemini Live") },
                    trailingIcon = {
                        ExposedDropdownMenuDefaults.TrailingIcon(expanded = voiceExpanded)
                    },
                    modifier = Modifier
                        .fillMaxWidth()
                        .menuAnchor(),
                )
                ExposedDropdownMenu(
                    expanded = voiceExpanded,
                    onDismissRequest = { voiceExpanded = false },
                ) {
                    JarvisViewModel.VOICES.forEach { v ->
                        DropdownMenuItem(
                            text = { Text(v) },
                            onClick = {
                                voice = v
                                JarvisPrefs.putString(context, JarvisPrefs.KEY_VOICE, v)
                                voiceExpanded = false
                            },
                        )
                    }
                }
            }
            Spacer(modifier = Modifier.height(8.dp))
            OutlinedTextField(
                value = personaText,
                onValueChange = { personaText = it },
                label = { Text("شخصية جارفيس (اختياري)") },
                minLines = 3,
                modifier = Modifier.fillMaxWidth(),
            )
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Button(onClick = {
                    JarvisPrefs.putString(context, JarvisPrefs.KEY_PERSONA, personaText.trim())
                    personaMessage = "اتحفظت الشخصية ✓ — تُقرأ عند بدء الجلسة الحية التالية"
                }) { Text("حفظ الشخصية") }
                OutlinedButton(onClick = {
                    personaText = ""
                    JarvisPrefs.putString(context, JarvisPrefs.KEY_PERSONA, "")
                    personaMessage = "اتمسحت الشخصية — هيرجع للشخصية الافتراضية"
                }) { Text("مسح") }
            }
            if (personaMessage.isNotEmpty()) {
                Text(personaMessage, style = MaterialTheme.typography.bodySmall)
            }
            Text(
                text = "قواعد الأمان تُضاف دائماً قبل الشخصية ولا يمكن للشخصية إلغاؤها.",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }

        // --- الاستماع ---
        item {
            SectionTitle("الاستماع")
            SettingRow(
                title = "الاستماع الدائم («يا جارفس»)",
                subtitle = "يستأنف تلقائياً بعد إعادة التشغيل",
                control = {
                    Switch(
                        checked = state.alwaysListening,
                        onCheckedChange = { viewModel.setAlwaysListening(it) },
                    )
                },
            )
            SettingRow(
                title = "اضغط للتكلم (PTT)",
                subtitle = "المايك يفتح فقط أثناء الضغط — بدل الاستماع المستمر",
                control = {
                    Switch(
                        checked = pttMode,
                        onCheckedChange = {
                            pttMode = it
                            JarvisPrefs.putBoolean(context, "pttMode", it)
                        },
                    )
                },
            )
            Text("حساسية فلتر الكلام (الأوفلاين):", style = MaterialTheme.typography.bodyMedium)
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                listOf(
                    0 to "مقفول",
                    1 to "عالية",
                    2 to "متوسطة",
                    3 to "قليلة",
                ).forEach { (level, label) ->
                    OutlinedButton(
                        onClick = {
                            gateLevel = level
                            JarvisPrefs.putInt(context, "gateLevel", level)
                        },
                        colors = if (gateLevel == level) {
                            androidx.compose.material3.ButtonDefaults.outlinedButtonColors(
                                containerColor = MaterialTheme.colorScheme.primaryContainer,
                            )
                        } else {
                            androidx.compose.material3.ButtonDefaults.outlinedButtonColors()
                        },
                    ) { Text(label, style = MaterialTheme.typography.labelLarge) }
                }
            }
        }

        // --- SpeakerLock ---
        item {
            SectionTitle("التحقق من الصوت (SpeakerLock)")
            Text(
                text = when {
                    !state.speakerEnrolled -> "لا يوجد تسجيل صوت — سجّل صوتك الأول من شاشة التسجيل"
                    state.speakerLockEnabled -> "مفعّل ✓ — الأوامر تُقبل من صوتك فقط"
                    else -> "يوجد تسجيل صوت لكن التحقق مطفي"
                },
                style = MaterialTheme.typography.bodyMedium,
                color = if (state.speakerLockEnabled) JarvisColors.OkGreen
                else JarvisColors.WarnAmber,
            )
            SettingRow(
                title = "تفعيل التحقق من الصوت",
                subtitle = "يحتاج تسجيل صوت أولاً",
                control = {
                    Switch(
                        checked = state.speakerLockEnabled,
                        onCheckedChange = { enabled ->
                            spkLockMessage = if (viewModel.setSpeakerLockEnabled(enabled)) {
                                if (enabled) "اتفعّل التحقق ✓" else "اتطفى التحقق"
                            } else {
                                "سجّل صوتك الأول قبل التفعيل"
                            }
                        },
                    )
                },
            )
            if (spkLockMessage.isNotEmpty()) {
                Text(spkLockMessage, style = MaterialTheme.typography.bodySmall)
            }
            Text("الحساسية:", style = MaterialTheme.typography.bodyMedium)
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                SpeakerLock.THRESHOLD_LABELS.forEachIndexed { index, label ->
                    OutlinedButton(
                        onClick = {
                            spkSens = index
                            JarvisPrefs.putInt(context, JarvisPrefs.KEY_SPK_SENS, index)
                        },
                        colors = if (spkSens == index) {
                            androidx.compose.material3.ButtonDefaults.outlinedButtonColors(
                                containerColor = MaterialTheme.colorScheme.primaryContainer,
                            )
                        } else {
                            androidx.compose.material3.ButtonDefaults.outlinedButtonColors()
                        },
                    ) { Text(label, style = MaterialTheme.typography.labelLarge) }
                }
            }
            Button(onClick = onNavigateSpeakerLock) { Text("تسجيل / التحقق من صوتي") }
        }

        // --- البطارية وساعات الهدوء (عيب 18 — قراءة/كتابة فقط) ---
        item {
            SectionTitle("البطارية وساعات الهدوء")
            SettingRow(
                title = "ساعات الهدوء",
                subtitle = "لا استماع دائم خلالها",
                control = {
                    Switch(
                        checked = quietEnabled,
                        onCheckedChange = {
                            quietEnabled = it
                            JarvisPrefs.putBoolean(
                                context, JarvisPrefs.KEY_QUIET_HOURS_ENABLED, it,
                            )
                        },
                    )
                },
            )
            if (quietEnabled) {
                Text("من الساعة $quietStart", style = MaterialTheme.typography.bodyMedium)
                Slider(
                    value = quietStart.toFloat(),
                    onValueChange = {
                        quietStart = it.roundToInt()
                        JarvisPrefs.putInt(context, JarvisPrefs.KEY_QUIET_START, quietStart)
                    },
                    valueRange = 0f..23f,
                    steps = 22,
                )
                Text("إلى الساعة $quietEnd", style = MaterialTheme.typography.bodyMedium)
                Slider(
                    value = quietEnd.toFloat(),
                    onValueChange = {
                        quietEnd = it.roundToInt()
                        JarvisPrefs.putInt(context, JarvisPrefs.KEY_QUIET_END, quietEnd)
                    },
                    valueRange = 0f..23f,
                    steps = 22,
                )
            }
            SettingRow(
                title = "إيقاف عند البطارية المنخفضة",
                control = {
                    Switch(
                        checked = stopOnLowBattery,
                        onCheckedChange = {
                            stopOnLowBattery = it
                            JarvisPrefs.putBoolean(
                                context, JarvisPrefs.KEY_STOP_ON_LOW_BATTERY, it,
                            )
                        },
                    )
                },
            )
            SettingRow(
                title = "الاستماع فقط والشاشة مضاءة",
                control = {
                    Switch(
                        checked = listenScreenOnOnly,
                        onCheckedChange = {
                            listenScreenOnOnly = it
                            JarvisPrefs.putBoolean(
                                context, JarvisPrefs.KEY_LISTEN_SCREEN_ON_ONLY, it,
                            )
                        },
                    )
                },
            )
            SettingRow(
                title = "دورة العمل (duty cycling)",
                subtitle = "استماع متقطع لتوفير البطارية",
                control = {
                    Switch(
                        checked = dutyCycleEnabled,
                        onCheckedChange = {
                            dutyCycleEnabled = it
                            JarvisPrefs.putBoolean(
                                context, JarvisPrefs.KEY_DUTY_CYCLE_ENABLED, it,
                            )
                        },
                    )
                },
            )
            Text(
                text = "السلوك خلف هذه المفاتيح ينفّذه عامل البطارية (عيب 18)؛ هنا تُحفظ اختياراتك فقط.",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }

        // --- حالة الموديل والاستهلاك ---
        item {
            SectionTitle("الموديل والاستهلاك")
            Text(modelStatus, style = MaterialTheme.typography.bodyMedium)
            OutlinedButton(onClick = { refreshModelStatus() }) { Text("إعادة فحص الموديل") }
            Spacer(modifier = Modifier.height(8.dp))
            Text(
                text = "حد توكنات الجلسة الحية: ${JarvisViewModel.SESSION_TOKEN_CAP} توكن",
                style = MaterialTheme.typography.bodyMedium,
            )
            Text(
                text = "تحذير عند 80% من الحد، وإيقاف الجلسة عند 100%.",
                style = MaterialTheme.typography.bodyMedium,
            )
            Text(
                text = if (state.usageWarned) {
                    "وصل تحذير 80% في جلسة حية خلال هذه الفترة ⚠"
                } else {
                    "لم يصل أي تحذير استهلاك في هذه الفترة."
                },
                style = MaterialTheme.typography.bodyMedium,
                color = if (state.usageWarned) JarvisColors.WarnAmber
                else MaterialTheme.colorScheme.onSurfaceVariant,
            )
            Text(
                text = "الرقم الحي للتوكنات يعيش داخل LiveSession ولا يبثّه للواجهة بعد — يُعرض الحد والتحذيرات فقط.",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }

        // --- سجل الأوامر ---
        item {
            SectionTitle("سجل الأوامر (الأوفلاين)")
            Text(commandLogMessage, style = MaterialTheme.typography.bodyMedium)
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedButton(onClick = { refreshCommandLog() }) {
                    Icon(Icons.Filled.Refresh, contentDescription = null)
                    Text("تحديث")
                }
                OutlinedButton(onClick = { confirmClearLog = true }) {
                    Icon(Icons.Filled.Delete, contentDescription = null)
                    Text("مسح السجل")
                }
            }
        }
        items(commandLog) { line ->
            Text(
                text = line,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.padding(vertical = 2.dp),
            )
        }

        // --- التخزين ---
        item {
            SectionTitle("التخزين — الموديلات المنزّلة")
            Text(storageTotal, style = MaterialTheme.typography.bodyMedium)
            OutlinedButton(onClick = { refreshStorage() }) { Text("تحديث القائمة") }
            OutlinedButton(onClick = { confirmDeleteModels = true }) {
                Text("حذف النسخ المنزّلة (تُنسخ من جديد عند الحاجة)")
            }
            Text(
                text = "المضمّن في التطبيق (assets) لا يُحذف؛ الحذف يطال نسخ filesDir فقط.",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        items(storageItems) { item ->
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(vertical = 4.dp),
                horizontalArrangement = Arrangement.SpaceBetween,
            ) {
                Text(item.name, style = MaterialTheme.typography.bodyMedium)
                Text(item.sizeText, style = MaterialTheme.typography.bodySmall)
            }
        }
        item { Spacer(modifier = Modifier.height(24.dp)) }
    }

    if (confirmClearLog) {
        AlertDialog(
            onDismissRequest = { confirmClearLog = false },
            title = { Text("مسح سجل الأوامر؟") },
            text = { Text("سيُحذف ملف command_log.txt نهائياً.") },
            confirmButton = {
                TextButton(onClick = {
                    try {
                        File(context.filesDir, "command_log.txt").delete()
                    } catch (e: Exception) {
                        JarvisLog.e("SettingsScreen", "failed to delete command_log.txt", e)
                    }
                    refreshCommandLog()
                    confirmClearLog = false
                }) { Text("مسح") }
            },
            dismissButton = {
                TextButton(onClick = { confirmClearLog = false }) { Text("إلغاء") }
            },
        )
    }
    if (confirmDeleteModels) {
        AlertDialog(
            onDismissRequest = { confirmDeleteModels = false },
            title = { Text("حذف النسخ المنزّلة؟") },
            text = { Text("سيُحذف مجلد moonshine-ar-v1 وملف campplus-v1.onnx من filesDir. تُنسخ من جديد من assets عند أول استخدام.") },
            confirmButton = {
                TextButton(onClick = {
                    try {
                        deleteRecursively(File(context.filesDir, "moonshine-ar-v1"))
                        File(context.filesDir, "campplus-v1.onnx").delete()
                    } catch (e: Exception) {
                        JarvisLog.e("SettingsScreen", "failed to delete downloaded models", e)
                    }
                    refreshStorage()
                    refreshModelStatus()
                    confirmDeleteModels = false
                }) { Text("حذف") }
            },
            dismissButton = {
                TextButton(onClick = { confirmDeleteModels = false }) { Text("إلغاء") }
            },
        )
    }
}

/** عنصر واحد في قائمة التخزين. */
private data class StorageItem(
    val name: String,
    val sizeBytes: Long,
    val sizeText: String,
)

/**
 * قائمة حقيقية بالموديلات: ملفات assets المضمّنة + النسخ المنزّلة في
 * filesDir + قاعدة بيانات الذاكرة. لا قوائم فارغة مفتعلة: إن لم توجد
 * أصول يظهر ذلك صراحة في النتيجة.
 */
private fun listStorage(context: android.content.Context): List<StorageItem> {
    val items = mutableListOf<StorageItem>()
    try {
        val sttNames = context.assets.list("moonshine-ar").orEmpty()
        if (sttNames.isEmpty()) {
            items += StorageItem("moonshine-ar (assets): لا توجد ملفات مضمّنة!", -1, "غير موجود")
        } else {
            for (name in sttNames.sorted()) {
                val size = assetSize(context, "moonshine-ar/$name")
                items += StorageItem(
                    "assets/moonshine-ar/$name", size,
                    if (size >= 0) formatBytes(size) else "الحجم غير معروف",
                )
            }
        }
    } catch (e: Exception) {
        JarvisLog.e("SettingsScreen", "failed to list moonshine-ar assets", e)
        items += StorageItem("moonshine-ar (assets): تعذّر الفحص", -1, "خطأ")
    }
    val speakerSize = assetSize(context, "speaker/campplus.onnx")
    items += StorageItem(
        "assets/speaker/campplus.onnx", speakerSize,
        if (speakerSize >= 0) formatBytes(speakerSize) else "غير موجود",
    )
    val downloadedDir = File(context.filesDir, "moonshine-ar-v1")
    if (downloadedDir.isDirectory) {
        val files = downloadedDir.listFiles().orEmpty().sortedBy { it.name }
        if (files.isEmpty()) {
            items += StorageItem("filesDir/moonshine-ar-v1: مجلد فارغ", 0, "0 بايت")
        } else {
            for (file in files) {
                items += StorageItem("filesDir/moonshine-ar-v1/${file.name}", file.length(), formatBytes(file.length()))
            }
        }
    } else {
        items += StorageItem("filesDir/moonshine-ar-v1: غير منزّل بعد", -1, "—")
    }
    val speakerFile = File(context.filesDir, "campplus-v1.onnx")
    items += StorageItem(
        "filesDir/campplus-v1.onnx",
        if (speakerFile.isFile) speakerFile.length() else -1,
        if (speakerFile.isFile) formatBytes(speakerFile.length()) else "غير منزّل بعد",
    )
    val dbFile = context.getDatabasePath("jarvis_memory.db")
    if (dbFile != null && dbFile.isFile) {
        items += StorageItem("قاعدة بيانات الذاكرة (jarvis_memory.db)", dbFile.length(), formatBytes(dbFile.length()))
    }
    return items
}

/** حجم أصل عبر openFd؛ ‎-1 إن كان مضغوطاً أو غائباً (بلا قراءة الملف كاملاً). */
private fun assetSize(context: android.content.Context, assetPath: String): Long {
    return try {
        context.assets.openFd(assetPath).use { it.length }
    } catch (e: Exception) {
        JarvisLog.e("SettingsScreen", "could not stat asset $assetPath", e)
        -1
    }
}

private fun formatBytes(bytes: Long): String {
    if (bytes < 0) return "؟"
    if (bytes < 1024) return "$bytes بايت"
    val kb = bytes / 1024.0
    if (kb < 1024) return "%.1f ك.ب".format(kb)
    val mb = kb / 1024.0
    if (mb < 1024) return "%.1f م.ب".format(mb)
    return "%.1f ج.ب".format(mb / 1024.0)
}

private fun deleteRecursively(file: File) {
    if (file.isDirectory) {
        file.listFiles()?.forEach { deleteRecursively(it) }
    }
    file.delete()
}
