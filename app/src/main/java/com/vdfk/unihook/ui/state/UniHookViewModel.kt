package com.vdfk.unihook.ui.state

import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewModelScope
import com.vdfk.unihook.core.HookApp
import com.vdfk.unihook.core.HookFeature
import com.vdfk.unihook.data.ColorSeed
import com.vdfk.unihook.data.ModuleState
import com.vdfk.unihook.data.RootActions
import com.vdfk.unihook.data.ThemeMode
import com.vdfk.unihook.data.UniHookRepository
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

sealed interface BusyAction {
    data class FeatureToggle(val key: String) : BusyAction
    data object ScopeUpdate : BusyAction
    data object Restart : BusyAction
    data class OpenCrx(val packageName: String) : BusyAction
    data object HiddenIcon : BusyAction
    data object SafeModeToggle : BusyAction
    data class SafeModeReset(val packageName: String) : BusyAction
    data object SafeModeResetAll : BusyAction
}

data class UniHookUiState(
    val busy: BusyAction? = null,
    val pendingFeatures: Map<String, Boolean> = emptyMap(),
    val pendingHiddenIcon: Boolean? = null,
    val pendingSafeModeEnabled: Boolean? = null,
    val showScopeDialog: Boolean = false,
    val showRestartDialog: Boolean = false,
    val showDisableSafeModeDialog: Boolean = false,
    val restartAppScope: HookApp? = null,
    val errorMessage: String? = null,
) {
    val isBusy: Boolean get() = busy != null
}

class UniHookViewModel(
    private val repository: UniHookRepository,
    private val rootActions: RootActions,
) : ViewModel() {
    val moduleState: StateFlow<ModuleState> = repository.state

    private val _uiState = MutableStateFlow(UniHookUiState())
    val uiState: StateFlow<UniHookUiState> = _uiState.asStateFlow()

    private val _messages = MutableSharedFlow<String>(extraBufferCapacity = 4)
    val messages: SharedFlow<String> = _messages.asSharedFlow()

    fun openScopeDialog() {
        _uiState.update { it.copy(showScopeDialog = true) }
    }

    fun dismissScopeDialog() {
        if (_uiState.value.busy == BusyAction.ScopeUpdate) return
        _uiState.update { it.copy(showScopeDialog = false) }
    }

    fun openRestartDialog(app: HookApp?) {
        _uiState.update { it.copy(showRestartDialog = true, restartAppScope = app) }
    }

    fun dismissRestartDialog() {
        if (_uiState.value.busy == BusyAction.Restart) return
        _uiState.update { it.copy(showRestartDialog = false, restartAppScope = null) }
    }

    fun dismissError() {
        _uiState.update { it.copy(errorMessage = null) }
    }

    fun onSafeModeToggleRequested(enabled: Boolean) {
        if (_uiState.value.isBusy) return
        if (enabled) {
            commitSafeModeEnabled(true)
        } else {
            _uiState.update { it.copy(showDisableSafeModeDialog = true) }
        }
    }

    fun dismissDisableSafeModeDialog() {
        if (_uiState.value.busy == BusyAction.SafeModeToggle) return
        _uiState.update { it.copy(showDisableSafeModeDialog = false) }
    }

    fun confirmDisableSafeMode() {
        if (_uiState.value.isBusy) return
        _uiState.update { it.copy(showDisableSafeModeDialog = false) }
        commitSafeModeEnabled(false)
    }

    private fun commitSafeModeEnabled(enabled: Boolean) {
        if (_uiState.value.isBusy) return
        _uiState.update {
            it.copy(
                busy = BusyAction.SafeModeToggle,
                pendingSafeModeEnabled = enabled,
            )
        }
        viewModelScope.launch {
            try {
                repository.setSafeModeEnabled(enabled)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                _uiState.update { it.copy(errorMessage = error.message ?: "操作失败") }
            } finally {
                _uiState.update { it.copy(busy = null, pendingSafeModeEnabled = null) }
            }
        }
    }

    fun resetSafeMode(packageName: String) {
        runAction(
            action = BusyAction.SafeModeReset(packageName),
        ) {
            repository.resetSafeMode(packageName)
        }
    }

    fun resetAllSafeMode() {
        runAction(
            action = BusyAction.SafeModeResetAll,
            successMessage = "已重置安全模式状态",
        ) {
            repository.resetAllSafeMode()
        }
    }

    fun toggleFeature(feature: HookFeature, enabled: Boolean) {
        if (_uiState.value.isBusy) return
        _uiState.update {
            it.copy(
                busy = BusyAction.FeatureToggle(feature.key),
                pendingFeatures = it.pendingFeatures + (feature.key to enabled),
            )
        }
        viewModelScope.launch {
            try {
                repository.setFeature(feature, enabled)
                _messages.tryEmit("已保存，请重启对应应用")
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                _uiState.update { it.copy(errorMessage = error.message ?: "操作失败") }
            } finally {
                _uiState.update {
                    it.copy(
                        busy = null,
                        pendingFeatures = it.pendingFeatures - feature.key,
                    )
                }
            }
        }
    }

    fun updateScope(selected: Set<String>) {
        runAction(BusyAction.ScopeUpdate, successMessage = "作用域已更新") {
            repository.updateScope(selected)
            _uiState.update { it.copy(showScopeDialog = false) }
        }
    }

    fun restartTargets(selected: Set<String>) {
        val scope = _uiState.value.restartAppScope
        runAction(BusyAction.Restart) {
            val result = rootActions.restart(selected, scope)
            _uiState.update { it.copy(showRestartDialog = false, restartAppScope = null) }
            _messages.tryEmit(result)
        }
    }

    fun openCrx(packageName: String) {
        runAction(BusyAction.OpenCrx(packageName)) {
            rootActions.openCrx(packageName)
        }
    }

    fun setAppearance(
        themeMode: ThemeMode? = null,
        dynamicColor: Boolean? = null,
        colorSeed: ColorSeed? = null,
        floatingBottomBar: Boolean? = null,
        predictiveBack: Boolean? = null,
        swipeBack: Boolean? = null,
    ) {
        repository.setAppearance(
            themeMode = themeMode,
            dynamicColor = dynamicColor,
            colorSeed = colorSeed,
            floatingBottomBar = floatingBottomBar,
            predictiveBack = predictiveBack,
            swipeBack = swipeBack,
        )
    }

    fun setHiddenIcon(hidden: Boolean) {
        if (_uiState.value.isBusy) return
        _uiState.update {
            it.copy(
                busy = BusyAction.HiddenIcon,
                pendingHiddenIcon = hidden,
            )
        }
        viewModelScope.launch {
            try {
                repository.setHiddenIcon(hidden)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                _uiState.update { it.copy(errorMessage = error.message ?: "操作失败") }
            } finally {
                _uiState.update { it.copy(busy = null, pendingHiddenIcon = null) }
            }
        }
    }

    private fun runAction(
        action: BusyAction,
        successMessage: String? = null,
        block: suspend () -> Unit,
    ) {
        if (_uiState.value.isBusy) return
        _uiState.update { it.copy(busy = action) }
        viewModelScope.launch {
            try {
                block()
                if (successMessage != null) _messages.tryEmit(successMessage)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                _uiState.update { it.copy(errorMessage = error.message ?: "操作失败") }
            } finally {
                _uiState.update { it.copy(busy = null) }
            }
        }
    }

    companion object {
        fun factory(repository: UniHookRepository, rootActions: RootActions): ViewModelProvider.Factory =
            object : ViewModelProvider.Factory {
                @Suppress("UNCHECKED_CAST")
                override fun <T : ViewModel> create(modelClass: Class<T>): T =
                    UniHookViewModel(repository, rootActions) as T
            }
    }
}
