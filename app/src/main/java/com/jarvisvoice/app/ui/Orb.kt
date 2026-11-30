package com.jarvisvoice.app.ui

import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.unit.dp
import com.jarvisvoice.app.ui.theme.JarvisColors
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.sin

/**
 * أورب جارفيس — Compose، منقول سلوكياً من OrbView.java القديم (قراءة فقط).
 *
 * ما حُفظ من القديم:
 * - الحلقة الخارجية + 48 شرطة دائرية + فقاعة متموّجة (72 نقطة،
 *   sin(5θ+phase)·0.09 + sin(3θ−1.3·phase)·0.05) + توهج دائري + أيقونة
 *   مايك في المنتصف، وبنفس الألوان (حلقة 7FB6D9، موجة A8D8EA،
 *   توهج 17324D، مايك 12293D).
 * - الطور يتقدم بسرعة 2.2 راد/ثانية أثناء النشاط (كما في onDraw القديم).
 *
 * ما هو جديد وحقيقي (عيب ب-6):
 * - [rms] هو مستوى المايك الحي من SpeechGate.lastRms (يمرّره ViewModel):
 *   حلقة نابضة تتسع مع الصوت + أعمدة موجة أسفل الأورب يتناسب ارتفاعها
 *   مع RMS. عند الصمت يبقى تنفّس هادئ بطيء فقط، بلا موجة مفتعلة.
 */
@Composable
fun JarvisOrb(
    rms: Float,
    active: Boolean,
    modifier: Modifier = Modifier,
) {
    // مستوى الصوت مطبَّع: كلام عادي RMS ~0.01..0.1.
    val level = (rms / 0.08f).coerceIn(0f, 1f)

    val transition = rememberInfiniteTransition(label = "orb")
    // الطور: دورة كاملة كل ~2.85 ثانية ≈ 2.2 راد/ث (مثل القديم).
    val phase by transition.animateFloat(
        initialValue = 0f,
        targetValue = (2 * PI).toFloat(),
        animationSpec = infiniteRepeatable(
            animation = tween(durationMillis = 2850, easing = LinearEasing),
            repeatMode = RepeatMode.Restart,
        ),
        label = "orb-phase",
    )
    // تنفّس هادئ بطيء عند الصمت.
    val breath by transition.animateFloat(
        initialValue = 0f,
        targetValue = (2 * PI).toFloat(),
        animationSpec = infiniteRepeatable(
            animation = tween(durationMillis = 4000, easing = LinearEasing),
            repeatMode = RepeatMode.Restart,
        ),
        label = "orb-breath",
    )

    Column(modifier = modifier) {
        Canvas(modifier = Modifier.size(220.dp)) {
            val cx = size.width / 2f
            val cy = size.height / 2f
            val rMax = minOf(cx, cy) - 8.dp.toPx()
            // النبض: يتسع مع الصوت، وتنفّس ±3% عند الصمت.
            val pulse = 1f + 0.10f * level + 0.03f * sin(breath).toFloat()
            val r = rMax * pulse

            // التوهج.
            drawCircle(
                brush = Brush.radialGradient(
                    colors = listOf(JarvisColors.GlowNavy, Color.Transparent),
                    center = Offset(cx, cy),
                    radius = r * 0.55f,
                ),
                radius = r * 0.55f,
                center = Offset(cx, cy),
            )
            // الحلقة الخارجية.
            drawCircle(
                color = JarvisColors.CyanRing,
                radius = r,
                center = Offset(cx, cy),
                style = Stroke(width = 1.5.dp.toPx()),
            )
            // حلقة النبض الثانية — تظهر فقط مع الصوت.
            if (level > 0.05f) {
                drawCircle(
                    color = JarvisColors.CyanWave.copy(alpha = 0.35f * level),
                    radius = r * (1.04f + 0.05f * level),
                    center = Offset(cx, cy),
                    style = Stroke(width = 2.dp.toPx()),
                )
            }
            // 48 شرطة دائرية (مثل القديم: من 0.86r إلى 0.80r).
            val tickColor = Color(0xFF3E5C76)
            for (i in 0 until 48) {
                val angle = (i * 2 * PI / 48).toFloat()
                val cosA = cos(angle)
                val sinA = sin(angle)
                drawLine(
                    color = tickColor,
                    start = Offset(cx + 0.86f * r * cosA, cy + 0.86f * r * sinA),
                    end = Offset(cx + 0.80f * r * cosA, cy + 0.80f * r * sinA),
                    strokeWidth = 1.dp.toPx(),
                )
            }
            // الفقاعة المتموّجة (72 نقطة، نفس معادلة القديم).
            val blobBase = 0.52f * rMax
            val blobPath = Path()
            for (i in 0..72) {
                val angle = (i * 2 * PI / 72).toFloat()
                val radius = blobBase * (
                    1.0 + sin(5.0 * angle + phase) * 0.09 +
                        sin(3.0 * angle - phase * 1.3) * 0.05
                    ).toFloat()
                val x = cx + radius * cos(angle)
                val y = cy + radius * sin(angle)
                if (i == 0) blobPath.moveTo(x, y) else blobPath.lineTo(x, y)
            }
            blobPath.close()
            drawPath(
                path = blobPath,
                color = JarvisColors.CyanWave,
                style = Stroke(width = 2.dp.toPx()),
            )
            // أيقونة مايك في المنتصف (مستطيل + قوس، مثل القديم).
            val micW = 0.15f * rMax
            val micH = 0.24f * rMax
            val micDy = -0.04f * rMax
            drawRoundRect(
                color = JarvisColors.MicDark,
                topLeft = Offset(cx - micW, cy - micH + micDy),
                size = androidx.compose.ui.geometry.Size(micW * 2, micH * 2),
                cornerRadius = androidx.compose.ui.geometry.CornerRadius(micW, micW),
            )
            drawArc(
                color = JarvisColors.MicDark,
                startAngle = 15f,
                sweepAngle = 150f,
                useCenter = false,
                topLeft = Offset(cx - 0.95f * micW, cy - 0.55f * micH + micDy),
                size = androidx.compose.ui.geometry.Size(1.9f * micW, 1.17f * micH),
                style = Stroke(width = 2.5.dp.toPx(), cap = StrokeCap.Round),
            )
            // نقطة حالة صغيرة: خضراء عند النشاط، رمادية عند التوقف.
            drawCircle(
                color = if (active) JarvisColors.OkGreen else JarvisColors.TextSecondary,
                radius = 5.dp.toPx(),
                center = Offset(cx, cy + r * 0.72f),
            )
        }
        // أعمدة الموجة الحية أسفل الأورب — ارتفاعها من RMS الحقيقي.
        WaveformBars(rms = rms, phase = phase, modifier = Modifier.width(220.dp).height(44.dp))
    }
}

/** 24 عمود موجة؛ ارتفاع كل عمود = قاعدة صغيرة + RMS × تموّج حتمي. */
@Composable
private fun WaveformBars(rms: Float, phase: Float, modifier: Modifier = Modifier) {
    val level = (rms / 0.08f).coerceIn(0f, 1f)
    Canvas(modifier = modifier) {
        val barCount = 24
        val gap = 3.dp.toPx()
        val barWidth = (size.width - gap * (barCount - 1)) / barCount
        val centerY = size.height / 2f
        for (i in 0 until barCount) {
            // تموّج حتمي (بلا عشوائية) حتى لا يرتجف العمود عبثاً.
            val wave = 0.3f + 0.7f * abs(sin(i * 1.7f + phase * 1.5f))
            // عند الصمت: قاعدة 8% فقط (خط هادئ)؛ مع الصوت ترتفع حتى كامل الارتفاع.
            val height = size.height * (0.08f + 0.92f * level * wave)
            val x = i * (barWidth + gap)
            drawLine(
                color = JarvisColors.CyanWave.copy(alpha = 0.45f + 0.55f * level),
                start = Offset(x + barWidth / 2f, centerY - height / 2f),
                end = Offset(x + barWidth / 2f, centerY + height / 2f),
                strokeWidth = barWidth,
                cap = StrokeCap.Round,
            )
        }
    }
}
