package com.vdfk.unihook.ui.screens

import androidx.compose.foundation.Image
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.ArrowBack
import androidx.compose.material.icons.automirrored.rounded.OpenInNew
import androidx.compose.material.icons.rounded.DeleteSweep
import androidx.compose.material.icons.rounded.Extension
import androidx.compose.material.icons.rounded.FolderZip
import androidx.compose.material.icons.rounded.Info
import androidx.compose.material.icons.rounded.RestartAlt
import androidx.compose.material.icons.rounded.Security
import androidx.compose.material.icons.rounded.SettingsApplications
import androidx.compose.material.icons.rounded.SwapHoriz
import androidx.compose.material.icons.rounded.Watch
import androidx.compose.material.icons.rounded.WifiOff
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.ExperimentalMaterial3ExpressiveApi
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.MediumFlexibleTopAppBar
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.input.nestedscroll.nestedScroll
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.vdfk.unihook.core.AppQuickAction
import com.vdfk.unihook.core.HookApp
import com.vdfk.unihook.core.HookFeature
import com.vdfk.unihook.data.InstalledApp
import com.vdfk.unihook.data.ModuleState
import com.vdfk.unihook.ui.components.InlineErrorBanner
import com.vdfk.unihook.ui.components.SectionHeader
import com.vdfk.unihook.ui.components.SegmentedCard
import com.vdfk.unihook.ui.components.SegmentedSettingRow
import com.vdfk.unihook.ui.components.SegmentedSwitchRow
import com.vdfk.unihook.ui.state.BusyAction
import com.vdfk.unihook.ui.state.UniHookUiState

@OptIn(ExperimentalMaterial3Api::class, ExperimentalMaterial3ExpressiveApi::class)
@Composable
fun AppDetailScreen(
    app: HookApp,
    moduleState: ModuleState,
    uiState: UniHookUiState,
    onBack: () -> Unit,
    onRestart: () -> Unit,
    onFeatureToggle: (HookFeature, Boolean) -> Unit,
    onOpenCrx: (String) -> Unit,
) {
    val group = moduleState.groups.firstOrNull { it.app == app }
    val scrollBehavior = TopAppBarDefaults.exitUntilCollapsedScrollBehavior()

    Scaffold(
        modifier = Modifier
            .fillMaxSize()
            .nestedScroll(scrollBehavior.nestedScrollConnection),
        containerColor = MaterialTheme.colorScheme.surface,
        topBar = {
            MediumFlexibleTopAppBar(
                title = { Text(group?.title ?: app.defaultName) },
                scrollBehavior = scrollBehavior,
                colors = TopAppBarDefaults.topAppBarColors(
                    containerColor = MaterialTheme.colorScheme.surface,
                    scrolledContainerColor = MaterialTheme.colorScheme.surfaceContainer,
                ),
                navigationIcon = {
                    IconButton(onClick = onBack) {
                        Icon(Icons.AutoMirrored.Rounded.ArrowBack, contentDescription = "返回")
                    }
                },
                actions = {
                    IconButton(
                        onClick = onRestart,
                        enabled = !uiState.isBusy && moduleState.connected && group?.targets?.isNotEmpty() == true,
                    ) {
                        Icon(Icons.Rounded.RestartAlt, contentDescription = "重启作用域")
                    }
                },
            )
        },
    ) { innerPadding ->
        LazyColumn(
            modifier = Modifier.fillMaxSize(),
            contentPadding = PaddingValues(
                top = innerPadding.calculateTopPadding() + 8.dp,
                bottom = innerPadding.calculateBottomPadding() + 28.dp,
            ),
            verticalArrangement = Arrangement.spacedBy(2.dp),
        ) {
            if (group == null) {
                item(key = "missing") {
                    InlineErrorBanner("此应用尚未安装或未选入作用域")
                }
                return@LazyColumn
            }

            val multiTarget = group.targets.size > 1

            if (multiTarget) {
                item(key = "section-multi-targets") {
                    SectionHeader(title = "作用域目标")
                    Spacer(Modifier.height(6.dp))
                }

                itemsIndexed(
                    items = group.targets,
                    key = { _, target -> "target:${target.packageName}" },
                ) { index, target ->
                    MultiTargetRow(
                        index = index,
                        count = group.targets.size,
                        target = target,
                    )
                }
            }

            item(key = "spacer-features") {
                if (multiTarget) Spacer(Modifier.height(16.dp))
                SectionHeader("功能模块")
                Spacer(Modifier.height(6.dp))
            }

            itemsIndexed(
                items = app.features,
                key = { _, feature -> feature.key },
            ) { index, feature ->
                SegmentedSwitchRow(
                    index = index,
                    count = app.features.size,
                    title = feature.title,
                    subtitle = feature.description,
                    warningBadge = feature.warningBadge,
                    checked = uiState.pendingFeatures[feature.key] ?: (moduleState.features[feature.key] == true),
                    icon = featureIcon(feature),
                    enabled = moduleState.remoteAvailable,
                    interactive = moduleState.remoteAvailable && !uiState.isBusy,
                    onCheckedChange = { enabled -> onFeatureToggle(feature, enabled) },
                )
            }

            if (app.quickActions.isNotEmpty()) {
                item(key = "spacer-tools") {
                    Spacer(Modifier.height(16.dp))
                    SectionHeader(title = "快捷操作")
                    Spacer(Modifier.height(6.dp))
                }

                val quickActionRows = app.quickActions.flatMap { action ->
                    group.targets.map { target -> action to target }
                }

                itemsIndexed(
                    items = quickActionRows,
                    key = { _, (action, target) -> "action:${action.name}:${target.packageName}" },
                ) { index, (action, target) ->
                    val title = if (multiTarget) {
                        val suffix = target.channelLabel ?: target.label
                        "${action.title}（$suffix）"
                    } else {
                        action.title
                    }
                    SegmentedSettingRow(
                        index = index,
                        count = quickActionRows.size,
                        title = title,
                        subtitle = target.packageName,
                        icon = quickActionIcon(action),
                        trailingIcon = Icons.AutoMirrored.Rounded.OpenInNew,
                        enabled = true,
                        interactive = !uiState.isBusy,
                        loading = when (action) {
                            AppQuickAction.INSTALL_CRX -> uiState.busy == BusyAction.OpenCrx(target.packageName)
                        },
                        onClick = {
                            when (action) {
                                AppQuickAction.INSTALL_CRX -> onOpenCrx(target.packageName)
                            }
                        },
                    )
                }
            }

            item(key = "hint") {
                Spacer(Modifier.height(16.dp))
                Surface(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 16.dp),
                    shape = RoundedCornerShape(20.dp),
                    color = MaterialTheme.colorScheme.surfaceContainerLow,
                ) {
                    Row(
                        modifier = Modifier.padding(horizontal = 16.dp, vertical = 14.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Icon(
                            imageVector = Icons.Rounded.Info,
                            contentDescription = null,
                            tint = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.size(18.dp),
                        )
                        Spacer(Modifier.width(12.dp))
                        Text(
                            text = "功能开关更改后，重启作用域以立即生效",
                            style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                }
            }
        }
    }
}

private fun featureIcon(feature: HookFeature): ImageVector = when (feature) {
    HookFeature.EDGE_CRX -> Icons.Rounded.Extension
    HookFeature.BITWARDEN_PREMIUM -> Icons.Rounded.Security
    HookFeature.SETTINGS_WIFI_DISCONNECT -> Icons.Rounded.WifiOff
    HookFeature.SYSTEM_UI_WIFI_DISCONNECT -> Icons.Rounded.WifiOff
    HookFeature.SYSTEM_UI_FOCUS_NOTIFICATION_CLEARABLE -> Icons.Rounded.DeleteSweep
    HookFeature.MIUI_HOME_OPEN_AOSP_SETTINGS,
    HookFeature.MIUI_HOME_EXPAND_HEADER_SETTINGS_TAP -> Icons.Rounded.SettingsApplications
    HookFeature.MIUI_HOME_GESTURE_LINE_XIAOAI_MUTUAL -> Icons.Rounded.SwapHoriz
    HookFeature.CASIO_WAC_GUEST_ADD_WATCH -> Icons.Rounded.Watch
}

private fun quickActionIcon(action: AppQuickAction): ImageVector = when (action) {
    AppQuickAction.INSTALL_CRX -> Icons.Rounded.FolderZip
}

@Composable
private fun MultiTargetRow(
    index: Int,
    count: Int,
    target: InstalledApp,
) {
    SegmentedCard(
        index = index,
        count = count,
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 18.dp, vertical = 14.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Image(
                bitmap = target.icon,
                contentDescription = null,
                contentScale = ContentScale.Fit,
                modifier = Modifier.size(40.dp),
            )
            Spacer(Modifier.width(14.dp))
            Column(Modifier.weight(1f)) {
                Text(
                    text = target.label,
                    style = MaterialTheme.typography.titleMedium,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                Spacer(Modifier.height(2.dp))
                Text(
                    text = target.packageName,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }
    }
}
