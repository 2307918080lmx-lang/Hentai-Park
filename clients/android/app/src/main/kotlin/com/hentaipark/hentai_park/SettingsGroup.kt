package com.hentaipark.hentai_park

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.selection.toggleable
import androidx.compose.material3.*
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import androidx.compose.ui.res.painterResource

@Composable
internal fun settingsGroupColor(): Color {
    val palette = MaterialTheme.colorScheme
    return if (palette.surface.luminance() < palette.onSurface.luminance()) {
        palette.surfaceContainer
    } else palette.surfaceContainerLowest
}

// The page owns the outer gutter. Only content without ListItem's own insets needs SettingsInset.
@Composable
internal fun SettingsGroup(
    title: String? = null,
    footer: String? = null,
    content: @Composable ColumnScope.() -> Unit,
) {
    Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(ParkGap.s)) {
        if (title != null) {
            Text(title, Modifier.semantics { heading() }, style = MaterialTheme.typography.titleSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        Surface(Modifier.fillMaxWidth(), shape = MaterialTheme.shapes.medium,
            color = settingsGroupColor(), contentColor = MaterialTheme.colorScheme.onSurface) {
            Column(content = content)
        }
        if (footer != null) {
            Text(footer, style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
    }
}

@Composable
internal fun SettingsDivider() {
    HorizontalDivider(Modifier.padding(horizontal = ParkGap.l), thickness = 0.5.dp,
        color = MaterialTheme.colorScheme.outlineVariant)
}

@Composable
internal fun SettingsInset(content: @Composable ColumnScope.() -> Unit) {
    Column(Modifier.fillMaxWidth().padding(horizontal = ParkGap.l, vertical = ParkGap.m),
        verticalArrangement = Arrangement.spacedBy(ParkGap.xs), content = content)
}

@Composable
private fun SettingsIcon(icon: Int) {
    val palette = MaterialTheme.colorScheme
    Box(Modifier.size(36.dp).background(palette.secondaryContainer, MaterialTheme.shapes.small),
        contentAlignment = Alignment.Center) {
        Icon(painterResource(icon), null, Modifier.size(21.dp), tint = palette.onSecondaryContainer)
    }
}

@Composable
internal fun SettingsSwitch(
    title: String,
    checked: Boolean,
    enabled: Boolean,
    detail: String? = null,
    icon: Int? = null,
    change: (Boolean) -> Unit,
) {
    ListItem(
        leadingContent = icon?.let { { SettingsIcon(it) } },
        headlineContent = { Text(title) },
        supportingContent = detail?.let { { Text(it) } },
        colors = ListItemDefaults.colors(containerColor = Color.Transparent),
        trailingContent = { Switch(checked, onCheckedChange = null, enabled = enabled) },
        modifier = Modifier.toggleable(checked, enabled = enabled, role = Role.Switch, onValueChange = change),
    )
}

@Composable
internal fun SettingAction(
    title: String,
    subtitle: String? = null,
    enabled: Boolean = true,
    icon: Int? = null,
    open: () -> Unit,
) {
    ListItem(
        leadingContent = icon?.let { { SettingsIcon(it) } },
        headlineContent = { Text(title) },
        supportingContent = subtitle?.let { { Text(it) } },
        colors = ListItemDefaults.colors(containerColor = Color.Transparent),
        trailingContent = { SettingChevron() },
        modifier = Modifier.clickable(enabled = enabled, role = Role.Button, onClick = open),
    )
}

@Composable
internal fun SettingsSliderLabel(label: String, value: Int) {
    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(ParkGap.m)) {
        Text(label, Modifier.weight(1f), style = MaterialTheme.typography.bodyLarge)
        Surface(shape = MaterialTheme.shapes.small, color = MaterialTheme.colorScheme.secondaryContainer,
            contentColor = MaterialTheme.colorScheme.onSecondaryContainer) {
            Text(value.toString(), Modifier.padding(horizontal = ParkGap.m, vertical = ParkGap.xs),
                style = MaterialTheme.typography.labelLarge)
        }
    }
}
