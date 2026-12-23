package com.vdfk.unihook.ui

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.asPaddingValues
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.navigationBars
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.vdfk.unihook.core.HookApp
import com.vdfk.unihook.data.AppSorter
import com.vdfk.unihook.ui.components.DisableSafeModeDialog
import com.vdfk.unihook.ui.components.ErrorDialog
import com.vdfk.unihook.ui.components.RestartDialog
import com.vdfk.unihook.ui.components.ScopeDialog
import com.vdfk.unihook.ui.navigation.UniHookNavHost
import com.vdfk.unihook.ui.navigation.UniHookRoute
import com.vdfk.unihook.ui.navigation.rememberUniHookNavigator
import com.vdfk.unihook.ui.screens.AppDetailScreen
import com.vdfk.unihook.ui.screens.AppearanceScreen
import com.vdfk.unihook.ui.screens.HomeScreen
import com.vdfk.unihook.ui.state.BusyAction
import com.vdfk.unihook.ui.state.UniHookViewModel
import com.vdfk.unihook.ui.theme.UniHookTheme

@Composable
fun UniHookApp(viewModel: UniHookViewModel) {
    val moduleState by viewModel.moduleState.collectAsStateWithLifecycle()
    val uiState by viewModel.uiState.collectAsStateWithLifecycle()
    val snackbarHostState = remember { SnackbarHostState() }
    val navigator = rememberUniHookNavigator()
    var homeTab by rememberSaveable { mutableIntStateOf(0) }

    LaunchedEffect(viewModel) {
        viewModel.messages.collect { message ->
            snackbarHostState.showSnackbar(message)
        }
    }

    UniHookTheme(preferences = moduleState.ui) {
        Box(Modifier.fillMaxSize()) {
            UniHookNavHost(
                navigator = navigator,
                predictiveBackEnabled = moduleState.ui.predictiveBack,
                swipeBackEnabled = moduleState.ui.swipeBack,
            ) { route ->
                when (route) {
                    UniHookRoute.Home -> HomeScreen(
                        moduleState = moduleState,
                        uiState = uiState,
                        initialTab = homeTab,
                        onTabChanged = { homeTab = it },
                        onRestart = { viewModel.openRestartDialog(app = null) },
                        onManageScope = viewModel::openScopeDialog,
                        onOpenApp = { app -> navigator.push(UniHookRoute.Detail(app.name)) },
                        onOpenAppearance = { navigator.push(UniHookRoute.Appearance) },
                        onHiddenIconChange = viewModel::setHiddenIcon,
                        onSafeModeToggle = viewModel::onSafeModeToggleRequested,
                        onResetSafeMode = viewModel::resetSafeMode,
                        onResetAllSafeMode = viewModel::resetAllSafeMode,
                    )

                    is UniHookRoute.Detail -> {
                        val app = HookApp.entries.firstOrNull { it.name == route.appName } ?: HookApp.EDGE
                        AppDetailScreen(
                            app = app,
                            moduleState = moduleState,
                            uiState = uiState,
                            onBack = { navigator.requestPop() },
                            onRestart = { viewModel.openRestartDialog(app = app) },
                            onFeatureToggle = viewModel::toggleFeature,
                            onOpenCrx = viewModel::openCrx,
                        )
                    }

                    UniHookRoute.Appearance -> AppearanceScreen(
                        preferences = moduleState.ui,
                        onBack = { navigator.requestPop() },
                        onThemeModeChange = { viewModel.setAppearance(themeMode = it) },
                        onSelectDynamic = { viewModel.setAppearance(dynamicColor = true) },
                        onSelectColorSeed = { viewModel.setAppearance(dynamicColor = false, colorSeed = it) },
                        onFloatingBottomBarChange = { viewModel.setAppearance(floatingBottomBar = it) },
                        onPredictiveBackChange = { viewModel.setAppearance(predictiveBack = it) },
                        onSwipeBackChange = { viewModel.setAppearance(swipeBack = it) },
                    )
                }
            }

            val navBottom = WindowInsets.navigationBars.asPaddingValues().calculateBottomPadding()
            val snackbarBottomOffset = if (navigator.current == UniHookRoute.Home) 96.dp else 16.dp
            SnackbarHost(
                hostState = snackbarHostState,
                modifier = Modifier
                    .align(Alignment.BottomCenter)
                    .padding(
                        start = 16.dp,
                        end = 16.dp,
                        bottom = navBottom + snackbarBottomOffset,
                    ),
            )
        }

        if (uiState.showScopeDialog) {
            ScopeDialog(
                targets = moduleState.installed,
                confirmed = moduleState.scope,
                busy = uiState.busy == BusyAction.ScopeUpdate,
                onDismiss = viewModel::dismissScopeDialog,
                onSave = viewModel::updateScope,
            )
        }

        if (uiState.showRestartDialog) {
            val detailApp = uiState.restartAppScope
            val targets = if (detailApp != null) {
                moduleState.groups.firstOrNull { it.app == detailApp }?.targets.orEmpty()
            } else {
                AppSorter.sortInstalled(moduleState.groups.flatMap { it.targets })
            }
            RestartDialog(
                targets = targets,
                fromDetail = detailApp != null,
                busy = uiState.busy == BusyAction.Restart,
                onDismiss = viewModel::dismissRestartDialog,
                onRestart = viewModel::restartTargets,
            )
        }

        if (uiState.showDisableSafeModeDialog) {
            DisableSafeModeDialog(
                onDismiss = viewModel::dismissDisableSafeModeDialog,
                onConfirm = viewModel::confirmDisableSafeMode,
            )
        }

        uiState.errorMessage?.let { message ->
            ErrorDialog(
                message = message,
                onDismiss = viewModel::dismissError,
            )
        }
    }
}
