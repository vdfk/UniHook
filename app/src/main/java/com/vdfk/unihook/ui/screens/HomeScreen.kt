package com.vdfk.unihook.ui.screens

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.asPaddingValues
import androidx.compose.foundation.layout.defaultMinSize
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBars
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.pager.HorizontalPager
import androidx.compose.foundation.pager.rememberPagerState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Apps
import androidx.compose.material.icons.outlined.Settings
import androidx.compose.material.icons.rounded.Apps
import androidx.compose.material.icons.rounded.Settings
import androidx.compose.material3.ExperimentalMaterial3ExpressiveApi
import androidx.compose.material3.FloatingToolbarDefaults
import androidx.compose.material3.HorizontalFloatingToolbar
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.ShortNavigationBar
import androidx.compose.material3.ShortNavigationBarItem
import androidx.compose.material3.Text
import androidx.compose.material3.ToggleButton
import androidx.compose.material3.ToggleButtonDefaults
import androidx.compose.material3.ToggleButtonShapes
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import com.vdfk.unihook.core.HookApp
import com.vdfk.unihook.data.ModuleState
import com.vdfk.unihook.ui.state.BusyAction
import com.vdfk.unihook.ui.state.UniHookUiState
import kotlinx.coroutines.launch

private data class HomeTabItem(
    val label: String,
    val selectedIcon: ImageVector,
    val unselectedIcon: ImageVector,
)

private val HomeTabs = listOf(
    HomeTabItem("应用", Icons.Rounded.Apps, Icons.Outlined.Apps),
    HomeTabItem("设置", Icons.Rounded.Settings, Icons.Outlined.Settings),
)

@OptIn(ExperimentalMaterial3ExpressiveApi::class)
@Composable
fun HomeScreen(
    moduleState: ModuleState,
    uiState: UniHookUiState,
    initialTab: Int,
    onTabChanged: (Int) -> Unit,
    onRestart: () -> Unit,
    onManageScope: () -> Unit,
    onOpenApp: (HookApp) -> Unit,
    onOpenAppearance: () -> Unit,
    onHiddenIconChange: (Boolean) -> Unit,
    onSafeModeToggle: (Boolean) -> Unit,
    onResetSafeMode: (String) -> Unit,
    onResetAllSafeMode: () -> Unit,
) {
    val pagerState = rememberPagerState(
        initialPage = initialTab.coerceIn(0, HomeTabs.lastIndex),
        pageCount = { HomeTabs.size },
    )
    val scope = rememberCoroutineScope()
    val floating = moduleState.ui.floatingBottomBar

    LaunchedEffect(pagerState.currentPage) {
        onTabChanged(pagerState.currentPage)
    }

    val navBottom = WindowInsets.navigationBars.asPaddingValues().calculateBottomPadding()

    Scaffold(
        modifier = Modifier.fillMaxSize(),
        containerColor = MaterialTheme.colorScheme.surface,
        bottomBar = {
            if (!floating) {
                ShortNavigationBar(
                    containerColor = MaterialTheme.colorScheme.surfaceContainer,
                ) {
                    HomeTabs.forEachIndexed { index, item ->
                        val selected = pagerState.targetPage == index
                        ShortNavigationBarItem(
                            selected = selected,
                            onClick = {
                                if (pagerState.currentPage != index) {
                                    scope.launch { pagerState.animateScrollToPage(index) }
                                }
                            },
                            icon = {
                                Icon(
                                    imageVector = if (selected) item.selectedIcon else item.unselectedIcon,
                                    contentDescription = item.label,
                                )
                            },
                            label = { Text(item.label) },
                        )
                    }
                }
            }
        },
    ) { innerPadding ->
        val contentBottomPadding = if (floating) {
            navBottom + 96.dp
        } else {
            innerPadding.calculateBottomPadding()
        }

        Box(Modifier.fillMaxSize()) {
            HorizontalPager(
                state = pagerState,
                modifier = Modifier.fillMaxSize(),
            ) { page ->
                when (page) {
                    0 -> AppsTab(
                        state = moduleState,
                        isBusy = uiState.isBusy,
                        bottomPadding = contentBottomPadding,
                        onRestart = onRestart,
                        onManageScope = onManageScope,
                        onOpenApp = onOpenApp,
                        onResetSafeMode = onResetSafeMode,
                    )

                    else -> SettingsTab(
                        preferences = moduleState.ui,
                        safeMode = moduleState.safeMode,
                        remoteAvailable = moduleState.remoteAvailable,
                        pendingHiddenIcon = uiState.pendingHiddenIcon,
                        pendingSafeModeEnabled = uiState.pendingSafeModeEnabled,
                        isBusy = uiState.isBusy,
                        isResettingSafeMode = uiState.busy == BusyAction.SafeModeResetAll,
                        bottomPadding = contentBottomPadding,
                        onOpenAppearance = onOpenAppearance,
                        onHiddenIconChange = onHiddenIconChange,
                        onSafeModeToggle = onSafeModeToggle,
                        onResetAllSafeMode = onResetAllSafeMode,
                    )
                }
            }

            if (floating) {
                StandardFloatingBottomBar(
                    selectedIndex = pagerState.targetPage,
                    onSelect = { index ->
                        if (pagerState.currentPage != index) {
                            scope.launch { pagerState.animateScrollToPage(index) }
                        }
                    },
                    modifier = Modifier
                        .align(Alignment.BottomCenter)
                        .navigationBarsPadding()
                        .padding(bottom = 16.dp),
                )
            }
        }
    }
}

@OptIn(ExperimentalMaterial3ExpressiveApi::class)
@Composable
private fun StandardFloatingBottomBar(
    selectedIndex: Int,
    onSelect: (Int) -> Unit,
    modifier: Modifier = Modifier,
) {
    val toggleColors = ToggleButtonDefaults.colors(
        containerColor = Color.Transparent,
        contentColor = MaterialTheme.colorScheme.onSurfaceVariant,
        checkedContainerColor = MaterialTheme.colorScheme.secondaryContainer,
        checkedContentColor = MaterialTheme.colorScheme.onSecondaryContainer,
    )
    val pillShapes = ToggleButtonShapes(
        shape = CircleShape,
        pressedShape = CircleShape,
        checkedShape = CircleShape,
    )

    HorizontalFloatingToolbar(
        expanded = true,
        colors = FloatingToolbarDefaults.standardFloatingToolbarColors(),
        contentPadding = PaddingValues(horizontal = 6.dp, vertical = 4.dp),
        modifier = modifier,
    ) {
        HomeTabs.forEachIndexed { index, item ->
            val selected = selectedIndex == index
            if (index > 0) Spacer(Modifier.width(4.dp))
            ToggleButton(
                checked = selected,
                onCheckedChange = { if (it) onSelect(index) },
                colors = toggleColors,
                shapes = pillShapes,
                contentPadding = PaddingValues(horizontal = 22.dp, vertical = 6.dp),
                modifier = Modifier
                    .defaultMinSize(minWidth = 80.dp, minHeight = 52.dp)
                    .semantics { role = Role.Tab },
            ) {
                Column(
                    horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.Center,
                ) {
                    Icon(
                        imageVector = if (selected) item.selectedIcon else item.unselectedIcon,
                        contentDescription = null,
                        modifier = Modifier.size(22.dp),
                    )
                    Spacer(Modifier.height(2.dp))
                    Text(
                        text = item.label,
                        style = MaterialTheme.typography.labelSmall,
                        maxLines = 1,
                    )
                }
            }
        }
    }
}
