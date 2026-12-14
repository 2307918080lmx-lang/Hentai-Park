package com.hentaipark.hentai_park

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.launch
import uniffi.park_ffi.StorageException

internal val dimensionLabels = mapOf("all" to "全部", "twoD" to "二次元", "threeD" to "三次元")
internal val mediaLabels = mapOf("all" to "全部", "image" to "图片", "video" to "视频", "voice" to "音声", "other" to "其他")

internal fun homeScopeSummary(prefs: ReaderPreferences): String =
    prefs.tr(
        "聚合搜索：{dimension}、{media}",
        mapOf(
            "dimension" to prefs.tr(if (prefs.homeDimension == "all") "全部内容" else dimensionLabels.getValue(prefs.homeDimension)),
            "media" to prefs.tr(if (prefs.homeMedia == "all") "全部类型" else mediaLabels.getValue(prefs.homeMedia)),
        ),
    )

internal fun activeScopeFilterText(prefs: ReaderPreferences): String = buildList {
    if (prefs.homeDimension != "all") add(prefs.tr(dimensionLabels.getValue(prefs.homeDimension)))
    if (prefs.homeMedia != "all") add(prefs.tr(mediaLabels.getValue(prefs.homeMedia)))
}.joinToString(" · ")

@Composable
internal fun HomeBar(
    prefs: ReaderPreferences,
    onHome: () -> Unit,
    onRankings: () -> Unit,
    onReverseSearch: () -> Unit,
    onSearch: () -> Unit,
    onOpenScope: () -> Unit,
    onSubscriptions: () -> Unit,
    onAllSites: (() -> Unit)?,
    onHistory: () -> Unit,
    onTranslate: () -> Unit,
    showBlocked: Boolean,
    onToggleBlocked: () -> Unit,
    onTavern: () -> Unit,
) {
    val colors = MaterialTheme.colorScheme
    var menuExpanded by remember { mutableStateOf(false) }
    val activeScope = activeScopeFilterText(prefs)
    val density = LocalDensity.current
    val measure = rememberTextMeasurer()
    val labelStyle = MaterialTheme.typography.labelLarge
    val subscriptions = prefs.tr("订阅")
    val brandWidth = with(density) { measure.measure("HentaiPark", labelStyle).size.width.toDp() } + 16.dp
    val subscriptionWidth = with(density) { measure.measure(subscriptions, labelStyle).size.width.toDp() } + 40.dp

    BoxWithConstraints(
        modifier = Modifier
            .fillMaxWidth()
            .padding(start = ParkGap.page, end = 8.dp),
    ) {
        val showShortcuts = maxWidth >= brandWidth + 240.dp
        val showSubscriptionLabel = maxWidth >= brandWidth + subscriptionWidth + (if (showShortcuts) 192.dp else 96.dp)
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            Box(
                modifier = Modifier
                    .weight(1f)
                    .heightIn(min = 48.dp)
                    .clip(RoundedCornerShape(12.dp))
                    .clickable(
                        role = Role.Button,
                        onClickLabel = prefs.tr("返回主页"),
                        onClick = onHome,
                    )
                    .padding(end = 8.dp),
                contentAlignment = Alignment.CenterStart,
            ) {
                Text(
                    text = "HentaiPark",
                    style = MaterialTheme.typography.labelLarge,
                    maxLines = 1,
                    softWrap = false,
                    overflow = TextOverflow.Ellipsis,
                    color = colors.onSurfaceVariant,
                )
            }
            if (showSubscriptionLabel) {
                TextButton(
                    onClick = onSubscriptions,
                    modifier = Modifier.heightIn(min = 48.dp),
                    contentPadding = PaddingValues(horizontal = ParkGap.s),
                    colors = ButtonDefaults.textButtonColors(contentColor = colors.onSurfaceVariant),
                ) {
                    Icon(painterResource(R.drawable.subscription_alert), null, Modifier.size(18.dp))
                    Spacer(Modifier.width(ParkGap.xs))
                    Text(subscriptions, style = labelStyle, maxLines = 1)
                }
            } else {
                IconButton(onClick = onSubscriptions) {
                    Icon(painterResource(R.drawable.subscription_alert), subscriptions, Modifier.size(20.dp),
                        tint = colors.onSurfaceVariant)
                }
            }
            if (showShortcuts) IconButton(onClick = onRankings) {
                Icon(
                    painterResource(R.drawable.ranking_action),
                    contentDescription = prefs.tr("排行"),
                    modifier = Modifier.size(20.dp),
                    tint = colors.onSurfaceVariant,
                )
            }
            if (showShortcuts) IconButton(onClick = onReverseSearch) {
                Icon(
                    painterResource(R.drawable.image_search_action),
                    contentDescription = prefs.tr("搜图"),
                    modifier = Modifier.size(20.dp),
                    tint = colors.onSurfaceVariant,
                )
            }
            IconButton(onClick = onSearch) {
                Box(
                    modifier = Modifier
                        .size(30.dp)
                        .background(colors.surfaceContainer, CircleShape),
                    contentAlignment = Alignment.Center,
                ) {
                    Icon(
                        painterResource(R.drawable.search_action),
                        contentDescription = prefs.tr("搜索"),
                        modifier = Modifier.size(18.dp),
                        tint = colors.onSurface,
                    )
                }
            }
            Box {
                IconButton(onClick = { menuExpanded = true }) {
                    Icon(
                        painterResource(R.drawable.more_action),
                        contentDescription = prefs.tr("更多"),
                        modifier = Modifier.size(20.dp),
                        tint = colors.onSurfaceVariant,
                    )
                }
                DropdownMenu(
                    expanded = menuExpanded,
                    onDismissRequest = { menuExpanded = false },
                ) {
                    if (!showShortcuts) {
                        DropdownMenuItem(
                            text = { Text(prefs.tr("排行")) },
                            leadingIcon = { Icon(painterResource(R.drawable.ranking_action), null) },
                            onClick = { menuExpanded = false; onRankings() },
                        )
                        DropdownMenuItem(
                            text = { Text(prefs.tr("搜图")) },
                            leadingIcon = { Icon(painterResource(R.drawable.image_search_action), null) },
                            onClick = { menuExpanded = false; onReverseSearch() },
                        )
                    }
                    DropdownMenuItem(
                        text = {
                            Text(
                                if (activeScope.isEmpty()) prefs.tr("筛选")
                                else "${prefs.tr("筛选")} · $activeScope",
                            )
                        },
                        leadingIcon = { Icon(painterResource(R.drawable.tune), null, Modifier.size(20.dp)) },
                        onClick = { menuExpanded = false; onOpenScope() },
                    )
                    if (onAllSites != null) DropdownMenuItem(
                        text = { Text(prefs.tr("全部站点")) },
                        leadingIcon = { Icon(painterResource(R.drawable.nav_discovery), null, Modifier.size(20.dp)) },
                        onClick = { menuExpanded = false; onAllSites() },
                    )
                    DropdownMenuItem(
                        text = { Text(prefs.tr("浏览历史")) },
                        leadingIcon = { Icon(painterResource(R.drawable.restore_order), null, Modifier.size(20.dp)) },
                        onClick = { menuExpanded = false; onHistory() },
                    )
                    HorizontalDivider(color = colors.outlineVariant)
                    DropdownMenuItem(
                        text = { Text(prefs.tr("内容翻译")) },
                        leadingIcon = { Icon(painterResource(R.drawable.translate_action), null, Modifier.size(20.dp)) },
                        onClick = { menuExpanded = false; onTranslate() },
                    )
                    DropdownMenuItem(
                        text = { Text(prefs.tr(if (showBlocked) "隐藏已屏蔽内容" else "显示已屏蔽内容")) },
                        leadingIcon = {
                            Icon(
                                painterResource(if (showBlocked) R.drawable.visibility_off else R.drawable.visibility),
                                null,
                                Modifier.size(20.dp),
                            )
                        },
                        onClick = { menuExpanded = false; onToggleBlocked() },
                    )
                    DropdownMenuItem(
                        text = { Text(prefs.tr("酒馆")) },
                        leadingIcon = { Icon(painterResource(R.drawable.settings_read), null, Modifier.size(20.dp)) },
                        onClick = { menuExpanded = false; onTavern() },
                    )
                }
            }
        }
    }
}

@Composable
internal fun DomainLinks(
    prefs: ReaderPreferences,
    current: String,
    openScope: () -> Unit,
    openAllSites: () -> Unit,
    select: (String) -> Unit,
) {
    BoxWithConstraints(Modifier.fillMaxWidth()) {
        val maxLinkWidth = maxWidth * 0.4f
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            DomainTabs(prefs, current, openScope, select, Modifier.weight(1f))
            if (current.isEmpty()) {
                VerticalDivider(Modifier.height(20.dp))
                TextButton(
                    onClick = openAllSites,
                    modifier = Modifier.heightIn(min = 48.dp).widthIn(max = maxLinkWidth),
                    contentPadding = PaddingValues(start = 10.dp, end = ParkGap.m),
                    colors = ButtonDefaults.textButtonColors(contentColor = MaterialTheme.colorScheme.onSurfaceVariant),
                ) {
                    Text(prefs.tr("全部站点"), Modifier.weight(1f, fill = false),
                        style = MaterialTheme.typography.labelLarge, maxLines = 2, overflow = TextOverflow.Ellipsis)
                    Icon(painterResource(R.drawable.settings_next), null, Modifier.size(16.dp))
                }
            }
        }
    }
    HorizontalDivider(Modifier.padding(horizontal = ParkGap.page), color = MaterialTheme.colorScheme.outlineVariant)
}

@Composable
private fun DomainTabs(
    prefs: ReaderPreferences,
    current: String,
    openScope: () -> Unit,
    select: (String) -> Unit,
    modifier: Modifier,
) {
    val domains = prefs.homeDomains
    val row = rememberLazyListState()
    LaunchedEffect(current, domains) {
        val index = if (current.isEmpty()) 0 else domains.indexOf(current) + 1
        val layout = row.layoutInfo
        val selected = layout.visibleItemsInfo.firstOrNull { it.index == index }
        if (selected == null || selected.offset < layout.viewportStartOffset ||
            selected.offset + selected.size > layout.viewportEndOffset) {
            row.scrollToItem(index)
        }
    }
    LazyRow(
        state = row,
        modifier = modifier.selectableGroup().padding(start = ParkGap.page, end = if (current.isEmpty()) ParkGap.s else ParkGap.page),
        horizontalArrangement = Arrangement.spacedBy(ParkGap.s),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        item(key = "overview-all") {
            ParkTab(
                label = prefs.tr("全部"),
                selected = current.isEmpty(),
                onClick = { select("") },
                onLongClick = openScope,
            )
        }
        items(domains, key = { it }) { id ->
            ParkTab(
                label = prefs.tr(domainNames[id] ?: id),
                selected = current == id,
                onClick = { select(id) },
                onLongClick = openScope,
            )
        }
    }
}

@Composable
internal fun ActiveScopeBar(
    prefs: ReaderPreferences,
    current: String,
    openSheet: () -> Unit,
    select: (String) -> Unit,
) {
    val text = activeScopeFilterText(prefs)
    if (text.isEmpty()) return
    val scope = rememberCoroutineScope()
    var saving by remember { mutableStateOf(false) }
    var failed by remember { mutableStateOf(false) }
    val colors = MaterialTheme.colorScheme
    Column(Modifier.fillMaxWidth().padding(horizontal = ParkGap.page, vertical = 2.dp)) {
        Surface(
            shape = RoundedCornerShape(12.dp),
            color = colors.secondaryContainer,
            contentColor = colors.onSecondaryContainer,
        ) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .clickable(enabled = !saving, onClick = openSheet)
                    .padding(start = 12.dp, end = 4.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Icon(painterResource(R.drawable.tune), null, Modifier.size(16.dp))
                Spacer(Modifier.width(8.dp))
                Text(
                    text = "${prefs.tr("筛选")} · $text",
                    style = MaterialTheme.typography.labelLarge,
                    fontWeight = FontWeight.Medium,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f),
                )
                IconButton(
                    enabled = !saving,
                    onClick = {
                        saving = true
                        scope.launch {
                            try {
                                prefs.setHomeScope("all", "all")
                                if (current.isNotEmpty() && current !in prefs.homeDomains) select("")
                                failed = false
                            } catch (_: StorageException) {
                                failed = true
                            } finally {
                                saving = false
                            }
                        }
                    },
                ) {
                    Icon(
                        painterResource(R.drawable.close_action),
                        contentDescription = prefs.tr("重置"),
                        modifier = Modifier.size(18.dp),
                    )
                }
            }
        }
        if (failed) {
            Text(
                prefs.tr("保存失败，请重试"),
                style = MaterialTheme.typography.bodySmall,
                color = colors.error,
                modifier = Modifier.padding(top = 4.dp),
            )
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class, ExperimentalLayoutApi::class)
@Composable
internal fun HomeScopeSheet(
    prefs: ReaderPreferences,
    current: String,
    select: (String) -> Unit,
    dismiss: () -> Unit,
) {
    val scope = rememberCoroutineScope()
    var saving by remember { mutableStateOf(false) }
    var failed by remember { mutableStateOf(false) }
    fun apply(dimension: String, media: String) {
        if (saving) return
        saving = true
        scope.launch {
            try {
                prefs.setHomeScope(dimension, media)
                if (current.isNotEmpty() && current !in prefs.homeDomains) select("")
                failed = false
            } catch (_: StorageException) {
                failed = true
            } finally {
                saving = false
            }
        }
    }
    val colors = MaterialTheme.colorScheme
    ModalBottomSheet(
        onDismissRequest = { if (!saving) dismiss() },
        sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true),
        containerColor = colors.surfaceContainerHigh,
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .verticalScroll(rememberScrollState())
                .padding(horizontal = ParkGap.page, vertical = ParkGap.s)
                .navigationBarsPadding(),
            verticalArrangement = Arrangement.spacedBy(ParkGap.m),
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    prefs.tr("筛选"),
                    style = MaterialTheme.typography.titleLarge,
                    fontFamily = FontFamily.Serif,
                    fontWeight = FontWeight.SemiBold,
                    modifier = Modifier.weight(1f),
                )
                if (prefs.homeDimension != "all" || prefs.homeMedia != "all") {
                    TextButton(
                        enabled = !saving,
                        onClick = { apply("all", "all") },
                    ) {
                        Text(prefs.tr("重置"))
                    }
                }
            }
            Text(
                prefs.tr("内容范围"),
                style = MaterialTheme.typography.titleSmall,
                color = colors.onSurfaceVariant,
            )
            FlowRow(
                horizontalArrangement = Arrangement.spacedBy(ParkGap.s),
                verticalArrangement = Arrangement.spacedBy(ParkGap.s),
            ) {
                dimensionLabels.forEach { (id, label) ->
                    val chosen = prefs.homeDimension == id
                    ScopeFilterChip(
                        label = prefs.tr(label),
                        selected = chosen,
                        enabled = !saving,
                        onClick = { apply(id, prefs.homeMedia) },
                    )
                }
            }
            Text(
                prefs.tr("媒体类型"),
                style = MaterialTheme.typography.titleSmall,
                color = colors.onSurfaceVariant,
            )
            FlowRow(
                horizontalArrangement = Arrangement.spacedBy(ParkGap.s),
                verticalArrangement = Arrangement.spacedBy(ParkGap.s),
            ) {
                mediaLabels.forEach { (id, label) ->
                    val chosen = prefs.homeMedia == id
                    ScopeFilterChip(
                        label = prefs.tr(label),
                        selected = chosen,
                        enabled = !saving,
                        onClick = { apply(prefs.homeDimension, id) },
                    )
                }
            }
            if (failed) {
                Text(
                    prefs.tr("保存失败，请重试"),
                    style = MaterialTheme.typography.bodySmall,
                    color = colors.error,
                )
            }
            Spacer(Modifier.height(ParkGap.s))
        }
    }
}

@Composable
private fun ScopeFilterChip(
    label: String,
    selected: Boolean,
    enabled: Boolean,
    onClick: () -> Unit,
) {
    val colors = MaterialTheme.colorScheme
    Box(
        modifier = Modifier
            .heightIn(min = 48.dp)
            .clip(CircleShape)
            .clickable(enabled = enabled, role = Role.RadioButton, onClick = onClick)
            .semantics {
                contentDescription = label
                this.selected = selected
            },
        contentAlignment = Alignment.Center,
    ) {
        Surface(
            shape = CircleShape,
            color = if (selected) colors.secondaryContainer else colors.surfaceContainerHighest,
            contentColor = if (selected) colors.onSecondaryContainer else colors.onSurface,
            border = if (selected) BorderStroke(1.dp, colors.primary) else null,
        ) {
            Box(
                modifier = Modifier
                    .heightIn(min = 36.dp)
                    .padding(horizontal = 16.dp),
                contentAlignment = Alignment.Center,
            ) {
                Text(
                    text = label,
                    style = MaterialTheme.typography.labelLarge,
                    fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Normal,
                    maxLines = 1,
                )
            }
        }
    }
}
