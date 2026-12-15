package com.hentaipark.hentai_park

import androidx.activity.compose.BackHandler
import androidx.activity.compose.LocalActivity
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.semantics.*
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.coroutines.launch

internal val settingsGroups = listOf(
    "使用" to listOf("外观", "阅读", "短视频", "书架与下载", "搜索与翻译"),
    "连接与隐私" to listOf("网络", "隐私与安全", "订阅与通知","内容过滤"),
    "数据" to listOf("站点", "存储", "备份", "关于"),
)
internal fun settingsIcon(section: String) = when (section) {
    "外观" -> R.drawable.settings_palette
    "阅读" -> R.drawable.settings_read
    "短视频" -> R.drawable.settings_video
    "书架与下载" -> R.drawable.nav_favorites
    "搜索与翻译" -> R.drawable.translate_action
    "网络" -> R.drawable.settings_network
    "隐私与安全" -> R.drawable.settings_privacy
    "订阅与通知" -> R.drawable.settings_notice
    "内容过滤" -> R.drawable.visibility_off
    "站点" -> R.drawable.tune
    "存储" -> R.drawable.settings_storage
    "备份" -> R.drawable.settings_backup
    else -> R.drawable.settings_info
}
internal val languages = mapOf("" to "跟随系统", "zh-Hans" to "简体中文", "zh-Hant" to "繁體中文",
    "en" to "English", "ja" to "日本語", "ko" to "한국어", "es" to "Español", "ru" to "Русский", "ar" to "العربية")
internal fun translationCode(locale: String) = when (locale) { "zh-Hans" -> "zh-CN"; "zh-Hant" -> "zh-TW"; else -> locale }
internal val translationLanguages = languages.filterKeys(String::isNotEmpty).mapKeys { translationCode(it.key) }
private val accents = mapOf(0xFFC96442L to "陶土", 0xFFB8862FL to "琥珀", 0xFF5F8A62L to "青苔",
    0xFF4F6FB8L to "靛蓝", 0xFF8A5C9EL to "梅紫", 0xFFC25878L to "樱粉")

internal fun ReaderPreferences.sectionSummary(section: String): String = when(section) {
    "外观" -> tr(listOf("跟随系统","浅色","深色").getOrElse(mode){"跟随系统"}) + " · " +
        (languages[language]?.takeIf { language.isNotEmpty() } ?: tr("跟随系统"))
    "阅读" -> tr(listOf("上下滚动（条漫）","左右翻页（从左到右）","左右翻页（日漫，从右到左）")[readerMode])
    "短视频" -> tr("预加载 {preload} 条，保留已看 {retained} 条",mapOf("preload" to shortPreload.toString(),"retained" to shortRetain.toString()))
    "书架与下载" -> if(libraryHours==0) tr("不自动检查更新") else tr("每 {hours} 小时检查更新",mapOf("hours" to libraryHours.toString()))
    "搜索与翻译" -> tr("多语言搜索、内容翻译")
    "内容过滤" -> if (hasBlockRules) tr("已启用") else tr("未屏蔽标签")
    "网络" -> proxyAddress(proxy)?.host?.let { host -> tr("代理 {proxy}",mapOf("proxy" to host)) } ?: tr("未设置代理")
    "隐私与安全" -> listOfNotNull("应用锁".takeIf {locked}, "模糊封面".takeIf {blurCovers}, "防截屏".takeIf {secure}).joinToString(" · ", transform=::tr)
    "订阅与通知" -> tr(if(subscriptionHours>0) "自动检查" else "已关闭")
    "存储" -> tr("缓存、下载、数据库占用与清理")
    "备份" -> tr(if(backupHours>0) "自动备份已开启" else "自动备份已关闭")
    else -> ""
}

@Composable
internal fun SettingsLayout(
    prefs: ReaderPreferences,
    title: String,
    back: () -> Unit,
    backEnabled: Boolean = true,
    notices: SnackbarHostState? = null,
    actions: @Composable RowScope.() -> Unit = {},
    content: @Composable ColumnScope.() -> Unit,
) {
    Box(Modifier.fillMaxSize().systemBarsPadding(), contentAlignment = Alignment.TopCenter) {
        Column(Modifier.widthIn(max = 760.dp).fillMaxSize()) {
            Row(Modifier.fillMaxWidth().heightIn(min = 48.dp).padding(horizontal = ParkGap.iconEdge),
                verticalAlignment = Alignment.CenterVertically) {
                ParkBackButton(prefs, backEnabled, back)
                ParkBarTitle(title)
                actions()
            }
            content()
        }
        if (notices != null) SnackbarHost(notices, Modifier.align(Alignment.BottomCenter))
    }
}

@Composable
internal fun SettingsScrollPage(
    prefs: ReaderPreferences, title: String, back: () -> Unit, notices: SnackbarHostState? = null,
    content: @Composable ColumnScope.() -> Unit,
) {
    SettingsLayout(prefs, title, back, notices = notices) {
        Column(Modifier.weight(1f).fillMaxWidth().verticalScroll(rememberScrollState())
            .padding(horizontal = ParkGap.page).padding(top = ParkGap.s, bottom = ParkGap.xl),
            verticalArrangement = Arrangement.spacedBy(ParkGap.l), content = content)
    }
}

@Composable
internal fun SettingChevron() {
    Icon(painterResource(R.drawable.settings_next), null, Modifier.size(20.dp),
        tint = MaterialTheme.colorScheme.onSurfaceVariant)
}

@Composable
internal fun SettingsPage(prefs: ReaderPreferences, section: String, appUpdateCheck: AppUpdateCheck, back: () -> Unit,
    backups: () -> Unit, updates: () -> Unit, subscriptions: () -> Unit, categories: () -> Unit) {
    val scope = rememberCoroutineScope()
    val activity = LocalActivity.current
    val notices = remember { SnackbarHostState() }
    var saving by remember { mutableStateOf(false) }
    var failed by remember { mutableStateOf(false) }
    var retryWrite by remember(section) { mutableStateOf<(suspend ()->Unit)?>(null) }
    var pendingBack by remember { mutableStateOf(false) }
    fun leave() { if (saving) pendingBack = true else back() }
    fun save(action: suspend () -> Unit) {
        if (saving) return
        saving = true
        retryWrite=null
        scope.launch {
            try { action(); failed = false; if (pendingBack) back() }
            catch (e: CancellationException) { throw e }
            catch (_: Exception) { failed = true;retryWrite=action }
            finally { saving = false; pendingBack = false }
        }
    }
    var showLicenses by rememberSaveable(section) { mutableStateOf(false) }
    var showLogs by rememberSaveable(section) { mutableStateOf(false) }
    if (showLogs) {
        RuntimeLogPage(prefs) { showLogs = false }
        return
    }
    if (showLicenses) {
        AppLicenses(prefs) { showLicenses = false }
        return
    }
    BackHandler(onBack = ::leave)
    SettingsScrollPage(prefs, prefs.tr(section), ::leave, notices) {
        when (section) {
            "内容过滤" -> BlockSettings(prefs, !saving) { patch, done -> save { prefs.changeBlockRules(patch); done() } }
            "外观" -> {
                SettingsGroup {
                    SettingsInset {
                        Text(prefs.tr("主题"), style = MaterialTheme.typography.bodyLarge)
                        FlowRow(horizontalArrangement = Arrangement.spacedBy(ParkGap.s)) {
                            listOf("跟随", "浅色", "深色").forEachIndexed { mode, label ->
                                ParkFilterChip(prefs.mode == mode, { save { prefs.theme(mode) } },
                                    { Text(prefs.tr(label)) }, enabled = !saving)
                            }
                        }
                    }
                    SettingsDivider()
                    SettingsInset {
                        AccentChoices(prefs, !saving) { seed -> save { prefs.changeAccent(seed) } }
                    }
                    SettingsDivider()
                    SettingChoice(prefs.tr("界面语言"), prefs.language, languages + ("" to prefs.tr("跟随系统")), !saving) {
                        save { prefs.saveLanguage(it); activity?.recreate() }
                    }
                }
                SettingsGroup {
                    InterestSetting(prefs, !saving) { selected -> save { prefs.setOnboardingCategories(selected) } }
                    SettingsDivider()
                    SettingChoice(prefs.tr("每行封面数"), prefs.gridColumns, mapOf(0 to prefs.tr("自动"), 2 to "2", 3 to "3", 4 to "4"), !saving) {
                        save { prefs.columns(it) }
                    }
                    SettingsDivider()
                    SettingsSwitch(prefs.tr("显示已收藏标记"), prefs.favoriteOptions["badgeFavorite"] == true, !saving) {
                        save { prefs.favoriteOption("badgeFavorite", it) }
                    }
                }
                SettingsGroup(title = prefs.tr("高级")) {
                    val rates = activity?.currentSizeModes().orEmpty().map { Math.round(it.refreshRate) }.distinct().sorted()
                    SettingChoice(prefs.tr("屏幕刷新率"), prefs.refreshRate,
                        mapOf(0 to prefs.tr("自动（最高刷新率）")) + rates.associateWith { "$it Hz" }, !saving,
                        summary = if (prefs.refreshRate == 0) prefs.tr("自动（跟随屏幕最高刷新率）") else "${prefs.refreshRate} Hz"
                    ) { hz -> save { prefs.changeRefreshRate(hz) } }
                }
            }
            "阅读" -> {
                SettingsGroup {
                    val directions = listOf("上下滚动（条漫）","左右翻页（从左到右）","左右翻页（日漫，从右到左）")
                    SettingChoice(prefs.tr("默认阅读模式"), prefs.readerMode, directions.mapIndexed { i, key -> i to prefs.tr(key) }.toMap(), !saving) {
                        save { prefs.readingDirection(it) }
                    }
                    SettingsDivider()
                    SettingChoice(prefs.tr("双页显示"), prefs.readerDual, mapOf("off" to prefs.tr("关闭"), "landscape" to prefs.tr("横屏时"), "always" to prefs.tr("总是")), !saving) { save { prefs.dualMode(it) } }
                    SettingsDivider()
                    SettingChoice(prefs.tr("预加载页数"), prefs.preloadPages, (0..10).associateWith(Int::toString), !saving) {
                        save { prefs.setComicPreload(it) }
                    }
                }
                SettingsGroup {
                    SettingsInset {
                        ReaderFontSlider(prefs.tr("字号"), prefs.fontSize, !saving) { font -> save { prefs.resize(font) } }
                    }
                }
            }
            "短视频" -> SettingsGroup {
                SettingChoice(prefs.tr("预加载视频数"), prefs.shortPreload, (0..20).associateWith(Int::toString), !saving) { save { prefs.shortVideoCount(true, it) } }
                SettingsDivider()
                SettingChoice(prefs.tr("保留已看视频数"), prefs.shortRetain, (0..5).associateWith(Int::toString), !saving) { save { prefs.shortVideoCount(false, it) } }
            }
            "书架与下载" -> {
                SettingsGroup {
                    SettingAction(prefs.tr("更新策略"), open = updates)
                    SettingsDivider()
                    SettingsSwitch(prefs.tr("收藏时选择分类"), prefs.askCategory, !saving) {
                        save { prefs.askFavoriteCategory(it) }
                    }
                    SettingsDivider()
                    SettingAction(prefs.tr("管理分类"), open = categories)
                }
                SettingsGroup {
                    PrivacyChoice(prefs.tr("读完后删除"), prefs.tr("已读章节"), prefs.deleteAfterRead, !saving) { save { prefs.changeDeleteAfterRead(it) } }
                    SettingsDivider()
                    PrivacyChoice(prefs.tr("仅在 Wi-Fi 下下载"), prefs.tr("使用移动数据时暂停，连上 Wi-Fi 后自动继续"),
                        prefs.downloadWifiOnly, !saving) { save { prefs.wifiDownloads(it) } }
                    SettingsDivider()
                    PrivacyChoice(prefs.tr("自动下载新章节"), prefs.tr("书库更新发现新章节后自动加入下载队列"),
                        prefs.libraryOptions.getValue("autoDownloadNew"), !saving) { save { prefs.libraryOption("autoDownloadNew", it) } }
                }
                DownloadLimits(prefs, !saving) { key, value -> save { prefs.downloadLimit(key, value) } }
                SettingsGroup {
                    SettingAction(prefs.tr("备份与恢复"), open = backups)
                }
            }
            "搜索与翻译" -> {
                SettingsGroup(footer = prefs.tr(translationNotice)) {
                    PrivacyChoice(prefs.tr("自动翻译可见内容"), prefs.tr("标题、简介等远端文字按界面语言显示，原文保留"),
                        prefs.autoTranslate, !saving) { save { prefs.autoTranslation(it) } }
                    SettingsDivider()
                    ListItem(headlineContent = { Text(prefs.tr("翻译服务")) },
                        supportingContent = { Text(prefs.tr("谷歌翻译")) },
                        colors = ListItemDefaults.colors(containerColor = Color.Transparent))
                }
                SettingsGroup(title = prefs.tr("多语言搜索")) {
                    SettingsInset {
                        TranslationTargets(prefs, prefs.translateTargets, !saving) { save { prefs.translationTargets(it) } }
                    }
                }
                var dictionaries by rememberSaveable { mutableStateOf(false) }
                SettingsGroup(title = prefs.tr("官方标签翻译包")) {
                    SettingAction(prefs.tr("翻译包管理"), prefs.tr("按站点和语言下载、更新或删除翻译包")) { dictionaries = true }
                    SettingsDivider()
                    SettingsSwitch(prefs.tr("提醒下载标签词库"), prefs.dictionaryReminders, !saving) {
                        save { prefs.setDictionaryReminders(it) }
                    }
                }
                if (dictionaries) DictionaryManager(prefs) { dictionaries = false }
            }
            "网络" -> SettingsGroup {
                NetworkSettingsFields(prefs, !saving, { scope.launch { notices.showSnackbar(prefs.tr("代理地址格式无效，请填写主机:端口")) } }, ::save)
            }
            "隐私与安全" -> {
                SettingsGroup {
                    PrivacyChoice(prefs.tr("在线搜索联想"), prefs.tr("开启后，输入中的关键词可能发送给多个站点。无痕模式下暂停。"),
                        prefs.onlineSearchSuggestions, !saving) { save { prefs.updateSearchSuggestions(it) } }
                    SettingsDivider()
                    PrivacyChoice(prefs.tr("模糊封面"), prefs.tr("在列表与预览中模糊所有封面"), prefs.blurCovers, !saving) { save { prefs.setBlurCovers(it) } }
                }
                SettingsGroup {
                    AppLockChoice(prefs, !saving) { save { prefs.setAppLock(it) } }
                    if (prefs.locked) {
                        SettingsDivider()
                        SettingChoice(prefs.tr("离开多久后重新锁定"), prefs.relockSeconds,
                            mapOf(0 to prefs.tr("立即"), 60 to prefs.tr("1 分钟"), 300 to prefs.tr("5 分钟"),
                                900 to prefs.tr("15 分钟")), !saving) { save { prefs.setRelockDelay(it) } }
                    }
                    SettingsDivider()
                    PrivacyChoice(prefs.tr("防截屏与多任务预览"), prefs.tr("最近任务中隐藏内容，并禁止截屏（Android）"), prefs.secure, !saving) { save { prefs.setSecureScreen(it) } }
                }
            }
            "订阅与通知" -> SettingsGroup {
                SettingsSwitch(prefs.tr("自动检查订阅更新"), prefs.subscriptionHours > 0, !saving) {
                    save { prefs.updateInterval(true, if (it) 6 else 0) }
                }
                SettingsDivider()
                SettingAction(prefs.tr("订阅与通知设置"), open = subscriptions)
            }
            "关于" -> {
                SettingsGroup {
                    SettingsInset {
                        Text("HentaiPark", style = MaterialTheme.typography.headlineSmall, fontFamily = FontFamily.Serif)
                        Text(
                            prefs.tr("可插拔的多站点漫画、图集、视频、小说与游戏客户端。内容来自第三方站点，仅限成年人在合法地区使用。"),
                            style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                }
                SettingsGroup(title = prefs.tr("更新")) {
                    for (isApp in listOf(true, false)) {
                        val enabled = if (isApp) prefs.autoAppUpdates else prefs.autoSourceUpdates
                        val title = if (isApp) "启动时检查软件更新" else "启动时检查插件更新"
                        val summary = if (isApp) "每次启动检查软件版本，有更新时提示，确认后在应用内下载并由系统确认安装。" else "每次启动检查官方插件，有更新时提示，确认后才安装。"
                        SettingsSwitch(prefs.tr(title), enabled, !saving, prefs.tr(summary)) {
                            save { prefs.updateChecks(isApp, it) }
                        }
                        SettingsDivider()
                    }
                    SettingsInset {
                        appUpdateCheck.checkedVersion?.let { Text("HentaiPark v$it", style = MaterialTheme.typography.bodyMedium) }
                        val checking = appUpdateCheck.loading
                        FilledTonalButton(enabled = appUpdateCheck.canCheck, onClick = appUpdateCheck::check) {
                            if (checking) CircularProgressIndicator(Modifier.size(18.dp), strokeWidth = 2.dp)
                            else Icon(painterResource(R.drawable.refresh_action), contentDescription = null, modifier = Modifier.size(18.dp))
                            Spacer(Modifier.width(ParkGap.s))
                            Text(prefs.tr(if (checking) "正在检查软件更新…" else "检查软件更新"))
                        }
                    }
                }
                val feedback = appUpdateCheck.notice
                LaunchedEffect(appUpdateCheck.requests, feedback) {
                    if (appUpdateCheck.requests > 0 && feedback != null) {
                        notices.showSnackbar(prefs.tr(feedback))
                        if (appUpdateCheck.notice == feedback) appUpdateCheck.notice = null
                    }
                }
                SettingsGroup(title = prefs.tr("诊断")) {
                    SettingAction(prefs.tr("运行日志"), prefs.tr("查看应用错误、崩溃堆栈与系统退出信息")) { showLogs = true }
                    SettingsDivider()
                    SettingAction(prefs.tr("开源许可证"), "AGPL-3.0-only") { showLicenses = true }
                }
            }
        }
        if (failed) Failure("保存失败，请重试", prefs::tr) { retryWrite?.let(::save) }
    }
}

@Composable
private fun AppLicenses(prefs: ReaderPreferences, dismiss: () -> Unit) {
    val context = androidx.compose.ui.platform.LocalContext.current
    var selected by rememberSaveable { mutableStateOf<String?>(null) }
    val listState = androidx.compose.foundation.lazy.rememberLazyListState()
    val assets = context.assets
    val files by produceState<List<String>?>(null, assets) {
        value = withContext(Dispatchers.IO) { assets.list("licenses")?.filter { it.endsWith(".txt") }?.sorted() ?: emptyList() }
    }
    val name = selected
    val paragraphs by produceState<Result<List<String>>?>(null, name, files) {
        value = null
        if (name != null && name in files.orEmpty()) value = withContext(Dispatchers.IO) {
            runCatching { assets.open("licenses/$name").bufferedReader().use { it.readText() }.split(Regex("\\n\\s*\\n")) }
        }
    }
    fun leave() { if (selected == null) dismiss() else selected = null }
    BackHandler(onBack = ::leave)
    SettingsLayout(prefs, name?.removeSuffix(".txt") ?: prefs.tr("开源许可证"), ::leave) {
        if (name == null) {
            androidx.compose.foundation.lazy.LazyColumn(state = listState,
                contentPadding = PaddingValues(horizontal = ParkGap.page, vertical = ParkGap.s)) {
                val entries = files.orEmpty()
                items(entries.size, key = { entries[it] }) { index ->
                    val top = if (index == 0) ParkRadii.medium else 0.dp
                    val bottom = if (index == entries.lastIndex) ParkRadii.medium else 0.dp
                    Surface(shape = RoundedCornerShape(top, top, bottom, bottom),
                        color = settingsGroupColor(), contentColor = MaterialTheme.colorScheme.onSurface) {
                        Column {
                            SettingAction(entries[index].removeSuffix(".txt")) { selected = entries[index] }
                            if (index < entries.lastIndex) SettingsDivider()
                        }
                    }
                }
            }
        } else if (paragraphs?.isFailure == true) {
            Text(prefs.tr("加载失败"), Modifier.padding(16.dp))
        } else {
            androidx.compose.foundation.text.selection.SelectionContainer {
                androidx.compose.foundation.lazy.LazyColumn(contentPadding = PaddingValues(16.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    val lines = paragraphs?.getOrNull().orEmpty()
                    items(lines.size) { index -> Text(lines[index],style = MaterialTheme.typography.bodyMedium) }
                }
            }
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun DownloadLimitSheet(prefs: ReaderPreferences, dismiss: () -> Unit) {
    val scope = rememberCoroutineScope()
    var saving by remember { mutableStateOf(false) }
    var failed by remember { mutableStateOf(false) }
    val height = androidx.compose.ui.platform.LocalConfiguration.current.screenHeightDp.dp
    ModalBottomSheet(onDismissRequest={ if(!saving) dismiss() },sheetState=rememberModalBottomSheetState(skipPartiallyExpanded=true)) {
        Column(Modifier.fillMaxWidth().heightIn(max=height*.85f).verticalScroll(rememberScrollState())
            .padding(horizontal=16.dp,vertical=12.dp)) {
            DownloadLimits(prefs,!saving) { key,value ->
                saving=true
                scope.launch {
                    try { prefs.downloadLimit(key,value); failed=false }
                    catch (cancel: kotlinx.coroutines.CancellationException) { throw cancel }
                    catch (_: Exception) { failed=true }
                    finally { saving=false }
                }
            }
            if(failed) Text(prefs.tr("保存失败，请重试"),color=MaterialTheme.colorScheme.error)
        }
    }
}

@Composable
private fun ReaderFontSlider(label: String, initial: Float, enabled: Boolean, change: (Float) -> Unit) {
    var font by remember { mutableFloatStateOf(initial) }
    SettingsSliderLabel(label, font.toInt())
    Slider(modifier = Modifier.semantics { contentDescription = label }, value = font, onValueChange = { font = it }, valueRange = 12f..42f, enabled = enabled,
        onValueChangeFinished = { change(font) })
}

@Composable
private fun DownloadLimits(prefs: ReaderPreferences, enabled: Boolean, change: (String, Int) -> Unit) {
    val labels = mapOf("downloadSiteConcurrency" to "同时下载站点数", "downloadTaskConcurrency" to "每站同时下载作品数",
        "downloadConcurrency" to "每个下载任务的并发页数")
    SettingsGroup(title = prefs.tr("下载并发"),
        footer = prefs.tr("站点与作品并发适用于漫画、视频、小说和游戏直链。并发页数仅用于漫画图片。调低上限不会中断正在下载的任务。")) {
        labels.entries.forEachIndexed { index, (key, name) ->
            if (index > 0) SettingsDivider()
            SettingsInset {
                DownloadLimitSlider(prefs.tr(name), prefs.downloadLimits.getValue(key), enabled) { change(key, it) }
            }
        }
    }
}

@Composable
private fun DownloadLimitSlider(label: String, saved: Int, enabled: Boolean, change: (Int) -> Unit) {
    var draft by remember(saved, enabled) { mutableIntStateOf(saved) }
    SettingsSliderLabel(label, draft)
    Slider(draft.toFloat(), { draft = kotlin.math.round(it).toInt() }, enabled = enabled,
        modifier = Modifier.semantics { contentDescription = label },
        valueRange = 1f..8f, steps = 6, onValueChangeFinished = { if (saved != draft) change(draft) })
}

@Composable
private fun AccentChoices(prefs: ReaderPreferences, enabled: Boolean, choose: (Long) -> Unit) {
    val colors = if (prefs.accentSeed in accents) accents else accents + (prefs.accentSeed to "当前")
    val dark = prefs.mode == 2 || prefs.mode == 0 && isSystemInDarkTheme()
    Text(prefs.tr("强调色"), style = MaterialTheme.typography.bodyLarge)
    Text(prefs.tr("只用在主要操作、进度、未读和选中状态上"), style = MaterialTheme.typography.bodyMedium,
        color = MaterialTheme.colorScheme.onSurfaceVariant)
    FlowRow(Modifier.widthIn(max = 360.dp).fillMaxWidth().selectableGroup(),
        horizontalArrangement = Arrangement.SpaceBetween) {
        for ((seed, name) in colors) {
            val active = seed == prefs.accentSeed
            val scheme = remember(seed, dark) { parkColors(dark, Color(seed.toInt())) }
            val label = prefs.tr(name)
            Box(Modifier.size(48.dp).selectable(active, enabled = enabled, role = Role.RadioButton) { choose(seed) }
                .semantics { contentDescription = label }.padding(6.dp).background(scheme.primary, CircleShape)
                .then(if (active) Modifier.border(2.dp, MaterialTheme.colorScheme.onSurface, CircleShape) else Modifier),
                contentAlignment = Alignment.Center) {
                if (active) Icon(painterResource(R.drawable.check_action), null, Modifier.size(20.dp), tint = scheme.onPrimary)
            }
        }
    }
    val preview = prefs.tr("预览") + " · " + prefs.tr(colors.getValue(prefs.accentSeed))
    Text(preview, Modifier.semantics { liveRegion = LiveRegionMode.Polite },
        style = MaterialTheme.typography.labelLarge, color = MaterialTheme.colorScheme.primary)
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun InterestSetting(prefs: ReaderPreferences, enabled: Boolean, save: (Set<String>) -> Unit) {
    val domains = remember(prefs.domainOrder) { uniffi.park_ffi.discoveryDomains(prefs.domainOrder, "all", "all") }
    var open by androidx.compose.runtime.saveable.rememberSaveable { mutableStateOf(false) }
    val summary = if (prefs.homeCategories.isEmpty()) prefs.tr("全部分类") else
        domains.filter { it in prefs.homeCategories }.joinToString(" · ") { prefs.tr(domainNames.getValue(it)) }
    SettingAction(prefs.tr("发现页的分类"), summary, enabled) { open = true }
    if (open) ModalBottomSheet(onDismissRequest = { open = false },
        sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)) {
        Column(Modifier.verticalScroll(rememberScrollState()).padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text(prefs.tr("发现页的分类"), style = MaterialTheme.typography.titleLarge)
            Text(prefs.tr("发现页会为这些分类放上书架。所有分类仍可在发现页顶部切换。"))
            val current = prefs.homeCategories.ifEmpty { domains.toSet() }
            InterestChoices(prefs, domains, current, enabled) { id ->
                val next = if (id in current) current - id else current + id
                if (next.isNotEmpty()) save(if (next.size == domains.size) emptySet() else domains.filter { it in next }.toSet())
            }
        }
    }
}

@Composable
private fun ProxySetting(prefs: ReaderPreferences, enabled: Boolean, invalid: () -> Unit, save: (String, () -> Unit) -> Unit) {
    var open by remember { mutableStateOf(false) }
    var address by remember { mutableStateOf("") }
    val proxy = proxyAddress(prefs.proxy)
    val summary = if (proxy?.host != null) "${proxy.host}:${proxy.proxyPort}" else prefs.tr("未设置（使用系统网络 / VPN）")
    SettingAction(prefs.tr("HTTP 代理"), summary, enabled) { address = prefs.proxy; open = true }
    if (open) AlertDialog(onDismissRequest = { if (enabled) open = false }, title = { Text(prefs.tr("HTTP 代理")) },
        text = { OutlinedTextField(address, { address = it }, singleLine = true, enabled = enabled,
            label = { Text(prefs.tr("填写代理主机:端口，留空表示不使用")) }) },
        dismissButton = { TextButton(enabled = enabled, onClick = { open = false }) { Text(prefs.tr("取消")) } },
        confirmButton = { TextButton(enabled = enabled, onClick = {
            val trimmed = address.trim()
            val uri = proxyAddress(trimmed)
            if (trimmed.isNotEmpty() && (uri == null || uri.port == -1 && "://" !in trimmed)) {
                open = false
                invalid()
            } else save(trimmed) { open = false }
        }) { Text(prefs.tr("保存")) } })
}

@Composable
@OptIn(ExperimentalMaterial3Api::class)
internal fun <T> SettingChoice(title: String, value: T, options: Map<T,String>, enabled: Boolean, summary: String? = null, change: (T) -> Unit) {
    var expanded by androidx.compose.runtime.saveable.rememberSaveable { mutableStateOf(false) }
    SettingAction(title, summary ?: options[value] ?: value.toString(), enabled) { expanded = true }
    if (expanded) ModalBottomSheet(onDismissRequest = { expanded = false },
        sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)) {
        val height = androidx.compose.ui.platform.LocalConfiguration.current.screenHeightDp.dp
        Column(Modifier.fillMaxWidth().heightIn(max = height * .7f).verticalScroll(rememberScrollState()).selectableGroup()) {
            Text(title, Modifier.padding(horizontal = ParkGap.page, vertical = ParkGap.s).semantics { heading() },
                style = MaterialTheme.typography.titleMedium)
            options.forEach { (id, label) ->
                ListItem(headlineContent = { Text(label) },
                    colors = ListItemDefaults.colors(containerColor = Color.Transparent),
                    trailingContent = {
                        if (id == value) Icon(painterResource(R.drawable.check_action), null,
                            Modifier.size(20.dp), tint = MaterialTheme.colorScheme.primary)
                    }, modifier = Modifier.selectable(selected = value == id, enabled = enabled, role = Role.RadioButton) {
                    expanded = false
                    change(id)
                })
            }
        }
    }
}

@Composable
internal fun NetworkSettingsFields(prefs:ReaderPreferences,enabled:Boolean,invalid:()->Unit,save:(suspend ()->Unit)->Unit) {
    SettingChoice(prefs.tr("每个站点的图片并发数"),prefs.imageConcurrency,(2..12).associateWith(Int::toString),enabled) {
        save { prefs.changeImageConcurrency(it) }
    }
    SettingsDivider()
    SettingChoice(prefs.tr("省流量模式"),prefs.dataSavingMode,
        mapOf("off" to prefs.tr("关闭"),"standard" to prefs.tr("普通省流"),"super" to prefs.tr("超级省流")),enabled) {
        save { prefs.setDataSavingMode(it) }
    }
    SettingsDivider()
    ProxySetting(prefs,enabled,invalid) {address,done->save {prefs.setNetworkProxy(address);done()} }
}
