package io.github.user4ooksk.stopcard.ui.onboarding

import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import io.github.user4ooksk.stopcard.AppGraph
import io.github.user4ooksk.stopcard.model.ControlResult
import io.github.user4ooksk.stopcard.ui.feedback
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch

class OnboardingViewModel(private val graph: AppGraph, private val saved: SavedStateHandle) : ViewModel() {
    enum class Step { WELCOME, SETUP, READY }

    val step = saved.getStateFlow("step", Step.WELCOME)
    val observeOnly = saved.getStateFlow("observeOnly", true)
    val awaitingResult = saved.getStateFlow("awaitingResult", false)
    val applied = saved.getStateFlow("applied", false)
    val feedback = saved.getStateFlow<String?>("feedback", null)
    val submitting = MutableStateFlow(false)
    val module = graph.module.state
    val rootAvailable = graph.module.rootAvailable

    fun next() {
        saved["step"] = when (step.value) {
            Step.WELCOME -> Step.SETUP
            Step.SETUP, Step.READY -> Step.READY
        }
        if (step.value == Step.SETUP) refresh()
    }

    fun back() {
        if (submitting.value || applied.value) return
        saved["step"] = when (step.value) {
            Step.WELCOME -> return
            Step.SETUP -> Step.WELCOME
            Step.READY -> Step.SETUP
        }
    }

    fun refresh() {
        viewModelScope.launch { graph.module.refresh(forceRoot = true) }
    }

    fun selectMode(observe: Boolean) {
        if (submitting.value || applied.value) return
        saved["observeOnly"] = observe
        saved["feedback"] = null
    }

    fun finish(observeOnly: Boolean) {
        if (submitting.value || applied.value) return
        submitting.value = true
        saved["awaitingResult"] = true
        saved["applied"] = false
        saved["feedback"] = null
        viewModelScope.launch {
            try {
                val result = graph.finishOnboarding(observeOnly)
                saved["applied"] = result is ControlResult.Applied && result.enabled
                saved["feedback"] = if (applied.value) "所选模式已生效。" else result.feedback()
            } finally {
                submitting.value = false
            }
        }
    }

    fun acknowledgeResult() {
        saved["awaitingResult"] = false
    }
}
