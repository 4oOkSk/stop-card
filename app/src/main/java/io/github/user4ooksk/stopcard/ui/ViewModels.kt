package io.github.user4ooksk.stopcard.ui

import androidx.compose.runtime.Composable
import androidx.compose.ui.platform.LocalContext
import androidx.lifecycle.ViewModel
import androidx.lifecycle.createSavedStateHandle
import androidx.lifecycle.viewModelScope
import androidx.lifecycle.viewmodel.compose.viewModel
import androidx.lifecycle.viewmodel.initializer
import androidx.lifecycle.viewmodel.viewModelFactory
import io.github.user4ooksk.stopcard.AppGraph
import io.github.user4ooksk.stopcard.data.SettingsRepository.LoadState
import io.github.user4ooksk.stopcard.graph
import io.github.user4ooksk.stopcard.model.ControlResult
import io.github.user4ooksk.stopcard.ui.onboarding.OnboardingViewModel
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch

/** Creates a [ViewModel] that gets the app's singletons handed in. */
@Composable
inline fun <reified VM : ViewModel> graphViewModel(crossinline create: (AppGraph) -> VM): VM {
    val graph = LocalContext.current.graph
    return viewModel(factory = viewModelFactory { initializer { create(graph) } })
}

fun onboardingViewModelFactory(graph: AppGraph) = viewModelFactory {
    initializer { OnboardingViewModel(graph, createSavedStateHandle()) }
}

/** State shared by every screen: settings and whether card control works. */
class MainViewModel(private val graph: AppGraph) : ViewModel() {
    val settings = graph.settings.loadState
    val settingsRetry = MutableStateFlow(false)
    val settingsRetryError = MutableStateFlow<String?>(null)
    val backgroundErrors = graph.backgroundErrors
    val controlBusy = MutableStateFlow(false)
    val controlResult = MutableStateFlow<ControlResult?>(null)
    val clearingHistory = MutableStateFlow(false)
    val historyResult = MutableStateFlow<String?>(null)

    val protection: StateFlow<Protection> = combine(
        graph.settings.settings,
        graph.module.state,
        graph.module.synchronization,
        Protection::of,
    ).stateIn(viewModelScope, SharingStarted.Eagerly, Protection.Starting)

    fun setProtectionEnabled(enabled: Boolean) {
        if (controlBusy.value) return
        controlBusy.value = true
        controlResult.value = null
        viewModelScope.launch {
            try {
                controlResult.value = graph.setProtectionEnabled(enabled)
            } finally {
                controlBusy.value = false
            }
        }
    }

    fun retrySettings() {
        if (settingsRetry.value || settings.value !is LoadState.Failed) return
        settingsRetry.value = true
        settingsRetryError.value = null
        viewModelScope.launch {
            try {
                // The repository keeps retrying observation. This starts a fresh read immediately.
                graph.settings.current()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                settingsRetryError.value = e.message ?: "读取设置失败"
            } finally {
                settingsRetry.value = false
            }
        }
    }

    fun clearHistory() {
        if (clearingHistory.value) return
        clearingHistory.value = true
        historyResult.value = null
        viewModelScope.launch {
            try {
                historyResult.value = graph.clearHistory().feedback()
            } finally {
                clearingHistory.value = false
            }
        }
    }

    fun refresh() {
        viewModelScope.launch { graph.module.refresh(forceRoot = true) }
    }
}
