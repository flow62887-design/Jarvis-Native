package com.jarvisvoice.app.ui

import android.Manifest
import android.content.pm.PackageManager
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import com.jarvisvoice.app.diag.DiagnosticRunner
import com.jarvisvoice.app.offline.OfflineReadiness
import com.jarvisvoice.app.offline.OfflineStt
import com.jarvisvoice.app.ui.theme.JarvisColors
import com.jarvisvoice.app.util.JarvisLog
import java.io.File

/**
 * شاشة التشخيصات — كلها قراءات حقيقية، بلا أرقام مصطنعة:
 *
 * - "تشغيل الفحص الكامل" يشغّل DiagnosticRunner.run (الخطوات 1..5:
 *   جهاز، ملفات موديل، سرعة STT حقيقية، شبكة، بدء TTS) وتظهر سطوره
 *   كما تصل، ويُحفظ التقرير في filesDir/diagnostic.txt.
 * - فحص الموديل: OfflineStt.checkReadiness (نفس فحص الخدمة).
 * - حالة الأذونات: RECORD_AUDIO وCAMERA وCALL_PHONE وPOST_NOTIFICATIONS
 *   من النظام مباشرة.
 * - عارض الملفات: diagnostic.txt + سجل الأخطاء jarvis_errors.log
 *   (الملف المحدود 64KB الذي يكتبه JarvisLog.e). ملاحظة صريحة: لا يوجد
 *   ملف crash.log في المرحلة 2 — إن وُجد ملف بهذا الاسم يُعرض، وإلا
 *   يُقال ذلك بوضوح بدل اختلاق محتوى.
 */
@Composable
fun DiagnosticsScreen() {
    val context = LocalContext.current
    val lines = remember { mutableStateListOf<String>() }
    var running by remember { mutableStateOf(false) }
    var done by remember { mutableStateOf(false) }
    var modelStatus by remember { mutableStateOf("") }
    var permissionsText by remember { mutableStateOf("") }
    var diagnosticFile by remember { mutableStateOf("") }
    var errorLog by remember { mutableStateOf("") }
    var crashLog by remember { mutableStateOf("") }
    var showDiagnosticFile by remember { mutableStateOf(false) }
    var showErrorLog by remember { mutableStateOf(false) }
    var showCrashLog by remember { mutableStateOf(false) }

    fun refreshStaticChecks() {
        modelStatus = when (val r = OfflineStt.checkReadiness(context)) {
            is OfflineReadiness.ReadinessResult.Ready ->
                "الموديل جاهز (${OfflineReadiness.REQUIRED_MODEL_FILES.size} ملفات)"
            is OfflineReadiness.ReadinessResult.Missing ->
                "موديل ناقص: ${r.files.joinToString("، ")}"
        }
        val perms = listOf(
            Manifest.permission.RECORD_AUDIO to "المايك",
            Manifest.permission.CAMERA to "الكاميرا (الكشاف)",
            Manifest.permission.CALL_PHONE to "الاتصال",
            Manifest.permission.POST_NOTIFICATIONS to "الإشعارات",
        )
        permissionsText = perms.joinToString("\n") { (perm, label) ->
            val granted = ContextCompat.checkSelfPermission(context, perm) ==
                PackageManager.PERMISSION_GRANTED
            "$label: ${if (granted) "ممنوح ✓" else "غير ممنوح ✗"}"
        }
    }

    fun readTail(file: File, maxChars: Int = 6000): String {
        return try {
            if (!file.isFile) return "الملف غير موجود بعد."
            val text = file.readText()
            if (text.isEmpty()) "الملف فارغ." else text.takeLast(maxChars)
        } catch (e: Exception) {
            JarvisLog.e("DiagnosticsScreen", "failed to read ${file.name}", e)
            "تعذّر القراءة: ${e.message}"
        }
    }

    fun refreshFiles() {
        diagnosticFile = readTail(File(context.filesDir, "diagnostic.txt"))
        // اسم الملف الحقيقي الذي يكتبه JarvisLog.e (الثابت خاص في JarvisLog).
        errorLog = readTail(File(context.filesDir, "jarvis_errors.log"))
        val crashFile = File(context.filesDir, "crash.log")
        crashLog = if (crashFile.isFile) readTail(crashFile)
        else "لا يوجد ملف crash.log على الجهاز — سجل الأخطاء الفعلي هو jarvis_errors.log أعلاه."
    }

    LaunchedEffect(Unit) {
        refreshStaticChecks()
        refreshFiles()
    }

    LazyColumn(
        modifier = Modifier
            .fillMaxSize()
            .padding(horizontal = 16.dp, vertical = 8.dp),
    ) {
        item {
            Text("التشخيصات", style = MaterialTheme.typography.headlineSmall)
            Text(
                text = "الفحص يقيس سرعة السمع الحقيقية (عيّنة صوت 2 ثوانٍ عبر الموديل) — بلا أرقام دقة مصطنعة.",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            Spacer(modifier = Modifier.height(8.dp))
            Button(
                onClick = {
                    if (running) return@Button
                    lines.clear()
                    running = true
                    done = false
                    DiagnosticRunner.run(context, object : DiagnosticRunner.Out {
                        override fun line(text: String) {
                            lines.add(text)
                        }

                        override fun done() {
                            running = false
                            done = true
                            refreshFiles()
                        }
                    })
                },
                enabled = !running,
            ) {
                Text(if (running) "الفحص شغال..." else "تشغيل الفحص الكامل")
            }
            if (running) {
                Spacer(modifier = Modifier.height(8.dp))
                CircularProgressIndicator()
            }
            if (done) {
                Text(
                    text = "اكتمل الفحص — التقرير الكامل محفوظ في diagnostic.txt أدناه.",
                    style = MaterialTheme.typography.bodyMedium,
                    color = JarvisColors.OkGreen,
                )
            }
        }
        items(lines) { line ->
            Text(
                text = line,
                style = MaterialTheme.typography.bodyMedium,
                modifier = Modifier.padding(vertical = 2.dp),
            )
        }
        item {
            SectionTitle("فحوصات سريعة")
            Text(modelStatus, style = MaterialTheme.typography.bodyMedium)
            Spacer(modifier = Modifier.height(8.dp))
            Text("الأذونات:", style = MaterialTheme.typography.titleMedium)
            Text(permissionsText, style = MaterialTheme.typography.bodyMedium)
            OutlinedButton(onClick = { refreshStaticChecks() }) { Text("تحديث الفحوصات") }
        }
        item {
            SectionTitle("ملف التقرير (diagnostic.txt)")
            Row {
                OutlinedButton(onClick = {
                    showDiagnosticFile = !showDiagnosticFile
                    if (showDiagnosticFile) refreshFiles()
                }) {
                    Text(if (showDiagnosticFile) "إخفاء التقرير" else "عرض التقرير")
                }
            }
            if (showDiagnosticFile) {
                Text(diagnosticFile, style = MaterialTheme.typography.bodySmall)
            }
        }
        item {
            SectionTitle("سجل الأخطاء (jarvis_errors.log)")
            Text(
                text = "يكتب فيه JarvisLog.e فقط، وبحد أقصى 64KB (الأقدم يُحذف).",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            OutlinedButton(onClick = {
                showErrorLog = !showErrorLog
                if (showErrorLog) refreshFiles()
            }) {
                Text(if (showErrorLog) "إخفاء السجل" else "عرض السجل")
            }
            if (showErrorLog) {
                Text(errorLog, style = MaterialTheme.typography.bodySmall)
            }
        }
        item {
            SectionTitle("سجل الأعطال (crash.log)")
            OutlinedButton(onClick = {
                showCrashLog = !showCrashLog
                if (showCrashLog) refreshFiles()
            }) {
                Text(if (showCrashLog) "إخفاء" else "عرض")
            }
            if (showCrashLog) {
                Text(crashLog, style = MaterialTheme.typography.bodySmall)
            }
            Spacer(modifier = Modifier.height(24.dp))
        }
    }
}
