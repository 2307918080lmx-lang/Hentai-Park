package com.hentaipark.hentai_park

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import org.json.JSONObject
import uniffi.park_ffi.SourceImages

internal object ParkGap {
    val xs = 4.dp
    val s = 8.dp
    val m = 12.dp
    val l = 16.dp
    val xl = 24.dp
    val xxl = 32.dp
    val page = 16.dp
}

internal object ParkRadii {
    val tiny = 6.dp
    val small = 10.dp
    val medium = 16.dp
    val large = 24.dp
}

internal val parkShapes = Shapes(
    extraSmall = RoundedCornerShape(ParkRadii.tiny),
    small = RoundedCornerShape(ParkRadii.small),
    medium = RoundedCornerShape(ParkRadii.medium),
    large = RoundedCornerShape(ParkRadii.medium),
    extraLarge = RoundedCornerShape(ParkRadii.large),
)

internal object ParkScrims {
    val strong = Color(0xB3000000)
    val medium = Color(0x80000000)
    val soft = Color(0x4D000000)
    val faint = Color(0x26000000)
    val onScrim = Color(0xFFFFFFFF)
    val control = Color(0x33FFFFFF)
}

internal fun coverBorderStroke(colors: ColorScheme) =
    BorderStroke(0.5.dp, colors.onSurface.copy(alpha = 0.08f))

internal const val PORTRAIT_COVER_ASPECT = 0.7f

// 骨架和没有比例的列表缩略图使用媒体默认值。
internal fun coverFrameAspect(kind: String, category: String): Float = when {
    category == "shortvideo" || category == "aiDrama" -> 9f / 16f
    category == "live" || kind == "video" || kind == "article" -> 16f / 9f
    else -> PORTRAIT_COVER_ASPECT
}

internal fun siteGridAspect(items: List<JSONObject>, kind: String): Float {
    val first = items.firstOrNull()
    if (kind == "novel" || first?.optString("mediaKind") == "novel" || first?.optString("contentDomain") == "novel") {
        return PORTRAIT_COVER_ASPECT
    }
    val aspects = items.mapNotNull { item ->
        item.optDouble("coverAspect").takeIf { it.isFinite() && it > 0.0 }
    }.sorted()
    if (aspects.isEmpty()) {
        return when (kind) {
            "video", "voice", "article" -> 16f / 9f
            else -> PORTRAIT_COVER_ASPECT
        }
    }
    // 沿用 0.15.x 的取法，偶数个样本取中间偏大的一个，整组共用同一个画框。
    return aspects[aspects.size / 2].coerceIn(0.5, 1.9).toFloat()
}

internal fun adaptiveGridColumns(
    screenWidthDp: Int,
    fontScale: Float,
    fixedColumns: Int,
    landscape: Boolean,
): Int {
    if (fixedColumns in 2..4) return fixedColumns
    val effective = screenWidthDp / fontScale.coerceIn(1f, 1.5f)
    return if (landscape) {
        when {
            effective >= 1200f -> 5
            effective >= 900f -> 4
            effective >= 600f -> 3
            else -> 2
        }
    } else {
        when {
            effective >= 1200f -> 7
            effective >= 900f -> 5
            effective >= 600f -> 4
            effective >= 360f -> 3
            else -> 2
        }
    }
}

@Composable
internal fun ParkFilterChip(
    selected: Boolean,
    onClick: () -> Unit,
    label: @Composable () -> Unit,
    enabled: Boolean = true,
    shape: androidx.compose.ui.graphics.Shape = FilterChipDefaults.shape,
) {
    val colors = MaterialTheme.colorScheme
    FilterChip(
        selected = selected,
        onClick = onClick,
        label = {
            // 为勾号预留等宽空间，未选中时文字仍居中。
            Box(Modifier.padding(horizontal = if (selected) 0.dp else 8.dp)) { label() }
        },
        enabled = enabled,
        shape = shape,
        colors = FilterChipDefaults.filterChipColors(
            selectedContainerColor = colors.secondaryContainer,
            selectedLabelColor = colors.onSecondaryContainer,
            selectedLeadingIconColor = colors.onSecondaryContainer,
        ),
        leadingIcon = if (selected) {
            { Icon(painterResource(R.drawable.check_action), null, Modifier.size(16.dp)) }
        } else null,
    )
}

@Composable
internal fun ParkMenuChip(
    label: String,
    active: Boolean,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val colors = MaterialTheme.colorScheme
    Box(
        modifier = modifier
            .heightIn(min = 48.dp)
            .clip(CircleShape)
            .combinedClickable(onClick = onClick)
            .semantics { role = Role.Button; selected = active },
        contentAlignment = Alignment.Center,
    ) {
        Surface(
            shape = CircleShape,
            color = if (active) colors.secondaryContainer else colors.surface,
            contentColor = if (active) colors.onSecondaryContainer else colors.onSurfaceVariant,
        ) {
            Row(
                modifier = Modifier
                    .heightIn(min = 32.dp)
                    .padding(start = 6.dp, end = 4.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    text = label,
                    style = MaterialTheme.typography.labelLarge,
                    fontWeight = FontWeight.Medium,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f, fill = false),
                )
                Icon(painterResource(if (active) R.drawable.check_action else R.drawable.dropdown_arrow), null, Modifier.size(20.dp))
            }
        }
    }
}

@Composable
internal fun CoverTagPill(
    text: String,
    modifier: Modifier = Modifier,
) {
    Surface(
        modifier = modifier,
        shape = RoundedCornerShape(ParkRadii.tiny),
        color = ParkScrims.strong,
        contentColor = ParkScrims.onScrim,
    ) {
        Text(
            text = text,
            modifier = Modifier.padding(horizontal = 6.dp, vertical = 2.dp),
            style = MaterialTheme.typography.labelSmall,
            fontWeight = FontWeight.Medium,
            maxLines = 1,
            softWrap = false,
            overflow = TextOverflow.Ellipsis,
        )
    }
}

@Composable
internal fun WorkCoverBox(
    images: SourceImages?,
    url: String,
    title: String,
    kind: String,
    prefs: ReaderPreferences,
    aspect: Float,
    sourceBlurred: Boolean,
    live: Boolean,
    duration: String = "",
    badge: String = "",
    overlayTitle: Boolean = false,
    translated: Boolean = false,
    origin: CoverOrigin? = null,
    progress: Float = 0f,
    favorite: Boolean = false,
    modifier: Modifier = Modifier,
) {
    val colors = MaterialTheme.colorScheme
    val shape = RoundedCornerShape(if (overlayTitle) ParkRadii.tiny else ParkRadii.small)
    Box(
        modifier = modifier
            .fillMaxWidth()
            .aspectRatio(aspect.coerceIn(0.45f, 2.4f))
            .clip(shape)
            .background(colors.surfaceContainer)
            .border(coverBorderStroke(colors), shape),
    ) {
        if (url.startsWith("https://")) {
            OnlinePicture(
                images = images,
                url = url,
                title = title,
                prefs = prefs,
                cover = true,
                sourceBlurred = sourceBlurred,
                origin = origin,
                modifier = Modifier.fillMaxSize(),
            )
        } else {
            CoverPlaceholder(kind, if (live) title else null, Modifier.fillMaxSize(), subdued = true)
        }
        val marked = !live && favorite && prefs.favoriteOptions["badgeFavorite"] == true
        if (!live && (marked || badge.isNotEmpty() || (overlayTitle && duration.isNotEmpty()))) {
            Row(Modifier.fillMaxWidth().padding(6.dp), horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                Row(Modifier.weight(1f), verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                    if (marked) FavoriteMark(prefs)
                    if (badge.isNotEmpty()) CoverTagPill(badge)
                }
                if (overlayTitle && duration.isNotEmpty()) CoverTagPill(duration)
            }
        }
        if (!live && overlayTitle) {
            Box(
                modifier = Modifier
                    .align(Alignment.BottomCenter)
                    .fillMaxWidth()
                    .background(
                        Brush.verticalGradient(
                            0.0f to Color.Transparent,
                            0.32f to ParkScrims.strong.copy(alpha = 0.62f),
                            1.0f to ParkScrims.strong.copy(alpha = 0.86f),
                        )
                    )
                    .padding(start = 7.dp, end = 7.dp, top = 14.dp, bottom = 5.dp),
            ) {
                RemoteText(
                    original = title,
                    active = translated,
                    cardTitle = true,
                    prefs = prefs,
                    style = MaterialTheme.typography.labelMedium.copy(
                        color = ParkScrims.onScrim,
                        fontWeight = FontWeight.Medium,
                    ),
                    maxLines = 2,
                )
            }
        } else if (!live && duration.isNotEmpty()) {
            CoverTagPill(
                text = duration,
                modifier = Modifier
                    .align(Alignment.BottomEnd)
                    .padding(6.dp),
            )
        }
        if (!live && progress > 0f) WorkCardProgressBar(progress, Modifier.align(Alignment.BottomCenter))
    }
}

@Composable
internal fun FavoriteMark(prefs: ReaderPreferences) {
    Icon(painterResource(R.drawable.favorites_selected), prefs.tr("已收藏"),
        Modifier.size(20.dp).background(ParkScrims.medium, CircleShape).padding(3.dp),
        tint = ParkScrims.onScrim)
}

@Composable
internal fun ShelfSkeletonRow(
    aspect: Float,
    cardWidth: Dp,
    count: Int = 3,
    showTextLines: Boolean = true,
) {
    val colors = MaterialTheme.colorScheme
    val shape = RoundedCornerShape(ParkRadii.small)
    LazyRow(
        userScrollEnabled = false,
        modifier = Modifier.fillMaxWidth().padding(horizontal = ParkGap.page),
        horizontalArrangement = Arrangement.spacedBy(ParkGap.s),
    ) {
        items(count) {
            Column(Modifier.width(cardWidth)) {
                Box(
                    Modifier
                        .fillMaxWidth()
                        .aspectRatio(aspect.coerceIn(0.45f, 2.4f))
                        .clip(shape)
                        .background(colors.surfaceContainerHigh)
                )
                if (showTextLines) {
                    Spacer(Modifier.height(6.dp))
                    Box(
                        Modifier
                            .fillMaxWidth(0.88f)
                            .height(11.dp)
                            .clip(RoundedCornerShape(4.dp))
                            .background(colors.surfaceContainerHigh)
                    )
                    Spacer(Modifier.height(4.dp))
                    Box(
                        Modifier
                            .fillMaxWidth(0.55f)
                            .height(10.dp)
                            .clip(RoundedCornerShape(4.dp))
                            .background(colors.surfaceContainerHigh)
                    )
                }
            }
        }
    }
}

@Composable
internal fun ParkSectionHeader(
    title: String,
    modifier: Modifier = Modifier,
    titleStyle: TextStyle = MaterialTheme.typography.titleMedium.copy(
        fontFamily = FontFamily.Serif,
        fontWeight = FontWeight.SemiBold,
    ),
    trailing: (@Composable () -> Unit)? = null,
) {
    Row(
        modifier = modifier
            .fillMaxWidth()
            .padding(start = ParkGap.page, end = ParkGap.s),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(
            text = title,
            style = titleStyle,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.weight(1f),
        )
        if (trailing != null) {
            Spacer(Modifier.width(ParkGap.s))
            trailing()
        }
    }
}
