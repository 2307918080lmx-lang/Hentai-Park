package com.hentaipark.hentai_park

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp

internal val LocalParkPreferences = staticCompositionLocalOf<ReaderPreferences> { error("Missing Park preferences") }

@Composable
internal fun RowScope.ParkBarTitle(title: String, modifier: Modifier = Modifier) {
    Text(title, modifier.weight(1f).semantics { heading() }, style = MaterialTheme.typography.titleLarge,
        fontFamily = FontFamily.Serif, fontWeight = FontWeight.SemiBold,
        maxLines = 1, overflow = TextOverflow.Ellipsis)
}

@Composable
internal fun ParkBackButton(prefs: ReaderPreferences, enabled: Boolean = true, onClick: () -> Unit) {
    IconButton(onClick = onClick, enabled = enabled) {
        Icon(painterResource(R.drawable.back_action), prefs.tr("返回"))
    }
}

@Composable
internal fun ParkTab(
    label: String, selected: Boolean, enabled: Boolean = true,
    onLongClick: (() -> Unit)? = null, onClick: () -> Unit,
) {
    val colors = MaterialTheme.colorScheme
    Box(
        Modifier.heightIn(min = 48.dp).widthIn(min = 48.dp)
            .combinedClickable(enabled = enabled, role = Role.Tab, onClick = onClick, onLongClick = onLongClick)
            .semantics { this.selected = selected },
        contentAlignment = Alignment.Center,
    ) {
        Text(label, Modifier.padding(horizontal = ParkGap.xs, vertical = ParkGap.s),
            color = when {
                !enabled -> colors.onSurface.copy(alpha = 0.38f)
                selected -> colors.primary
                else -> colors.onSurfaceVariant
            },
            style = MaterialTheme.typography.titleSmall,
            fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Normal,
            maxLines = 1, overflow = TextOverflow.Ellipsis)
        if (selected) Box(Modifier.align(Alignment.BottomCenter).width(24.dp).height(3.dp)
            .background(colors.primary, RoundedCornerShape(2.dp)))
    }
}

@Composable
internal fun ParkTool(label: String, icon: Int? = null, enabled: Boolean = true, onClick: () -> Unit) {
    TextButton(
        onClick = onClick, enabled = enabled, modifier = Modifier.heightIn(min = 48.dp),
        contentPadding = PaddingValues(horizontal = 6.dp),
        colors = ButtonDefaults.textButtonColors(contentColor = MaterialTheme.colorScheme.onSurfaceVariant),
    ) {
        if (icon != null) {
            Icon(painterResource(icon), null, Modifier.size(17.dp))
            Spacer(Modifier.width(ParkGap.xs))
        }
        Text(label, style = MaterialTheme.typography.labelLarge)
    }
}

@Composable
internal fun ParkSearchSurface(
    focused: Boolean, modifier: Modifier = Modifier, content: @Composable RowScope.() -> Unit,
) {
    val colors = MaterialTheme.colorScheme
    Surface(
        modifier = modifier.heightIn(min = 48.dp), shape = RoundedCornerShape(24.dp),
        color = colors.surfaceContainerHigh,
        border = BorderStroke(if (focused) 1.dp else 0.8.dp, if (focused) colors.primary else colors.outlineVariant),
    ) {
        Row(Modifier.fillMaxWidth().padding(start = 14.dp, end = 4.dp),
            verticalAlignment = Alignment.CenterVertically, content = content)
    }
}

@Composable
internal fun ParkSearchInput(
    value: String, onValueChange: (String) -> Unit, hint: String,
    modifier: Modifier = Modifier, onSearch: (() -> Unit)? = null,
) {
    val prefs = LocalParkPreferences.current
    val focus = LocalFocusManager.current
    val colors = MaterialTheme.colorScheme
    var focused by remember { mutableStateOf(false) }
    val submit = { focus.clearFocus(); onSearch?.invoke(); Unit }
    ParkSearchSurface(focused, modifier.fillMaxWidth()) {
        if (onSearch == null) {
            Icon(painterResource(R.drawable.search_action), null, Modifier.size(18.dp), tint = colors.onSurfaceVariant)
            Spacer(Modifier.width(ParkGap.s))
        }
        BasicTextField(value, onValueChange, Modifier.weight(1f).padding(vertical = 10.dp)
            .semantics { if (value.isNotEmpty()) contentDescription = hint }
            .onFocusChanged { focused = it.isFocused },
            singleLine = true, textStyle = MaterialTheme.typography.bodyMedium.copy(color = colors.onSurface),
            cursorBrush = SolidColor(colors.primary),
            keyboardOptions = KeyboardOptions(imeAction = ImeAction.Search),
            keyboardActions = KeyboardActions(onSearch = { submit() }),
            decorationBox = { field ->
                Box(contentAlignment = Alignment.CenterStart) {
                    if (value.isEmpty()) Text(hint, style = MaterialTheme.typography.bodyMedium,
                        color = colors.onSurfaceVariant, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    field()
                }
            },
        )
        if (value.isNotEmpty()) IconButton(onClick = { onValueChange("") }) {
            Icon(painterResource(R.drawable.close_action), prefs.tr("清空"), Modifier.size(18.dp))
        }
        if (onSearch != null) IconButton(onClick = submit) {
            Icon(painterResource(R.drawable.search_action), prefs.tr("搜索"), Modifier.size(22.dp), tint = colors.primary)
        }
    }
}
