package io.github.user4ooksk.stopcard.ui

import android.content.Context
import android.content.Intent
import android.graphics.Color
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.SystemBarStyle
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.viewModels
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.core.splashscreen.SplashScreen.Companion.installSplashScreen
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.initializer
import androidx.lifecycle.viewmodel.viewModelFactory
import io.github.user4ooksk.stopcard.R
import io.github.user4ooksk.stopcard.data.SettingsRepository.LoadState
import io.github.user4ooksk.stopcard.graph
import io.github.user4ooksk.stopcard.model.ThemeMode
import io.github.user4ooksk.stopcard.ui.onboarding.OnboardingScreen
import io.github.user4ooksk.stopcard.ui.onboarding.OnboardingViewModel
import io.github.user4ooksk.stopcard.ui.theme.StopTheme
import io.github.user4ooksk.stopcard.ui.theme.isDarkTheme

class MainActivity : ComponentActivity() {
    private val main: MainViewModel by viewModels { viewModelFactory { initializer { MainViewModel(graph) } } }
    private val onboarding: OnboardingViewModel by viewModels { onboardingViewModelFactory(graph) }

    override fun onCreate(savedInstanceState: Bundle?) {
        val splash = installSplashScreen()
        super.onCreate(savedInstanceState)
        splash.setKeepOnScreenCondition { main.settings.value is LoadState.Loading }
        enableEdgeToEdge()

        setContent {
            val loadState by main.settings.collectAsStateWithLifecycle()
            val loaded = loadState
            val current = when (loaded) {
                LoadState.Loading -> return@setContent
                is LoadState.Loaded -> loaded.settings
                is LoadState.Failed -> loaded.last
            }
            val dark = isDarkTheme(current?.themeMode ?: ThemeMode.SYSTEM)
            LaunchedEffect(dark) {
                enableEdgeToEdge(
                    statusBarStyle = SystemBarStyle.auto(Color.TRANSPARENT, Color.TRANSPARENT) { dark },
                    navigationBarStyle = SystemBarStyle.auto(Color.TRANSPARENT, Color.TRANSPARENT) { dark },
                )
            }
            StopTheme(darkTheme = dark, dynamicColor = current?.dynamicColor ?: false) {
                Surface(color = MaterialTheme.colorScheme.surface) {
                    if (current == null && loaded is LoadState.Failed) {
                        val retrying by main.settingsRetry.collectAsStateWithLifecycle()
                        val retryError by main.settingsRetryError.collectAsStateWithLifecycle()
                        Column(
                            Modifier.fillMaxSize().safeDrawingPadding().padding(24.dp),
                            verticalArrangement = Arrangement.Center,
                        ) {
                            Text(stringResource(R.string.settings_load_error), style = MaterialTheme.typography.headlineSmall)
                            Text(retryError ?: loaded.message, Modifier.padding(vertical = 12.dp))
                            Button(onClick = main::retrySettings, enabled = !retrying) {
                                Text(if (retrying) "正在读取…" else stringResource(R.string.action_retry))
                            }
                        }
                    } else {
                        val awaitingResult by onboarding.awaitingResult.collectAsStateWithLifecycle()
                        if (current?.onboarded == true && !awaitingResult) {
                            MainScreen(main = main, darkTheme = dark)
                        } else {
                            OnboardingScreen(viewModel = onboarding, savedLocally = current?.onboarded == true)
                        }
                    }
                }
            }
        }
    }

    override fun onResume() {
        super.onResume()
        main.refresh()
    }

    companion object {
        fun intent(context: Context): Intent =
            Intent(context, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
    }
}
