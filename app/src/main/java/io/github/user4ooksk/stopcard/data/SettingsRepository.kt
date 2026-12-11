package io.github.user4ooksk.stopcard.data

import android.content.Context
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.intPreferencesKey
import androidx.datastore.preferences.core.longPreferencesKey
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.preferencesDataStoreFile
import io.github.user4ooksk.stopcard.model.AppSettings
import io.github.user4ooksk.stopcard.model.ThemeMode
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.mapNotNull
import kotlinx.coroutines.flow.retryWhen
import kotlinx.coroutines.flow.stateIn
import java.io.IOException

class SettingsRepository(context: Context, scope: CoroutineScope) {
    sealed interface LoadState {
        data object Loading : LoadState
        data class Loaded(val settings: AppSettings) : LoadState
        data class Failed(val message: String, val last: AppSettings? = null) : LoadState
    }

    private val store: DataStore<Preferences> =
        PreferenceDataStoreFactory.create { context.preferencesDataStoreFile("settings") }

    val loadState: StateFlow<LoadState> = flow<LoadState> {
        var last: AppSettings? = null
        store.data.map { it.toSettings() }.retryWhen { cause, _ ->
            if (cause is CancellationException) throw cause
            if (cause !is Exception) return@retryWhen false
            val message = if (cause is IOException) "读取设置失败" else "设置数据无效"
            this@flow.emit(LoadState.Failed(cause.message ?: message, last))
            delay(2_000)
            true
        }.collect { loaded ->
            last = loaded
            emit(LoadState.Loaded(loaded))
        }
    }.stateIn(scope, SharingStarted.Eagerly, LoadState.Loading)

    val settings: Flow<AppSettings> = loadState.mapNotNull {
        when (it) {
            LoadState.Loading -> null
            is LoadState.Loaded -> it.settings
            is LoadState.Failed -> it.last
        }
    }.distinctUntilChanged()

    suspend fun current(): AppSettings = store.data.first().toSettings()

    suspend fun update(transform: (AppSettings) -> AppSettings) {
        store.edit { prefs ->
            val next = transform(prefs.toSettings())
            prefs[ONBOARDED] = next.onboarded
            prefs[ENABLED] = next.protectionEnabled
            prefs[OBSERVE_ONLY] = next.observeOnly
            prefs[REVIEW_MS] = next.reviewMs
            prefs[RECENT_VISIBLE_SECONDS] = next.recentVisibleSeconds
            prefs[EXTRA_KEEP_ALIVE] = next.extraKeepAlive
            prefs[STOP_IDLE_BACKGROUND] = next.stopIdleBackground
            prefs[SHOW_SYSTEM_APPS] = next.showSystemApps
            prefs[THEME_MODE] = next.themeMode.name
            prefs[DYNAMIC_COLOR] = next.dynamicColor
        }
    }

    private fun Preferences.toSettings(): AppSettings {
        val defaults = AppSettings()
        return AppSettings(
            onboarded = this[ONBOARDED] ?: defaults.onboarded,
            protectionEnabled = this[ENABLED] ?: defaults.protectionEnabled,
            observeOnly = this[OBSERVE_ONLY] ?: defaults.observeOnly,
            reviewMs = this[REVIEW_MS] ?: defaults.reviewMs,
            recentVisibleSeconds = this[RECENT_VISIBLE_SECONDS] ?: defaults.recentVisibleSeconds,
            extraKeepAlive = this[EXTRA_KEEP_ALIVE] ?: defaults.extraKeepAlive,
            stopIdleBackground = this[STOP_IDLE_BACKGROUND] ?: defaults.stopIdleBackground,
            showSystemApps = this[SHOW_SYSTEM_APPS] ?: defaults.showSystemApps,
            themeMode = this[THEME_MODE]?.let { runCatching { ThemeMode.valueOf(it) }.getOrNull() } ?: defaults.themeMode,
            dynamicColor = this[DYNAMIC_COLOR] ?: defaults.dynamicColor,
        )
    }

    private companion object {
        val ONBOARDED = booleanPreferencesKey("onboarded")
        val ENABLED = booleanPreferencesKey("protection_enabled")
        val OBSERVE_ONLY = booleanPreferencesKey("observe_only")
        val REVIEW_MS = longPreferencesKey("review_ms")
        val RECENT_VISIBLE_SECONDS = intPreferencesKey("recent_visible_seconds")
        val EXTRA_KEEP_ALIVE = booleanPreferencesKey("extra_keep_alive")
        val STOP_IDLE_BACKGROUND = booleanPreferencesKey("stop_idle_background")
        val SHOW_SYSTEM_APPS = booleanPreferencesKey("show_system_apps")
        val THEME_MODE = stringPreferencesKey("theme_mode")
        val DYNAMIC_COLOR = booleanPreferencesKey("dynamic_color")
    }
}
