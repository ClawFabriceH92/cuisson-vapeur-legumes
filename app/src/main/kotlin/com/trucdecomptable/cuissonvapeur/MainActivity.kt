package com.trucdecomptable.cuissonvapeur

import android.Manifest
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.activity.viewModels
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.Surface
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.Modifier
import androidx.core.content.ContextCompat
import androidx.core.splashscreen.SplashScreen.Companion.installSplashScreen
import com.trucdecomptable.cuissonvapeur.data.local.entity.ThemeMode
import com.trucdecomptable.cuissonvapeur.ui.AppRoot
import com.trucdecomptable.cuissonvapeur.ui.MainViewModel
import com.trucdecomptable.cuissonvapeur.ui.theme.CuissonVapeurTheme
import dagger.hilt.android.AndroidEntryPoint

/**
 * Single-activity host for the whole Compose UI graph (spec §5's screen
 * tree), except [com.trucdecomptable.cuissonvapeur.ui.screens.alarme.AlarmActivity]
 * (EF-23's full-screen alarm gets its own Activity so it can be launched
 * over the lock screen independently of this one's task/back-stack).
 */
@AndroidEntryPoint
class MainActivity : ComponentActivity() {

    private val viewModel: MainViewModel by viewModels()

    /**
     * Report §4.2/P0: Android 13+ hides every notification — including the
     * end-of-cooking full-screen alarm — until POST_NOTIFICATIONS is
     * granted. Asked once on launch; if refused, AppRoot shows a banner
     * linking to the system notification settings.
     */
    private val requestNotifications =
        registerForActivityResult(ActivityResultContracts.RequestPermission()) { /* banner reflects the result */ }

    override fun onCreate(savedInstanceState: Bundle?) {
        installSplashScreen()
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS) !=
            PackageManager.PERMISSION_GRANTED
        ) {
            requestNotifications.launch(Manifest.permission.POST_NOTIFICATIONS)
        }

        setContent {
            val themeMode by viewModel.themeMode.collectAsState(initial = ThemeMode.SYSTEM)

            CuissonVapeurTheme(themeMode = themeMode) {
                Surface(modifier = Modifier.fillMaxSize()) {
                    AppRoot()
                }
            }
        }
    }
}
