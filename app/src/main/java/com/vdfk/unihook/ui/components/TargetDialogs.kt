package com.vdfk.unihook.ui.components

import androidx.compose.foundation.Image
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.Rule
import androidx.compose.material.icons.rounded.ErrorOutline
import androidx.compose.material.icons.rounded.RestartAlt
import androidx.compose.material.icons.rounded.WarningAmber
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Checkbox
import androidx.compose.material3.ExperimentalMaterial3ExpressiveApi
import androidx.compose.material3.Icon
import androidx.compose.material3.LoadingIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.vdfk.unihook.core.RestartSelection
import com.vdfk.unihook.data.InstalledApp

@OptIn(ExperimentalMaterial3ExpressiveApi::class)
@Composable
fun ScopeDialog(
    targets: List<InstalledApp>,
    confirmed: Set<String>,
    busy: Boolean,
    onDismiss: () -> Unit,
    onSave: (Set<String>) -> Unit,
) {
    val targetPackages = remember(targets) { targets.map { it.packageName }.toSet() }
    var selected by remember(targetPackages) {
        mutableStateOf(confirmed.intersect(targetPackages))
    }
    var wasBusy by remember { mutableStateOf(false) }
    LaunchedEffect(busy) {
        if (wasBusy && !busy) {
            selected = confirmed.intersect(targetPackages)
        }
        wasBusy = busy
    }

    AlertDialog(
        onDismissRequest = { if (!busy) onDismiss() },
        shape = RoundedCornerShape(28.dp),
        icon = { Icon(Icons.AutoMirrored.Rounded.Rule, contentDescription = null) },
        title = { Text("作用域管理") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                if (targets.isEmpty()) {
                    Text(
                        text = "尚未安装支持的目标应用",
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                } else {
                    TargetChecklist(
                        targets = targets,
                        selected = selected,
                        enabled = !busy,
                        locked = false,
                        onToggle = { pkg ->
                            selected = if (pkg in selected) selected - pkg else selected + pkg
                        },
                    )
                }
                if (busy) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.Center,
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        LoadingIndicator(Modifier.size(28.dp))
                        Spacer(Modifier.width(10.dp))
                        Text(
                            text = "正在等待 LSPosed 响应…",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                }
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss, enabled = !busy) {
                Text("取消")
            }
        },
        confirmButton = {
            Button(
                onClick = { onSave(selected) },
                enabled = !busy && targets.isNotEmpty(),
            ) {
                Text("保存")
            }
        },
    )
}

@OptIn(ExperimentalMaterial3ExpressiveApi::class)
@Composable
fun RestartDialog(
    targets: List<InstalledApp>,
    fromDetail: Boolean,
    busy: Boolean,
    onDismiss: () -> Unit,
    onRestart: (Set<String>) -> Unit,
) {
    val targetKeys = remember(targets) { targets.map { it.packageName } }
    var selection by remember(targetKeys, fromDetail) {
        mutableStateOf(RestartSelection.create(targetKeys, fromDetail))
    }

    AlertDialog(
        onDismissRequest = { if (!busy) onDismiss() },
        shape = RoundedCornerShape(28.dp),
        icon = { Icon(Icons.Rounded.RestartAlt, contentDescription = null) },
        title = { Text("重启作用域") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                Text(
                    text = "重启选中应用，需要 Root",
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    textAlign = TextAlign.Center,
                    modifier = Modifier.fillMaxWidth(),
                )
                TargetChecklist(
                    targets = targets,
                    selected = selection.selected,
                    enabled = !busy,
                    locked = selection.locked,
                    onToggle = { selection = selection.toggle(it) },
                )
                if (busy) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.Center,
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        LoadingIndicator(Modifier.size(28.dp))
                        Spacer(Modifier.width(10.dp))
                        Text(
                            text = "正在重启所选应用…",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                }
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss, enabled = !busy) {
                Text("取消")
            }
        },
        confirmButton = {
            Button(
                onClick = { onRestart(selection.selected) },
                enabled = !busy && selection.selected.isNotEmpty(),
            ) {
                Text("重启")
            }
        },
    )
}

@Composable
fun ErrorDialog(
    message: String,
    onDismiss: () -> Unit,
) {
    AlertDialog(
        onDismissRequest = onDismiss,
        shape = RoundedCornerShape(28.dp),
        icon = {
            Icon(
                imageVector = Icons.Rounded.ErrorOutline,
                contentDescription = null,
                tint = MaterialTheme.colorScheme.error,
            )
        },
        title = { Text("操作失败") },
        text = {
            Text(
                text = message,
                style = MaterialTheme.typography.bodyMedium,
            )
        },
        confirmButton = {
            Button(onClick = onDismiss) {
                Text("确定")
            }
        },
    )
}

@Composable
fun DisableSafeModeDialog(
    onDismiss: () -> Unit,
    onConfirm: () -> Unit,
) {
    AlertDialog(
        onDismissRequest = onDismiss,
        shape = RoundedCornerShape(28.dp),
        icon = {
            Icon(
                imageVector = Icons.Rounded.WarningAmber,
                contentDescription = null,
                tint = MaterialTheme.colorScheme.error,
            )
        },
        title = { Text("关闭安全模式？") },
        text = {
            Text(
                text = "关闭后，若系统界面或系统桌面因兼容问题发生连续崩溃，模块将不再自动暂停 Hook。可能导致界面反复闪退或无法正常操作等严重问题",
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        },
        dismissButton = {
            TextButton(onClick = onDismiss) {
                Text("取消")
            }
        },
        confirmButton = {
            Button(
                onClick = onConfirm,
                colors = ButtonDefaults.buttonColors(
                    containerColor = MaterialTheme.colorScheme.error,
                    contentColor = MaterialTheme.colorScheme.onError,
                ),
            ) {
                Text("关闭")
            }
        },
    )
}

private const val MAX_VISIBLE_TARGETS = 4
private val TARGET_ROW_HEIGHT = 68.dp
private val TARGET_ROW_SPACING = 2.dp
private val MAX_CHECKLIST_HEIGHT =
    TARGET_ROW_HEIGHT * MAX_VISIBLE_TARGETS + TARGET_ROW_SPACING * (MAX_VISIBLE_TARGETS - 1)

@Composable
private fun TargetChecklist(
    targets: List<InstalledApp>,
    selected: Set<String>,
    enabled: Boolean,
    locked: Boolean,
    onToggle: (String) -> Unit,
) {
    LazyColumn(
        modifier = Modifier
            .fillMaxWidth()
            .heightIn(max = MAX_CHECKLIST_HEIGHT),
        verticalArrangement = Arrangement.spacedBy(TARGET_ROW_SPACING),
    ) {
        itemsIndexed(targets, key = { _, item -> item.packageName }) { index, target ->
            val checked = target.packageName in selected
            val shape = segmentedItemShape(index, targets.size)
            Surface(
                modifier = Modifier
                    .fillMaxWidth()
                    .height(TARGET_ROW_HEIGHT)
                    .clip(shape)
                    .then(
                        if (!locked && enabled) {
                            Modifier.clickable { onToggle(target.packageName) }
                        } else {
                            Modifier
                        },
                    ),
                shape = shape,
                color = if (checked) {
                    MaterialTheme.colorScheme.secondaryContainer.copy(alpha = 0.65f)
                } else {
                    MaterialTheme.colorScheme.surfaceContainerHigh
                },
            ) {
                Row(
                    modifier = Modifier
                        .fillMaxSize()
                        .padding(horizontal = 12.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Image(
                        bitmap = target.icon,
                        contentDescription = null,
                        contentScale = ContentScale.Fit,
                        modifier = Modifier.size(36.dp),
                    )
                    Spacer(Modifier.width(12.dp))
                    Column(Modifier.weight(1f)) {
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(6.dp),
                        ) {
                            Text(
                                text = target.label,
                                style = MaterialTheme.typography.titleSmall,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                                modifier = Modifier.weight(1f, fill = false),
                            )
                            target.channelLabel?.let { channel ->
                                ChannelBadge(label = channel)
                            }
                        }
                        Spacer(Modifier.height(1.dp))
                        Text(
                            text = target.packageName,
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                    Spacer(Modifier.width(8.dp))
                    Checkbox(
                        checked = checked,
                        onCheckedChange = if (locked) null else ({ onToggle(target.packageName) }),
                        enabled = enabled,
                    )
                }
            }
        }
    }
}
