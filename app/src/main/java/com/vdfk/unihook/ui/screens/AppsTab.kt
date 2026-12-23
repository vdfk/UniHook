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
import androidx.compose.material.icons.automirrored.rounded.KeyboardArrowRight
import androidx.compose.material.icons.automirrored.rounded.Rule
import androidx.compose.material.icons.rounded.Apps
import androidx.compose.material.icons.rounded.RestartAlt
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.ExperimentalMaterial3ExpressiveApi
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LargeFlexibleTopAppBar
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.nestedscroll.nestedScroll
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import com.vdfk.unihook.core.HookApp
import com.vdfk.unihook.data.AppGroup
import com.vdfk.unihook.data.ModuleState
import com.vdfk.unihook.ui.components.ChannelBadge
import com.vdfk.unihook.ui.components.InlineErrorBanner
import com.vdfk.unihook.ui.components.SectionHeader
import com.vdfk.unihook.ui.components.SegmentedCard
import com.vdfk.unihook.ui.components.StatusHeroCard

@OptIn(ExperimentalMaterial3Api::class, ExperimentalMaterial3ExpressiveApi::class)
@Composable
fun AppsTab(
    state: ModuleState,
    isBusy: Boolean,
    bottomPadding: Dp,
    onRestart: () -> Unit,
    onManageScope: () -> Unit,
    onOpenApp: (HookApp) -> Unit,
    onResetSafeMode: (String) -> Unit,
) {
    val scrollBehavior = TopAppBarDefaults.exitUntilCollapsedScrollBehavior()

    Scaffold(
        modifier = Modifier
            .fillMaxSize()
            .nestedScroll(scrollBehavior.nestedScrollConnection),
        containerColor = Color.Transparent,
        topBar = {
            LargeFlexibleTopAppBar(
                title = { Text("UniHook") },
                scrollBehavior = scrollBehavior,
                colors = TopAppBarDefaults.topAppBarColors(
                    containerColor = MaterialTheme.colorScheme.surface,
                    scrolledContainerColor = MaterialTheme.colorScheme.surfaceContainer,
                ),
                actions = {
                    IconButton(
                        onClick = onRestart,
                        enabled = !isBusy && state.connected && state.groups.isNotEmpty(),
                    ) {
                        Icon(Icons.Rounded.RestartAlt, contentDescription = "重启作用域")
                    }
                    IconButton(
                        onClick = onManageScope,
                        enabled = !isBusy && state.connected && state.catalogLoaded,
                    ) {
                        Icon(Icons.AutoMirrored.Rounded.Rule, contentDescription = "作用域管理")
                    }
                },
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
            item(key = "hero") {
                StatusHeroCard(
                    state = state,
                    isBusy = isBusy,
                    onResetSafeMode = onResetSafeMode,
                )
                Spacer(Modifier.height(14.dp))
            }

            state.error?.let { message ->
                item(key = "error") {
                    InlineErrorBanner(message = message)
                    Spacer(Modifier.height(14.dp))
                }
            }

            if (state.groups.isNotEmpty()) {
                val trippedPackages = state.safeMode.trippedTargets.mapTo(mutableSetOf()) { it.packageName }
                item(key = "section-apps") {
                    SectionHeader(title = "作用域应用")
                    Spacer(Modifier.height(6.dp))
                }

                itemsIndexed(
                    items = state.groups,
                    key = { _, group -> group.app.name },
                ) { index, group ->
                    AppGroupRow(
                        index = index,
                        count = state.groups.size,
                        group = group,
                        safeModeActive = group.targets.any { it.packageName in trippedPackages },
                        onClick = { onOpenApp(group.app) },
                    )
                }
            } else if (state.connected && state.catalogLoaded) {
                item(key = "empty-scope") {
                    EmptyScopeCard(
                        enabled = !isBusy,
                        onManageScope = onManageScope,
                    )
                }
            }
        }
    }
}

@Composable
private fun AppGroupRow(
    index: Int,
    count: Int,
    group: AppGroup,
    safeModeActive: Boolean,
    onClick: () -> Unit,
) {
    SegmentedCard(
        index = index,
        count = count,
        onClick = onClick,
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 18.dp, vertical = 16.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Image(
                bitmap = group.representative.icon,
                contentDescription = null,
                contentScale = ContentScale.Fit,
                modifier = Modifier.size(48.dp),
            )
            Spacer(Modifier.width(16.dp))
            Column(Modifier.weight(1f)) {
                Text(
                    text = group.title,
                    style = MaterialTheme.typography.titleMedium,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                val channelLabels = group.targets.mapNotNull { it.channelLabel }
                if (safeModeActive || channelLabels.isNotEmpty()) {
                    Spacer(Modifier.height(6.dp))
                    Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        if (safeModeActive) {
                            ChannelBadge(
                                label = "安全模式",
                                containerColor = MaterialTheme.colorScheme.errorContainer,
                                contentColor = MaterialTheme.colorScheme.onErrorContainer,
                            )
                        }
                        channelLabels.forEach { label ->
                            ChannelBadge(label = label)
                        }
                    }
                }
            }
            Spacer(Modifier.width(12.dp))
            Icon(
                imageVector = Icons.AutoMirrored.Rounded.KeyboardArrowRight,
                contentDescription = null,
                tint = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
}

@Composable
private fun EmptyScopeCard(
    enabled: Boolean,
    onManageScope: () -> Unit,
) {
    Surface(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 16.dp),
        shape = RoundedCornerShape(28.dp),
        color = MaterialTheme.colorScheme.surfaceContainerLow,
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 24.dp, vertical = 28.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            Icon(
                imageVector = Icons.Rounded.Apps,
                contentDescription = null,
                tint = MaterialTheme.colorScheme.primary,
                modifier = Modifier.size(36.dp),
            )
            Spacer(Modifier.height(12.dp))
            Text(
                text = "暂无作用域应用",
                style = MaterialTheme.typography.titleMedium,
            )
            Spacer(Modifier.height(6.dp))
            Text(
                text = "选择已安装的目标应用加入作用域后即可管理功能开关",
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                textAlign = TextAlign.Center,
            )
            Spacer(Modifier.height(18.dp))
            FilledTonalButton(
                onClick = onManageScope,
                enabled = enabled,
            ) {
                Icon(Icons.AutoMirrored.Rounded.Rule, contentDescription = null, modifier = Modifier.size(18.dp))
                Spacer(Modifier.width(8.dp))
                Text("管理作用域")
            }
        }
    }
}
