package com.vdfk.unihook.ui.components

import androidx.compose.animation.animateColorAsState
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.ErrorOutline
import androidx.compose.material.icons.rounded.Layers
import androidx.compose.material.icons.rounded.Tune
import androidx.compose.material.icons.rounded.VerifiedUser
import androidx.compose.material3.ExperimentalMaterial3ExpressiveApi
import androidx.compose.material3.Icon
import androidx.compose.material3.LoadingIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.vdfk.unihook.core.HookFeature
import com.vdfk.unihook.data.ActivationState
import com.vdfk.unihook.data.ModuleState

@OptIn(ExperimentalMaterial3ExpressiveApi::class)
@Composable
fun StatusHeroCard(
    state: ModuleState,
    modifier: Modifier = Modifier,
) {
    val activation = state.activation
    val containerColor by animateColorAsState(
        targetValue = when (activation) {
            ActivationState.ACTIVE -> MaterialTheme.colorScheme.primaryContainer
            ActivationState.CHECKING -> MaterialTheme.colorScheme.surfaceContainerHigh
            ActivationState.INACTIVE -> MaterialTheme.colorScheme.errorContainer
        },
        label = "HeroContainerColor",
    )
    val contentColor by animateColorAsState(
        targetValue = when (activation) {
            ActivationState.ACTIVE -> MaterialTheme.colorScheme.onPrimaryContainer
            ActivationState.CHECKING -> MaterialTheme.colorScheme.onSurface
            ActivationState.INACTIVE -> MaterialTheme.colorScheme.onErrorContainer
        },
        label = "HeroContentColor",
    )

    val scopedCount = state.scopedCount
    val enabledFeatureCount = HookFeature.entries.count { state.features[it.key] == true }

    Surface(
        modifier = modifier
            .fillMaxWidth()
            .padding(horizontal = 16.dp),
        shape = RoundedCornerShape(28.dp),
        color = containerColor,
        contentColor = contentColor,
    ) {
        Column(Modifier.padding(20.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Box(
                    modifier = Modifier
                        .size(48.dp)
                        .clip(RoundedCornerShape(16.dp))
                        .background(contentColor.copy(alpha = if (activation == ActivationState.CHECKING) 0.08f else 0.14f)),
                    contentAlignment = Alignment.Center,
                ) {
                    when (activation) {
                        ActivationState.ACTIVE -> Icon(
                            imageVector = Icons.Rounded.VerifiedUser,
                            contentDescription = null,
                            tint = contentColor,
                            modifier = Modifier.size(26.dp),
                        )

                        ActivationState.CHECKING -> LoadingIndicator(
                            modifier = Modifier.size(26.dp),
                            color = contentColor,
                        )

                        ActivationState.INACTIVE -> Icon(
                            imageVector = Icons.Rounded.ErrorOutline,
                            contentDescription = null,
                            tint = contentColor,
                            modifier = Modifier.size(26.dp),
                        )
                    }
                }
                Spacer(Modifier.width(16.dp))
                Column(Modifier.weight(1f)) {
                    Text(
                        text = when (activation) {
                            ActivationState.ACTIVE -> "模块已激活"
                            ActivationState.CHECKING -> "正在检查模块状态..."
                            ActivationState.INACTIVE -> "模块未激活"
                        },
                        style = MaterialTheme.typography.headlineSmall,
                        color = contentColor,
                    )
                    if (activation == ActivationState.INACTIVE) {
                        Spacer(Modifier.height(2.dp))
                        Text(
                            text = "请在 LSPosed 中启用 UniHook 后返回",
                            style = MaterialTheme.typography.bodyMedium,
                            color = contentColor.copy(alpha = 0.82f),
                            maxLines = 2,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                }
            }

            if (activation == ActivationState.ACTIVE) {
                Spacer(Modifier.height(16.dp))
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    MetricChip(
                        icon = Icons.Rounded.Layers,
                        label = "作用域",
                        value = "$scopedCount 项",
                        tint = contentColor,
                        modifier = Modifier.weight(1f),
                    )
                    MetricChip(
                        icon = Icons.Rounded.Tune,
                        label = "已启用功能",
                        value = "$enabledFeatureCount/${HookFeature.entries.size}",
                        tint = contentColor,
                        modifier = Modifier.weight(1f),
                    )
                }
            }
        }
    }
}

@Composable
private fun MetricChip(
    icon: ImageVector,
    label: String,
    value: String,
    tint: Color,
    modifier: Modifier = Modifier,
) {
    Column(
        modifier = modifier
            .clip(RoundedCornerShape(18.dp))
            .background(tint.copy(alpha = 0.10f))
            .padding(horizontal = 14.dp, vertical = 12.dp),
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Icon(
                imageVector = icon,
                contentDescription = null,
                tint = tint.copy(alpha = 0.8f),
                modifier = Modifier.size(14.dp),
            )
            Spacer(Modifier.width(5.dp))
            Text(
                text = label,
                style = MaterialTheme.typography.labelSmall,
                color = tint.copy(alpha = 0.8f),
                maxLines = 1,
            )
        }
        Spacer(Modifier.height(4.dp))
        Text(
            text = value,
            style = MaterialTheme.typography.titleMedium,
            color = tint,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
    }
}

@Composable
fun InlineErrorBanner(
    message: String,
    modifier: Modifier = Modifier,
) {
    Surface(
        modifier = modifier
            .fillMaxWidth()
            .padding(horizontal = 16.dp),
        shape = RoundedCornerShape(20.dp),
        color = MaterialTheme.colorScheme.errorContainer,
        contentColor = MaterialTheme.colorScheme.onErrorContainer,
    ) {
        Row(
            modifier = Modifier.padding(horizontal = 16.dp, vertical = 14.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Box(
                modifier = Modifier
                    .size(32.dp)
                    .clip(CircleShape)
                    .background(MaterialTheme.colorScheme.onErrorContainer.copy(alpha = 0.12f)),
                contentAlignment = Alignment.Center,
            ) {
                Icon(
                    imageVector = Icons.Rounded.ErrorOutline,
                    contentDescription = null,
                    modifier = Modifier.size(18.dp),
                )
            }
            Spacer(Modifier.width(12.dp))
            Text(
                text = message,
                style = MaterialTheme.typography.bodyMedium,
                modifier = Modifier.weight(1f),
            )
        }
    }
}
