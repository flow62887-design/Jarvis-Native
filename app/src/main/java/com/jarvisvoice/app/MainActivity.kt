package com.jarvisvoice.app

import android.app.Application
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.layout.padding
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.BugReport
import androidx.compose.material.icons.filled.Chat
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material3.Icon
import androidx.compose.material3.NavigationBar
import androidx.compose.material3.NavigationBarItem
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.unit.LayoutDirection
import androidx.core.content.ContextCompat
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.navigation.NavController
import androidx.navigation.compose.NavHost
import androidx.navigation.compose.composable
import androidx.navigation.compose.currentBackStackEntryAsState
import androidx.navigation.compose.rememberNavController
import com.jarvisvoice.app.service.VoiceService
import com.jarvisvoice.app.ui.ConversationScreen
import com.jarvisvoice.app.ui.DiagnosticsScreen
import com.jarvisvoice.app.ui.JarvisViewModel
import com.jarvisvoice.app.ui.SettingsScreen
import com.jarvisvoice.app.voice.SpeakerLockScreen
import com.jarvisvoice.app.ui.theme.JarvisTheme
import com.jarvisvoice.app.util.JarvisLog

/**
 * JarvisVoice 5.0 — MainActivity (Compose + MVVM، عيب 16).
 *
 * تفكيك المونوليث القديم (1,916 سطر): النشاط الآن غلاف نحيف فقط —
 * يسجّل مستقبل بثّ الخدمة، ويملك ViewModel، ويعرض NavHost.
 *
 * المسارات: conversation (الرئيسية) / settings / diagnostics / speaker_lock.
 *
 * عيب 10: مستقبل البث يُسجَّل بـ RECEIVER_NOT_EXPORTED حصراً
 * (ContextCompat.RECEIVER_NOT_EXPORTED). الكود القديم كان يستخدم العلم
 * المصدَّر (قيمته 4) فيسمع أي تطبيق آخر بثّ الخدمة. لا يُستخدم العلم
 * المصدَّر في أي مكان في الواجهة الجديدة.
 *
 * لا أزرار وهمية (عيب 6): كل زر في الشاشات الأربع ينفّذ فعلاً حقيقياً
 * (Intents للخدمة، كتابة prefs، SecureKeyStore، DiagnosticRunner...).
 */
class MainActivity : ComponentActivity() {

    companion object {
        private const val TAG = "MainActivity"
    }

    private lateinit var viewModel: JarvisViewModel

    /**
     * مستقبل بثّ VoiceService (نفس أنواع "type" في VoiceService.send:
     * status/user/model/turn/stopped/debug). يُسلَّم للـ ViewModel كما هو.
     */
    private val serviceReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            val type = intent?.getStringExtra("type") ?: return
            val text = intent.getStringExtra("text") ?: ""
            try {
                viewModel.onServiceEvent(type, text)
            } catch (e: Exception) {
                JarvisLog.e(TAG, "failed to handle service broadcast type=$type", e)
            }
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        viewModel = ViewModelProvider(
            this,
            JarvisViewModelFactory(application),
        )[JarvisViewModel::class.java]

        // عيب 10 — NOT_EXPORTED: بثّ الخدمة داخلي للتطبيق فقط.
        ContextCompat.registerReceiver(
            this,
            serviceReceiver,
            IntentFilter(VoiceService.BROADCAST),
            ContextCompat.RECEIVER_NOT_EXPORTED,
        )

        setContent {
            // التطبيق عربي أولاً: اتجاه RTL على كل الواجهة.
            CompositionLocalProvider(LocalLayoutDirection provides LayoutDirection.Rtl) {
                JarvisTheme {
                    JarvisNavHost(viewModel)
                }
            }
        }
    }

    override fun onResume() {
        super.onResume()
        // الحالات التي قد تغيّرت خارج الواجهة (المفتاح، التسجيل الصوتي...).
        if (::viewModel.isInitialized) {
            viewModel.refresh()
        }
    }

    override fun onDestroy() {
        try {
            unregisterReceiver(serviceReceiver)
        } catch (e: Exception) {
            JarvisLog.e(TAG, "failed to unregister service receiver", e)
        }
        super.onDestroy()
    }
}

/** مصنع الـ ViewModel (يحتاج Application لربط الخدمة والذاكرة). */
private class JarvisViewModelFactory(
    private val application: Application,
) : ViewModelProvider.Factory {
    @Suppress("UNCHECKED_CAST")
    override fun <T : ViewModel> create(modelClass: Class<T>): T {
        if (modelClass.isAssignableFrom(JarvisViewModel::class.java)) {
            return JarvisViewModel(application) as T
        }
        throw IllegalArgumentException("Unknown ViewModel: ${modelClass.name}")
    }
}

private sealed class Destination(
    val route: String,
    val label: String,
    val icon: @Composable () -> Unit,
) {
    data object Conversation : Destination(
        "conversation", "المحادثة",
        { Icon(Icons.Filled.Chat, contentDescription = "المحادثة") },
    )

    data object Settings : Destination(
        "settings", "الإعدادات",
        { Icon(Icons.Filled.Settings, contentDescription = "الإعدادات") },
    )

    data object Diagnostics : Destination(
        "diagnostics", "التشخيصات",
        { Icon(Icons.Filled.BugReport, contentDescription = "التشخيصات") },
    )
}

@Composable
private fun JarvisNavHost(viewModel: JarvisViewModel) {
    val navController = rememberNavController()
    val bottomDestinations = listOf(
        Destination.Conversation,
        Destination.Settings,
        Destination.Diagnostics,
    )
    Scaffold(
        bottomBar = {
            NavigationBar {
                val backStackEntry by navController.currentBackStackEntryAsState()
                val currentRoute = backStackEntry?.destination?.route
                bottomDestinations.forEach { destination ->
                    NavigationBarItem(
                        selected = currentRoute == destination.route,
                        onClick = { navController.navigateTo(destination.route) },
                        icon = destination.icon,
                        label = { Text(destination.label) },
                    )
                }
            }
        },
    ) { padding ->
        NavHost(
            navController = navController,
            startDestination = Destination.Conversation.route,
            modifier = Modifier.padding(padding),
        ) {
            composable(Destination.Conversation.route) {
                ConversationScreen(
                    viewModel = viewModel,
                    onNavigateSettings = { navController.navigateTo(Destination.Settings.route) },
                    onNavigateDiagnostics = {
                        navController.navigateTo(Destination.Diagnostics.route)
                    },
                )
            }
            composable(Destination.Settings.route) {
                SettingsScreen(
                    viewModel = viewModel,
                    onNavigateSpeakerLock = { navController.navigate("speaker_lock") },
                )
            }
            composable(Destination.Diagnostics.route) {
                DiagnosticsScreen()
            }
            composable("speaker_lock") {
                // Phase 3 integration: the single enrollment screen is the
                // new-policy one in voice/ (7 takes, per-action gating,
                // short commands accepted). The old ui/ duplicate was deleted.
                SpeakerLockScreen(onStopListening = { viewModel.stopSession() })
            }
        }
    }
}

private fun NavController.navigateTo(route: String) {
    navigate(route) {
        popUpTo(graph.startDestinationId) { saveState = true }
        launchSingleTop = true
        restoreState = true
    }
}
