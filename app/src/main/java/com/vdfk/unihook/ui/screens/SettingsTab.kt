package com.vdfk.unihook.ui.screens

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Palette
import androidx.compose.material.icons.rounded.VisibilityOff
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.ExperimentalMaterial3ExpressiveApi
import androidx.compose.material3.LargeFlexibleTopAppBar
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.nestedscroll.nestedScroll
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import com.vdfk.unihook.data.UiPreferences
import com.vdfk.unihook.ui.components.SegmentedSettingRow
import com.vdfk.unihook.ui.components.SegmentedSwitchRow

@OptIn(ExperimentalMaterial3Api::class, ExperimentalMaterial3ExpressiveApi::class)
@Composable
fun SettingsTab(
    preferences: UiPreferences,
    pendingHiddenIcon: Boolean?,
    isBusy: Boolean,
    bottomPadding: Dp,
    onOpenAppearance: () -> Unit,
    onHiddenIconChange: (Boolean) -> Unit,
) {
    val scrollBehavior = TopAppBarDefaults.exitUntilCollapsedScrollBehavior()

    Scaffold(
        modifier = Modifier
            .fillMaxSize()
            .nestedScroll(scrollBehavior.nestedScrollConnection),
        containerColor = Color.Transparent,
        topBar = {
            LargeFlexibleTopAppBar(
                title = { Text("设置") },
                scrollBehavior = scrollBehavior,
                colors = TopAppBarDefaults.topAppBarColors(
                    containerColor = MaterialTheme.colorScheme.surface,
                    scrolledContainerColor = MaterialTheme.colorScheme.surfaceContainer,
                ),
            )
        },
    ) { innerPadding ->
        LazyColumn(
            modifier = Modifier.fillMaxSize(),
            contentPadding = PaddingValues(
                top = innerPadding.calculateTopPadding() + 8.dp,
                bottom = bottomPadding + 24.dp,
            ),
            verticalArrangement = Arrangement.spacedBy(2.dp),
        ) {
            item(key = "appearance") {
                SegmentedSettingRow(
                    index = 0,
                    count = 2,
                    title = "外观与主题",
                    icon = Icons.Rounded.Palette,
                    onClick = onOpenAppearance,
                )
            }

            item(key = "hidden-icon") {
                SegmentedSwitchRow(
                    index = 1,
                    count = 2,
                    title = "隐藏桌面图标",
                    subtitle = "隐藏后仍可通过 LSPosed 管理器打开",
                    checked = pendingHiddenIcon ?: preferences.hiddenIcon,
                    icon = Icons.Rounded.VisibilityOff,
                    enabled = true,
                    interactive = !isBusy,
                    onCheckedChange = onHiddenIconChange,
                )
            }
        }
    }
}
