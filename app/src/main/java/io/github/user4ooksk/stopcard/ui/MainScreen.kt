package io.github.user4ooksk.stopcard.ui

import androidx.activity.compose.BackHandler
import androidx.annotation.StringRes
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Apps
import androidx.compose.material.icons.outlined.History
import androidx.compose.material.icons.outlined.Home
import androidx.compose.material.icons.outlined.Settings
import androidx.compose.material.icons.rounded.Apps
import androidx.compose.material.icons.rounded.History
import androidx.compose.material.icons.rounded.Home
import androidx.compose.material.icons.rounded.Settings
import androidx.compose.material3.Icon
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.NavigationBar
import androidx.compose.material3.NavigationBarItem
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.res.stringResource
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import io.github.user4ooksk.stopcard.R
import io.github.user4ooksk.stopcard.ui.activity.ActivityScreen
import io.github.user4ooksk.stopcard.ui.apps.AppsScreen
import io.github.user4ooksk.stopcard.ui.home.HomeScreen
import io.github.user4ooksk.stopcard.ui.settings.SettingsScreen
import io.github.user4ooksk.stopcard.ui.settings.SettingsPage

enum class Tab(@StringRes val label: Int, val selectedIcon: ImageVector, val icon: ImageVector) {
    HOME(R.string.nav_home, Icons.Rounded.Home, Icons.Outlined.Home),
    APPS(R.string.nav_apps, Icons.Rounded.Apps, Icons.Outlined.Apps),
    ACTIVITY(R.string.nav_activity, Icons.Rounded.History, Icons.Outlined.History),
    SETTINGS(R.string.nav_settings, Icons.Rounded.Settings, Icons.Outlined.Settings),
}

@Composable
fun MainScreen(
    main: MainViewModel,
    darkTheme: Boolean,
) {
    var tab by rememberSaveable { mutableStateOf(Tab.HOME) }
    var settingsPage by rememberSaveable { mutableStateOf(SettingsPage.MAIN) }
    val controlResult by main.controlResult.collectAsStateWithLifecycle()
    val historyResult by main.historyResult.collectAsStateWithLifecycle()

    BackHandler(enabled = tab != Tab.HOME) { tab = Tab.HOME }

    Scaffold(
        contentWindowInsets = WindowInsets(0),
        bottomBar = {
            NavigationBar {
                for (item in Tab.entries) {
                    NavigationBarItem(
                        selected = tab == item,
                        onClick = {
                            if (item == Tab.SETTINGS && tab != Tab.SETTINGS) settingsPage = SettingsPage.MAIN
                            tab = item
                        },
                        icon = { Icon(if (tab == item) item.selectedIcon else item.icon, contentDescription = null) },
                        label = { Text(stringResource(item.label)) },
                    )
                }
            }
        },
    ) { padding ->
        AnimatedContent(
            targetState = tab,
            transitionSpec = { fadeIn(tween(180)) togetherWith fadeOut(tween(120)) },
            label = "tab",
        ) { current ->
            when (current) {
                Tab.HOME -> HomeScreen(
                    main = main,
                    contentPadding = padding,
                    onOpenActivity = { tab = Tab.ACTIVITY },
                    onOpenRecovery = {
                        settingsPage = SettingsPage.RECOVERY
                        tab = Tab.SETTINGS
                    },
                )
                Tab.APPS -> AppsScreen(contentPadding = padding)
                Tab.ACTIVITY -> ActivityScreen(main = main, contentPadding = padding, darkTheme = darkTheme)
                Tab.SETTINGS -> SettingsScreen(main = main, contentPadding = padding, page = settingsPage, onPageChange = { settingsPage = it })
            }
        }
    }

    val control = controlResult
    val message = control?.feedback() ?: historyResult
    if (message != null) {
        val close: () -> Unit = {
            if (control != null) main.controlResult.value = null else main.historyResult.value = null
        }
        AlertDialog(
            onDismissRequest = close,
            title = { Text(if (control != null) "卡片规则" else "清除记录结果") },
            text = { Text(message) },
            confirmButton = { TextButton(onClick = close) { Text("关闭") } },
        )
    }
}
