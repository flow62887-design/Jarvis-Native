package com.jarvisvoice.app.ui

import android.Manifest
import android.content.pm.PackageManager
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.BugReport
import androidx.compose.material.icons.filled.Mic
import androidx.compose.material.icons.filled.MicOff
import androidx.compose.material.icons.filled.Send
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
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
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import com.jarvisvoice.app.ui.theme.JarvisColors
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * شاشة المحادثة — الشاشة الرئيسية (منقول سلوكها من MainActivity القديمة).
 *
 * - سجل محادثة فقاعي (أنت/جارفيس) يُبنى من بثّ VoiceService عبر ViewModel،
 *   ويُحمَّل أولاً من ذاكرة Room.
 * - الأورب الحي فوق السجل، ومؤشر حالة المايك تحته.
 * - زر بدء/إيقاف جلسة صوتية (يطلب إذن المايك أولاً عند الحاجة)، ومفتاح
 *   الاستماع الدائم، ومبدّل وضع المحرك (أوفلاين/تلقائي/أونلاين).
 * - حقل كتابة أمر: يثبّت الأمر في السجل ويبدأ جلسة (انظر قيد
 *   JarvisViewModel.sendTypedCommand عن تنفيذ الأمر المكتوب).
 * - زرّا الإعدادات والتشخيصات ينقّلان للشاشتين — لا أزرار وهمية (عيب 6).
 */
@Composable
fun ConversationScreen(
    viewModel: JarvisViewModel,
    onNavigateSettings: () -> Unit,
    onNavigateDiagnostics: () -> Unit,
) {
    val state by viewModel.uiState.collectAsState()
    val micLevel by viewModel.micLevel.collectAsState()
    val context = LocalContext.current
    var typedText by remember { mutableStateOf("") }

    val micPermissionLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestPermission(),
    ) { granted ->
        if (granted) {
            viewModel.startSession()
        } else {
            viewModel.setStatus("محتاج إذن المايك من التطبيق عشان أسمعك", isError = true)
        }
    }

    val listState = rememberLazyListState()
    LaunchedEffect(state.transcript.size) {
        if (state.transcript.isNotEmpty()) {
            listState.scrollToItem(state.transcript.lastIndex)
        }
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .padding(horizontal = 16.dp, vertical = 8.dp),
    ) {
        // الترويسة: العنوان + الإعدادات + التشخيصات.
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(
                text = "جارفيس 5.0",
                style = MaterialTheme.typography.headlineSmall,
                modifier = Modifier.weight(1f),
            )
            IconButton(onClick = onNavigateDiagnostics) {
                Icon(Icons.Filled.BugReport, contentDescription = "التشخيصات")
            }
            IconButton(onClick = onNavigateSettings) {
                Icon(Icons.Filled.Settings, contentDescription = "الإعدادات")
            }
        }

        // الأورب الحي + حالة المايك.
        Box(
            modifier = Modifier.fillMaxWidth(),
            contentAlignment = Alignment.Center,
        ) {
            JarvisOrb(rms = micLevel, active = state.listening)
        }
        Text(
            text = when {
                !state.listening -> "متوقف — اضغط زر المايك للبدء"
                micLevel > 0.02f -> "بيسمعك..."
                else -> "سامعك، اتكلم"
            },
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.align(Alignment.CenterHorizontally),
        )
        Text(
            text = state.status,
            style = MaterialTheme.typography.bodyMedium,
            color = if (state.statusIsError) JarvisColors.ErrorRed
            else MaterialTheme.colorScheme.primary,
            modifier = Modifier.align(Alignment.CenterHorizontally),
        )
        if (state.debugLine.isNotEmpty()) {
            Text(
                text = state.debugLine,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.align(Alignment.CenterHorizontally),
            )
        }
        Spacer(modifier = Modifier.height(8.dp))

        // سجل المحادثة.
        LazyColumn(
            state = listState,
            modifier = Modifier.weight(1f),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            if (state.transcript.isEmpty()) {
                item {
                    Text(
                        text = "قول «يا جارفس» أو اضغط زر المايك واتكلم بالعربي.",
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
            items(state.transcript) { line ->
                TranscriptBubble(line)
            }
        }

        // مبدّل وضع المحرك + الاستماع الدائم.
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            EngineMode.entries.forEach { mode ->
                val selected = state.engineMode == mode
                OutlinedButton(
                    onClick = { viewModel.setEngineMode(mode) },
                    colors = if (selected) {
                        ButtonDefaults.outlinedButtonColors(
                            containerColor = MaterialTheme.colorScheme.primaryContainer,
                        )
                    } else {
                        ButtonDefaults.outlinedButtonColors()
                    },
                    modifier = Modifier.weight(1f),
                ) {
                    Text(mode.labelAr, style = MaterialTheme.typography.labelLarge)
                }
            }
        }
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(
                text = "الاستماع الدائم («يا جارفس»)",
                style = MaterialTheme.typography.bodyMedium,
                modifier = Modifier.weight(1f),
            )
            androidx.compose.material3.Switch(
                checked = state.alwaysListening,
                onCheckedChange = { viewModel.setAlwaysListening(it) },
            )
        }

        // زر بدء/إيقاف + حقل كتابة أمر.
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Button(
                onClick = {
                    if (state.listening) {
                        viewModel.stopSession()
                    } else if (ContextCompat.checkSelfPermission(
                            context, Manifest.permission.RECORD_AUDIO,
                        ) == PackageManager.PERMISSION_GRANTED
                    ) {
                        viewModel.startSession()
                    } else {
                        micPermissionLauncher.launch(Manifest.permission.RECORD_AUDIO)
                    }
                },
                modifier = Modifier.height(52.dp),
            ) {
                Icon(
                    if (state.listening) Icons.Filled.MicOff else Icons.Filled.Mic,
                    contentDescription = null,
                    modifier = Modifier.size(20.dp),
                )
                Spacer(modifier = Modifier.width(8.dp))
                Text(if (state.listening) "إيقاف" else "اسمعني")
            }
            Spacer(modifier = Modifier.width(8.dp))
            OutlinedTextField(
                value = typedText,
                onValueChange = { typedText = it },
                placeholder = { Text("اكتب أمراً...") },
                singleLine = true,
                modifier = Modifier.weight(1f),
            )
            IconButton(
                onClick = {
                    viewModel.sendTypedCommand(typedText)
                    typedText = ""
                },
            ) {
                Icon(Icons.Filled.Send, contentDescription = "إرسال الأمر")
            }
        }
        Spacer(modifier = Modifier.height(4.dp))
    }
}

/** فقاعة سطر محادثة واحد. */
@Composable
private fun TranscriptBubble(line: TranscriptLine) {
    val isUser = line.role == TranscriptRole.USER
    val time = SimpleDateFormat("HH:mm", Locale.getDefault()).format(Date(line.timeMillis))
    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = if (isUser) Arrangement.End else Arrangement.Start,
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth(0.85f)
                .background(
                    color = if (isUser) JarvisColors.UserBubble else JarvisColors.JarvisBubble,
                    shape = RoundedCornerShape(16.dp),
                )
                .padding(horizontal = 12.dp, vertical = 8.dp),
        ) {
            Text(
                text = if (isUser) "أنت" else "جارفيس",
                style = MaterialTheme.typography.labelMedium,
                color = MaterialTheme.colorScheme.primary,
            )
            Text(text = line.text, style = MaterialTheme.typography.bodyLarge)
            Text(
                text = time,
                style = MaterialTheme.typography.labelMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
}
