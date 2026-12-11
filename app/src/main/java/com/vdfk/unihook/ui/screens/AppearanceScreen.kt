package com.vdfk.unihook.ui.screens

import androidx.compose.animation.animateColorAsState
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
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
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.ArrowBack
import androidx.compose.material.icons.rounded.BrightnessAuto
import androidx.compose.material.icons.rounded.Check
import androidx.compose.material.icons.rounded.DarkMode
import androidx.compose.material.icons.rounded.Gesture
import androidx.compose.material.icons.rounded.LightMode
import androidx.compose.material.icons.rounded.SwipeRight
import androidx.compose.material.icons.rounded.VerticalAlignBottom
import androidx.compose.material3.ButtonGroupDefaults
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.ExperimentalMaterial3ExpressiveApi
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.MediumFlexibleTopAppBar
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.ToggleButton
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.material3.dynamicDarkColorScheme
import androidx.compose.material3.dynamicLightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.nestedscroll.nestedScroll
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import com.vdfk.unihook.data.ColorSeed
import com.vdfk.unihook.data.ThemeMode
import com.vdfk.unihook.data.UiPreferences
import com.vdfk.unihook.ui.components.SectionHeader
import com.vdfk.unihook.ui.components.SegmentedCard
import com.vdfk.unihook.ui.components.SegmentedSwitchRow
import com.vdfk.unihook.ui.theme.previewColorsFor

private data class SwatchOption(
    val label: String,
    val primary: Color,
    val container: Color,
    val checkTint: Color,
    val selected: Boolean,
    val onClick: () -> Unit,
)

@OptIn(ExperimentalMaterial3Api::class, ExperimentalMaterial3ExpressiveApi::class)
@Composable
fun AppearanceScreen(
    preferences: UiPreferences,
    onBack: () -> Unit,
    onThemeModeChange: (ThemeMode) -> Unit,
    onSelectDynamic: () -> Unit,
    onSelectColorSeed: (ColorSeed) -> Unit,
    onFloatingBottomBarChange: (Boolean) -> Unit,
    onPredictiveBackChange: (Boolean) -> Unit,
    onSwipeBackChange: (Boolean) -> Unit,
) {
    val scrollBehavior = TopAppBarDefaults.exitUntilCollapsedScrollBehavior()
    val context = LocalContext.current
    val systemDark = isSystemInDarkTheme()
    val effectiveDark = when (preferences.themeMode) {
        ThemeMode.SYSTEM -> systemDark
        ThemeMode.LIGHT -> false
        ThemeMode.DARK -> true
    }
    val dynamicScheme = if (effectiveDark) {
        dynamicDarkColorScheme(context)
    } else {
        dynamicLightColorScheme(context)
    }

    val swatches = buildList {
        add(
            SwatchOption(
                label = "动态",
                primary = dynamicScheme.primary,
                container = dynamicScheme.primaryContainer,
                checkTint = dynamicScheme.onPrimary,
                selected = preferences.dynamicColor,
                onClick = onSelectDynamic,
            ),
        )
        ColorSeed.entries.forEach { seed ->
            val preview = previewColorsFor(seed)
            add(
                SwatchOption(
                    label = seed.label,
                    primary = preview.primary,
                    container = preview.container,
                    checkTint = Color.White,
                    selected = !preferences.dynamicColor && preferences.colorSeed == seed,
                    onClick = { onSelectColorSeed(seed) },
                ),
            )
        }
    }

    Scaffold(
        modifier = Modifier
            .fillMaxSize()
            .nestedScroll(scrollBehavior.nestedScrollConnection),
        containerColor = MaterialTheme.colorScheme.surface,
        topBar = {
            MediumFlexibleTopAppBar(
                title = { Text("外观与主题") },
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
            item(key = "section-mode") {
                SectionHeader("外观")
                Spacer(Modifier.height(8.dp))
                ThemeModeSelector(
                    selected = preferences.themeMode,
                    onSelect = onThemeModeChange,
                )
                Spacer(Modifier.height(20.dp))
            }

            item(key = "section-color") {
                SectionHeader(title = "配色方案")
                Spacer(Modifier.height(6.dp))
            }

            item(key = "palette-picker") {
                SegmentedCard(index = 0, count = 1) {
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 16.dp, vertical = 18.dp),
                        verticalArrangement = Arrangement.spacedBy(14.dp),
                    ) {
                        swatches.chunked(3).forEach { rowItems ->
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.SpaceEvenly,
                            ) {
                                rowItems.forEach { option ->
                                    PaletteSwatch(
                                        option = option,
                                        modifier = Modifier.weight(1f),
                                    )
                                }
                            }
                        }
                    }
                }
                Spacer(Modifier.height(20.dp))
            }

            item(key = "section-navigation") {
                SectionHeader("导航与手势")
                Spacer(Modifier.height(6.dp))
            }

            item(key = "floating-bottom-bar") {
                SegmentedSwitchRow(
                    index = 0,
                    count = 3,
                    title = "悬浮底栏",
                    checked = preferences.floatingBottomBar,
                    icon = Icons.Rounded.VerticalAlignBottom,
                    onCheckedChange = onFloatingBottomBarChange,
                )
            }

            item(key = "predictive-back") {
                SegmentedSwitchRow(
                    index = 1,
                    count = 3,
                    title = "预测性返回手势",
                    checked = preferences.predictiveBack,
                    icon = Icons.Rounded.Gesture,
                    onCheckedChange = onPredictiveBackChange,
                )
            }

            item(key = "swipe-back") {
                SegmentedSwitchRow(
                    index = 2,
                    count = 3,
                    title = "侧划返回",
                    subtitle = "从任意位置向右侧划动以返回上一级",
                    checked = preferences.swipeBack,
                    icon = Icons.Rounded.SwipeRight,
                    onCheckedChange = onSwipeBackChange,
                )
            }
        }
    }
}

@OptIn(ExperimentalMaterial3ExpressiveApi::class)
@Composable
private fun ThemeModeSelector(
    selected: ThemeMode,
    onSelect: (ThemeMode) -> Unit,
) {
    val options = listOf(
        Triple(ThemeMode.SYSTEM, "跟随系统", Icons.Rounded.BrightnessAuto),
        Triple(ThemeMode.LIGHT, "浅色", Icons.Rounded.LightMode),
        Triple(ThemeMode.DARK, "深色", Icons.Rounded.DarkMode),
    )

    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 16.dp),
        horizontalArrangement = Arrangement.spacedBy(ButtonGroupDefaults.ConnectedSpaceBetween),
    ) {
        options.forEachIndexed { index, (mode, label, icon) ->
            val shapes = when (index) {
                0 -> ButtonGroupDefaults.connectedLeadingButtonShapes()
                options.lastIndex -> ButtonGroupDefaults.connectedTrailingButtonShapes()
                else -> ButtonGroupDefaults.connectedMiddleButtonShapes()
            }
            ToggleButton(
                checked = selected == mode,
                onCheckedChange = { if (it) onSelect(mode) },
                modifier = Modifier
                    .weight(1f)
                    .semantics { role = Role.RadioButton },
                shapes = shapes,
            ) {
                Icon(icon, contentDescription = null, modifier = Modifier.size(18.dp))
                Spacer(Modifier.width(6.dp))
                Text(label, maxLines = 1)
            }
        }
    }
}

@Composable
private fun PaletteSwatch(
    option: SwatchOption,
    modifier: Modifier = Modifier,
) {
    val ringColor by animateColorAsState(
        targetValue = if (option.selected) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.outlineVariant,
        label = "SwatchRing",
    )

    Column(
        horizontalAlignment = Alignment.CenterHorizontally,
        modifier = modifier
            .clip(RoundedCornerShape(18.dp))
            .clickable(onClick = option.onClick)
            .padding(vertical = 8.dp),
    ) {
        Box(
            modifier = Modifier
                .size(52.dp)
                .clip(CircleShape)
                .border(
                    width = if (option.selected) 2.5.dp else 1.dp,
                    color = ringColor,
                    shape = CircleShape,
                )
                .padding(4.dp)
                .clip(CircleShape)
                .background(option.container),
            contentAlignment = Alignment.Center,
        ) {
            Box(
                modifier = Modifier
                    .size(30.dp)
                    .clip(CircleShape)
                    .background(option.primary),
                contentAlignment = Alignment.Center,
            ) {
                if (option.selected) {
                    Icon(
                        imageVector = Icons.Rounded.Check,
                        contentDescription = null,
                        tint = option.checkTint,
                        modifier = Modifier.size(16.dp),
                    )
                }
            }
        }
        Spacer(Modifier.height(6.dp))
        Text(
            text = option.label,
            style = MaterialTheme.typography.labelMedium,
            color = if (option.selected) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }
}
