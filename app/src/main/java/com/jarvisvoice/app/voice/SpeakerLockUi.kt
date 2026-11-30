package com.jarvisvoice.app.voice

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaRecorder
import android.os.Handler
import android.os.Looper
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.tooling.preview.Preview
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import com.jarvisvoice.app.device.SpeakerDsp
import com.jarvisvoice.app.util.JarvisLog

/**
 * Compose UI for the experimental SpeakerLock (defect 13, Phase 3).
 *
 * Replaces the 4.21.7 `SpeakerLockUi.java` dialogs (reference only — that
 * file is never modified). Same enrollment flow (7 takes x 5 s, outlier
 * take re-recorded, averaged embedding saved encrypted), but:
 * - there is NO follow-up-window duration setting any more: the long
 *   10/20/45/90 s blanket window is gone (see [SpeakerLock] policy), so
 *   the UI does not offer it;
 * - short commands are no longer rejected — the notes say so plainly;
 * - the screen is plain Compose state (no ViewModel): the Phase 3 UI
 *   worker can host [SpeakerLockScreen] in the settings graph and pass
 *   [onStopListening] to silence the service while the mic is captured.
 *
 * Recording runs on a plain background thread (5 s capture, same as the
 * Java original) and posts results to the main thread; nothing here keeps
 * a reference to an Activity beyond the composable's lifetime.
 */
private const val TAG_UI = "SpeakerLockUi"

/** Enrollment prompts (same 7 as the 4.21.7 UI). Any normal sentence works. */
private val ENROLLMENT_PROMPTS = listOf(
    "زوّد الصوت شوية وبعدين افتح الواتساب",
    "اتصل بماما وقولها إني جاي متأخر النهاردة",
    "شغّل الكشاف وبعد كده اقفله بعد دقيقة",
    "افتح يوتيوب وابحث عن أغاني مصرية قديمة",
    "كام الساعة دلوقتي وإيه حالة الجو النهاردة",
    "ارجع للشاشة الرئيسية وبعدين افتح الإعدادات",
    "وقّف المنبه واظبط مؤقت على عشر دقايق",
)

private const val ENROLLMENT_TAKES = 7
private const val CAPTURE_SECONDS = 5

/** Minimum speech in one enrollment take (2.5 s, as in the Java original). */
private const val MIN_ENROLL_SPEECH = 40_000

private sealed interface CaptureResult {
    data class Ok(val pcm: FloatArray) : CaptureResult
    data class Error(val message: String) : CaptureResult
}

/** Records [CAPTURE_SECONDS] of mic audio (16 kHz mono float). Blocking — call off the main thread. */
private fun captureVoice(context: Context): CaptureResult {
    if (ContextCompat.checkSelfPermission(context, Manifest.permission.RECORD_AUDIO) !=
        PackageManager.PERMISSION_GRANTED
    ) {
        return CaptureResult.Error("محتاج إذن الميكروفون الأول")
    }
    var rec: AudioRecord? = null
    return try {
        val minBuffer = AudioRecord.getMinBufferSize(
            16000, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT,
        )
        rec = AudioRecord(
            MediaRecorder.AudioSource.MIC,
            16000,
            AudioFormat.CHANNEL_IN_MONO,
            AudioFormat.ENCODING_PCM_16BIT,
            maxOf(minBuffer, 16384),
        )
        if (rec.state != AudioRecord.STATE_INITIALIZED) {
            return CaptureResult.Error("الميك مش متاح. اقفل أي حاجة بتسمع وجرّب تاني.")
        }
        val shorts = ShortArray(16000 * CAPTURE_SECONDS)
        rec.startRecording()
        var got = 0
        while (got < shorts.size) {
            val r = rec.read(shorts, got, shorts.size - got)
            if (r <= 0) break
            got += r
        }
        try {
            rec.stop()
        } catch (e: Exception) {
            JarvisLog.w(TAG_UI, "recorder stop failed", e)
        }
        val pcm = FloatArray(shorts.size) { i ->
            if (i < got) shorts[i] / 32768.0f else 0.0f
        }
        CaptureResult.Ok(pcm)
    } catch (e: Exception) {
        JarvisLog.w(TAG_UI, "voice capture failed", e)
        CaptureResult.Error("حصل خطأ في التسجيل: ${e.javaClass.simpleName}")
    } finally {
        try {
            rec?.release()
        } catch (e: Exception) {
            JarvisLog.w(TAG_UI, "recorder release failed", e)
        }
    }
}

/** Runs [captureVoice] on a background thread and delivers the result on the main thread. */
private fun captureOnThread(context: Context, onResult: (CaptureResult) -> Unit) {
    val main = Handler(Looper.getMainLooper())
    Thread({
        val result = captureVoice(context)
        main.post { onResult(result) }
    }, "speakerlock-capture").start()
}

/**
 * Entry point for the settings graph: status + toggle + sensitivity +
 * enroll / test / clear + notes. Set [onStopListening] to stop the
 * voice service's listening while a capture runs.
 */
@Composable
fun SpeakerLockScreen(onStopListening: () -> Unit = {}) {
    val context = LocalContext.current
    var enrolled by remember { mutableStateOf(false) }
    var enabled by remember { mutableStateOf(false) }
    var sensitivity by remember { mutableIntStateOf(1) }
    var status by remember { mutableStateOf("") }
    var showEnrollment by remember { mutableStateOf(false) }
    var confirmClear by remember { mutableStateOf(false) }
    var testing by remember { mutableStateOf(false) }
    var testResult by remember { mutableStateOf<String?>(null) }

    fun refresh() {
        enrolled = SpeakerLock.isEnrolled(context)
        enabled = SpeakerLock.enabled(context)
        sensitivity = SpeakerLock.sensitivityIndex(context)
    }

    LaunchedEffect(Unit) { refresh() }

    if (showEnrollment) {
        SpeakerLockEnrollmentContent(
            onStopListening = onStopListening,
            onFinished = { message ->
                showEnrollment = false
                status = message
                refresh()
            },
            onCancel = {
                showEnrollment = false
                refresh()
            },
        )
        return
    }

    if (confirmClear) {
        AlertDialog(
            onDismissRequest = { confirmClear = false },
            title = { Text("امسح تسجيل صوتي؟") },
            text = { Text("هيمسح البصمة المشفرة وهيطفي التحقق من الصوت.") },
            confirmButton = {
                TextButton(onClick = {
                    confirmClear = false
                    SpeakerLock.clearEnrollment(context)
                    status = "اتمسح تسجيل الصوت والتحقق اتطفى"
                    refresh()
                }) { Text("امسح") }
            },
            dismissButton = {
                TextButton(onClick = { confirmClear = false }) { Text("إلغاء") }
            },
        )
    }

    Column(
        modifier = Modifier.padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Text("التحقق من الصوت (تجريبي)", style = MaterialTheme.typography.titleLarge)
        Text(
            "الحالة: " + when {
                !enrolled -> "مفيش تسجيل صوتي"
                enabled -> "شغّال — الأوامر بتتنفذ لو الصوت صوتك"
                else -> "مسجّل بس مطفي"
            } + if (SpeakerLock.lastScore >= 0) " — آخر درجة: ${SpeakerLock.f2(SpeakerLock.lastScore)}" else "",
            style = MaterialTheme.typography.bodyMedium,
        )

        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text("التحقق من الصوت")
            Switch(
                checked = enabled,
                onCheckedChange = { want ->
                    if (want && !enrolled) {
                        status = "سجّل صوتك الأول"
                        return@Switch
                    }
                    if (SpeakerLock.setEnabled(context, want)) {
                        enabled = want
                        status = if (want) "شغّال: الأوامر بتتنفذ لو الصوت صوتك" else "التحقق اتطفى"
                    } else {
                        status = "مقدرتش أغيّر الإعداد"
                    }
                },
            )
        }

        Text("الحساسية", style = MaterialTheme.typography.titleMedium)
        SpeakerLock.THRESHOLD_LABELS.forEachIndexed { index, label ->
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                RadioButton(
                    selected = sensitivity == index,
                    onClick = {
                        SpeakerLock.setSensitivityIndex(context, index)
                        sensitivity = index
                    },
                )
                Text(label)
            }
        }

        Button(
            onClick = { showEnrollment = true },
            modifier = Modifier.fillMaxWidth(),
        ) {
            Text(if (enrolled) "سجّل صوتك من جديد ($ENROLLMENT_TAKES أوامر)" else "سجّل صوتك ($ENROLLMENT_TAKES أوامر عادية)")
        }
        OutlinedButton(
            onClick = {
                if (!enrolled) {
                    status = "سجّل صوتك الأول"
                    return@OutlinedButton
                }
                testing = true
                testResult = "اتكلم دلوقتي بأي أمر عادي لمدة $CAPTURE_SECONDS ثواني..."
                onStopListening()
                captureOnThread(context) { result ->
                    testing = false
                    testResult = when (result) {
                        is CaptureResult.Error -> result.message
                        is CaptureResult.Ok -> {
                            try {
                                val speech = SpeakerDsp.trimSilence(result.pcm)
                                val score = SpeakerLock.testScore(context, speech)
                                val effective = SpeakerLock.thresholdFor(
                                    speech.size,
                                    SpeakerLock.threshold(context),
                                    sensitive = false,
                                )
                                "الدرجة: ${SpeakerLock.f2(score)}\n" +
                                    "الكلام: ${SpeakerLock.f2(speech.size / 16000.0f)} ثانية\n" +
                                    "العتبة: ${SpeakerLock.f2(effective)}" +
                                    (if (speech.size < SpeakerLock.LONG_ENOUGH) " (أمر قصير — عتبة مخفّضة)" else "") +
                                    "\n" + if (score >= effective) "كانت هتعدي" else "كانت هتتقفل"
                            } catch (e: IllegalArgumentException) {
                                "الكلام قصير أو واطي. اتكلم جملة أطول وبصوت أعلى."
                            } catch (e: Exception) {
                                "حصل خطأ: ${e.javaClass.simpleName}"
                            }
                        }
                    }
                }
            },
            modifier = Modifier.fillMaxWidth(),
            enabled = !testing,
        ) {
            Text("جرّب صوتك: اتكلم $CAPTURE_SECONDS ثواني واعرض الدرجة")
        }
        testResult?.let { Text(it, style = MaterialTheme.typography.bodyMedium) }

        OutlinedButton(
            onClick = { confirmClear = true },
            modifier = Modifier.fillMaxWidth(),
            enabled = enrolled,
        ) {
            Text("امسح تسجيل صوتي")
        }

        if (status.isNotEmpty()) {
            Text(status, style = MaterialTheme.typography.bodyMedium)
        }

        Spacer(modifier = Modifier.height(4.dp))
        SpeakerLockNotesCard()
    }
}

/**
 * Enrollment flow: 7 takes of 5 s each. A take that disagrees with the
 * others is re-recorded; the averaged embedding is saved encrypted and
 * the lock is enabled. The caller returns via [onFinished] (with a
 * success message) or [onCancel].
 */
@Composable
fun SpeakerLockEnrollmentContent(
    onStopListening: () -> Unit,
    onFinished: (String) -> Unit,
    onCancel: () -> Unit,
) {
    val context = LocalContext.current
    var step by remember { mutableIntStateOf(0) }
    var takes by remember { mutableStateOf<Array<FloatArray?>>(arrayOfNulls(ENROLLMENT_TAKES)) }
    var status by remember { mutableStateOf("") }
    var recording by remember { mutableStateOf(false) }

    fun finishEnrollment() {
        val embeddings = takes.filterNotNull()
        if (embeddings.size < ENROLLMENT_TAKES) return
        val worst = SpeakerLock.outlierTake(embeddings)
        if (worst >= 0) {
            val updated = takes.copyOf()
            updated[worst] = null
            takes = updated
            step = worst
            status = "الأمر رقم ${worst + 1} مختلف عن الباقي (دوشة أو صوت تاني). هنعيده."
            return
        }
        val average = SpeakerLock.averageEnrollment(embeddings)
        try {
            SpeakerLock.saveEnrollment(context, average)
            SpeakerLock.setEnabled(context, true)
            var lowest = 1.0f
            for (embedding in embeddings) {
                lowest = minOf(lowest, SpeakerDsp.cosine(embedding, average))
            }
            onFinished(
                "اتسجل والتحقق شغّال. أقل تطابق بين تسجيلاتك وبصمتك: ${SpeakerLock.f2(lowest)}. " +
                    "جرّب «جرّب صوتك» وبعدين شغّل الميك.",
            )
        } catch (e: Exception) {
            JarvisLog.w(TAG_UI, "saving enrollment failed", e)
            status = "مقدرتش أحفظ التسجيل: ${e.javaClass.simpleName}"
        }
    }

    fun recordStep() {
        if (recording) return
        recording = true
        status = "اتكلم دلوقتي..."
        onStopListening()
        captureOnThread(context) { result ->
            recording = false
            when (result) {
                is CaptureResult.Error -> status = result.message
                is CaptureResult.Ok -> {
                    val speech = SpeakerDsp.trimSilence(result.pcm)
                    if (speech.size < MIN_ENROLL_SPEECH) {
                        status = "الكلام قصير أو واطي (محتاج حوالي ثانيتين ونص على الأقل). " +
                            "كرر الأمر كامل وبصوت أعلى."
                        return@captureOnThread
                    }
                    try {
                        val embedding = SpeakerLock.embed(context, speech)
                        val updated = takes.copyOf()
                        updated[step] = embedding
                        takes = updated
                        if (step + 1 < ENROLLMENT_TAKES) {
                            step += 1
                            status = ""
                        } else {
                            finishEnrollment()
                        }
                    } catch (e: Exception) {
                        JarvisLog.w(TAG_UI, "enrollment take failed", e)
                        status = "حصل خطأ في التسجيل: ${e.javaClass.simpleName}"
                    }
                }
            }
        }
    }

    Column(
        modifier = Modifier.padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Text("تسجيل صوتك", style = MaterialTheme.typography.titleLarge)
        Text(
            "الأمر ${step + 1} من $ENROLLMENT_TAKES. اضغط ابدأ وقول بصوتك العادي:",
            style = MaterialTheme.typography.bodyMedium,
        )
        Text(
            "«${ENROLLMENT_PROMPTS[step]}»",
            style = MaterialTheme.typography.titleMedium,
        )
        Text(
            "(هيسمع $CAPTURE_SECONDS ثواني. تقدر تقول أي أمر بتستعمله بدل الجملة، المهم يكون كلام عادي وطويل شوية)",
            style = MaterialTheme.typography.bodySmall,
        )
        LinearProgressIndicator(
            progress = { step.toFloat() / ENROLLMENT_TAKES },
            modifier = Modifier.fillMaxWidth(),
        )
        Button(
            onClick = { recordStep() },
            modifier = Modifier.fillMaxWidth(),
            enabled = !recording,
        ) {
            Text(if (recording) "بيسمع..." else "ابدأ")
        }
        if (status.isNotEmpty()) {
            Text(status, style = MaterialTheme.typography.bodyMedium)
        }
        OutlinedButton(
            onClick = onCancel,
            modifier = Modifier.fillMaxWidth(),
        ) {
            Text("إلغاء")
        }
    }
}

/** Honest notes about what the lock does and does not guarantee (Phase 3 policy). */
@Composable
fun SpeakerLockNotesCard() {
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Text("ملاحظات", style = MaterialTheme.typography.titleMedium)
        Text(
            "تجريبي. ده مش أمان كامل: بيقلل إن حد تاني في الأوضة يشغّل الأوامر، " +
                "لكن ممكن حد يعدّي أحيانًا، وتسجيل لصوتك ممكن يعدّي.\n\n" +
                "النافذة المفتوحة الطويلة اتلغت: مفيش 20 ثانية يعدّي فيها أي صوت. " +
                "الأوامر الحساسة (اتصال، إرسال، حذف، تغيير إعدادات، دفع) بتتحقق من صوتك " +
                "من التسجيل الحالي في كل مرة. الأوامر العادية ممكن تعدّي من جلسة قصيرة " +
                "(5 ثواني بس) بعد أمر اتحقق منه، وفي نفس المحادثة بس.\n\n" +
                "الأوامر القصيرة زي «ولّع الكشاف» بتتحقق من الصوت اللي موجود (من 0.4 ثانية) " +
                "بعتبة مخفّضة — مش بتترفض.\n\n" +
                "التسجيل: بتقول 7 أوامر عادية مرة واحدة، والبصمة بتتحفظ مشفّرة على الجهاز بس " +
                "(مفيش نت).\n\n" +
                "النموذج: WeSpeaker CAM++ (VoxCeleb) بترخيص CC BY 4.0 للأوزان وApache-2.0 للكود. " +
                "ONNX Runtime ترخيص MIT. النموذج متدرب على إنجليزي وصيني، ودقته على صوتك " +
                "لسه مش متقاسة. استخدم «جرّب صوتك» عشان تشوف الدرجة وتظبط الحساسية.",
            style = MaterialTheme.typography.bodySmall,
        )
    }
}

@Preview(showBackground = true)
@Composable
private fun SpeakerLockNotesPreview() {
    MaterialTheme {
        SpeakerLockNotesCard()
    }
}
