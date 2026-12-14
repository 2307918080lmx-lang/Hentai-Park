package com.hentaipark.hentai_park

import android.app.Activity
import android.app.KeyguardManager
import android.os.Bundle
import android.os.SystemClock
import android.view.WindowManager
import kotlinx.coroutines.launch
import uniffi.park_ffi.Request
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.toArgb
import androidx.core.view.WindowCompat
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import android.content.ClipData
import android.content.ClipboardManager
import org.json.JSONObject
import java.io.File
import java.util.Locale
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import uniffi.park_ffi.ProgressStore
import uniffi.park_ffi.CopyCatalog
import uniffi.park_ffi.StorageException

private val supportedLanguages = languages.keys.filter(String::isNotBlank)
    .map { Locale.forLanguageTag(it).language }.toSet()

private fun systemLanguage(locales: android.os.LocaleList): String =
    (0 until locales.size()).asSequence().map { locales[it] }
        .firstOrNull { it.language in supportedLanguages }?.toLanguageTag() ?: "en"

internal class ReaderPreferences(activity: Activity, internal val store: ProgressStore) {
    val displayOrder = SiteDisplayOrder()
    private val file = File(activity.filesDir, "park/settings.json")
    val authorPlaylists = AuthorPlaylistStore(File(file.parentFile, "author_playlists.json"))
    private val data = if (file.exists()) JSONObject(file.readText()) else JSONObject()
    fun lastLibraryCheck(): Long = if (file.exists()) JSONObject(file.readText()).optLong("lastLibraryUpdate") else 0
    val fullOnboarding = !data.optBoolean("onboarded") && (data.length() == 0 || data.optBoolean("adultConfirmed"))
    var redactedLogs by mutableStateOf(data.optString("logMode") == "redacted")
        private set
    suspend fun setRedactedLogs(value: Boolean) {
        save("logMode", JSONObject.quote(if (value) "redacted" else "full"))
        redactedLogs = value
    }
    var secure by mutableStateOf(data.optBoolean("secureScreen"))
        private set
    var locked by mutableStateOf(data.optBoolean("appLock"))
        private set
    val protectWindow get() = secure || locked
    var onboarded by mutableStateOf(data.optBoolean("onboarded"))
        private set
    var relockSeconds by mutableIntStateOf(data.optInt("appLockAfter", 0))
        private set
    val timeout get() = relockSeconds * 1000L
    suspend fun setRelockDelay(seconds: Int) {
        save("appLockAfter", seconds)
        relockSeconds = seconds
    }
    var incognito by mutableStateOf(data.optBoolean("incognito"))
        private set
    var onlineSearchSuggestions by mutableStateOf(data.optBoolean("onlineSearchSuggestions", false))
        private set
    suspend fun updateSearchSuggestions(enabled: Boolean) {
        save("onlineSearchSuggestions", enabled)
        onlineSearchSuggestions = enabled
    }
    var privacyGeneration = 0
        private set
    suspend fun setPrivateMode(enabled: Boolean) {
        save("incognito", enabled)
        if (enabled && !incognito) privacyGeneration++
        incognito = enabled
    }
    var proxy by mutableStateOf(data.optString("proxy"))
        private set
    var replyWithoutAsking by mutableStateOf(data.optJSONArray("replyWithoutAsking")?.let { rows ->
        (0 until rows.length()).mapNotNull { rows.opt(it) as? String }.toSet()
    }.orEmpty())
        private set
    suspend fun rememberReplyPermission(source: String) {
        val selected = replyWithoutAsking + source
        save("replyWithoutAsking",org.json.JSONArray(selected))
        replyWithoutAsking = selected
    }
    suspend fun setNetworkProxy(address: String) = withContext(kotlinx.coroutines.NonCancellable) {
        val previous = proxy
        try {
            check(withContext(Dispatchers.IO) { WebViewProxy.apply(address) })
            save("proxy", JSONObject.quote(address))
            proxy = address
        } catch (error: Exception) {
            withContext(Dispatchers.IO) { WebViewProxy.apply(previous) }
            throw error
        }
    }
    var autoAppUpdates by mutableStateOf(data.optBoolean("autoAppUpdates",true))
        private set
    var autoSourceUpdates by mutableStateOf(data.optBoolean("autoSourceUpdates",true))
        private set
    var ignoredAppVersion by mutableStateOf(data.optString("ignoredAppUpdate"))
        private set
    var ignoredPluginVersions by mutableStateOf(data.optJSONObject("ignoredSourceUpdates") ?: JSONObject())
        private set
    suspend fun ignoreAppUpdate(version: String) {
        save("ignoredAppUpdate", JSONObject.quote(version))
        ignoredAppVersion = version
    }
    suspend fun ignorePluginUpdates(versions: Map<String, String>) {
        val merged = JSONObject(ignoredPluginVersions.toString())
        for ((key, version) in versions) merged.put(key, version)
        save("ignoredSourceUpdates", merged)
        ignoredPluginVersions = merged
    }
    suspend fun updateChecks(app:Boolean,enabled:Boolean) {
        save(if(app)"autoAppUpdates" else "autoSourceUpdates",enabled)
        if(app)autoAppUpdates=enabled else autoSourceUpdates=enabled
    }
    var confirmed by mutableStateOf(data.optBoolean("adultConfirmed"))
        private set
    var mode by mutableIntStateOf(data.optInt("themeMode", 2))
        private set
    suspend fun theme(value: Int) { save("themeMode", value); mode = value }
    var accentSeed by mutableLongStateOf(data.optLong("seedColor", 0xFFC96442))
        private set
    val accent get() = Color(accentSeed.toInt())
    suspend fun changeAccent(seed: Long) { save("seedColor", seed); accentSeed = seed }
    var gridColumns by mutableIntStateOf(data.optInt("gridColumns", 0))
        private set
    suspend fun columns(count: Int) { save("gridColumns", count); gridColumns = count }
    var refreshRate by mutableIntStateOf(data.optInt("refreshRate", 0))
        private set
    suspend fun changeRefreshRate(hz: Int) { save("refreshRate", hz); refreshRate = hz }
    var favoriteSort by mutableStateOf(data.optString("librarySort").takeIf { it in setOf("read","updated","title") } ?: "added")
        private set
    var favoriteAscending by mutableStateOf(data.optBoolean("librarySortAsc"))
        private set
    suspend fun changeFavoriteSort(key: String) {
        val ascending = if (key == favoriteSort) !favoriteAscending else key == "title"
        withContext(Dispatchers.IO) { store.saveLibrarySort(key,ascending) }
        favoriteSort = key
        favoriteAscending = ascending
    }
    val favoriteOptions = mutableStateMapOf<String,Boolean>().apply {
        for (key in listOf("libraryFilterDownloaded","libraryFilterUnread","badgeSource","badgeDownloaded","badgeUnread","badgeFavorite"))
            put(key,data.optBoolean(key,key.startsWith("badge")))
    }
    suspend fun favoriteOption(key: String, value: Boolean) {
        require(key in favoriteOptions)
        save(key,value)
        favoriteOptions[key]=value
    }
    var favoriteKind by mutableStateOf(data.optString("libraryFilterKind","all"))
        private set
    var favoriteSources by mutableStateOf(data.optJSONArray("libraryFilterSources").strings().toSet())
        private set
    suspend fun setFavoriteKindFilter(kind: String) { save("libraryFilterKind",JSONObject.quote(kind));favoriteKind=kind }
    suspend fun setFavoriteSourceFilter(sources: Set<String>) { save("libraryFilterSources",org.json.JSONArray(sources.toList()));favoriteSources=sources }
    var readerMode by mutableIntStateOf(data.optInt("readerMode", 0).coerceIn(0,2))
        private set
    suspend fun readingDirection(value: Int) { save("readerMode", value); readerMode = value }
    var voiceBackground by mutableStateOf(data.optBoolean("voiceBackgroundPlayback"))
        private set
    suspend fun setVoiceBackgroundPlayback(value:Boolean){save("voiceBackgroundPlayback",value);voiceBackground=value}
    var danmakuArea by mutableStateOf(data.optString("danmakuArea","topHalf"))
        private set
    suspend fun saveDanmakuArea(value:String){save("danmakuArea",JSONObject.quote(value));danmakuArea=value}
    val rtlReader get() = readerMode == 2
    var preloadPages by mutableIntStateOf(data.optInt("preloadPages",4).coerceIn(0,10))
        private set
    suspend fun setComicPreload(value: Int) {
        require(value in 0..10)
        save("preloadPages", value)
        preloadPages = value
    }
    var shortPreload by mutableIntStateOf(data.optInt("shortVideoPreloadCount",2).coerceIn(0,20))
        private set
    var albumColumns by mutableIntStateOf(data.optInt("albumColumns",3).coerceIn(1,6))
        private set
    var albumCollapsed by mutableStateOf(data.optBoolean("albumCollapsed",false))
        private set
    suspend fun changeAlbumColumns(columns: Int) {
        require(columns in 1..6)
        save("albumColumns",columns.toString())
        albumColumns=columns
    }
    suspend fun changeAlbumCollapsed(value: Boolean) {
        save("albumCollapsed",value.toString())
        albumCollapsed=value
    }
    var shortRetain by mutableIntStateOf(data.optInt("shortVideoRetainedCount",2).coerceIn(0,5))
        private set
    suspend fun shortVideoCount(preload: Boolean, value: Int) {
        save(if (preload) "shortVideoPreloadCount" else "shortVideoRetainedCount", value)
        if (preload) shortPreload = value else shortRetain = value
    }
    var readerDual by mutableStateOf(data.optString("readerDual","off"))
        private set
    val comicOptions = ComicOptions(data, ::save)
    val readerCoverSingle get() = comicOptions.flag("readerCoverSingle")
    val readerSplitWide get() = comicOptions.flag("readerSplitWide")
    suspend fun dualMode(mode:String) { save("readerDual",JSONObject.quote(mode));readerDual=mode }
    val crop get() = comicOptions.flag("readerCrop")
    var blurCovers by mutableStateOf(data.optBoolean("blurCovers"))
        private set
    var favoritesGrid by mutableStateOf(data.optString("libraryDisplay", "grid") == "grid")
        private set
    var downloadsGrid by mutableStateOf(data.optString("downloadDisplay", "list") == "grid")
        private set
    var historyGrid by mutableStateOf(data.optString("historyDisplay", "list") == "grid")
        private set
    suspend fun setHistoryGridDisplay(value: Boolean) {
        save("historyDisplay", JSONObject.quote(if (value) "grid" else "list"))
        historyGrid = value
    }
    suspend fun setLibraryGrid(downloads: Boolean, value: Boolean) {
        save(if (downloads) "downloadDisplay" else "libraryDisplay", JSONObject.quote(if (value) "grid" else "list"))
        if (downloads) downloadsGrid = value else favoritesGrid = value
    }
    var domainOrder by mutableStateOf(data.optJSONArray("domainOrder").strings())
        private set
    suspend fun saveDomainOrder(domains: List<String>) {
        save("domainOrder", org.json.JSONArray(domains))
        domainOrder = domains
    }
    var rankingSelection by mutableStateOf(data.optJSONObject("rankingSelection") ?: JSONObject())
        private set
    private var filterPresets by mutableStateOf(data.optJSONObject("rememberedFilters") ?: JSONObject())
    fun filterPreset(key: String) = filterPresets.optJSONObject(key)
    private val presetEdits = kotlinx.coroutines.sync.Mutex()
    suspend fun rememberFilter(key: String, preset: JSONObject?) {
        presetEdits.lock()
        try {
            val next = JSONObject(filterPresets.toString())
            if (preset == null) next.remove(key) else next.put(key, preset)
            if (next.toString() != filterPresets.toString()) withContext(kotlinx.coroutines.NonCancellable) {
                save("rememberedFilters", next)
                filterPresets = next
            }
        } finally { presetEdits.unlock() }
    }
    private val rankingEdits = kotlinx.coroutines.sync.Mutex()
    suspend fun editRanking(edit: (JSONObject) -> Unit) {
        rankingEdits.lock()
        try {
            val updated = JSONObject(rankingSelection.toString()).also(edit)
            if (updated.toString() != rankingSelection.toString()) {
                kotlinx.coroutines.withContext(kotlinx.coroutines.NonCancellable) {
                    save("rankingSelection", updated)
                    rankingSelection = updated
                }
            }
        } finally { rankingEdits.unlock() }
    }
    var homeCategories by mutableStateOf(data.optJSONArray("homeCategories").strings().toSet())
        private set
    var imageConcurrency by mutableIntStateOf(data.optInt("imageConcurrency", 6).coerceIn(2, 12))
        private set
    var dataSavingMode by mutableStateOf(data.optString("dataSavingMode", "off"))
        private set
    val dataSaver get() = dataSavingMode != "off"
    var expandedDomains by mutableStateOf(data.optJSONArray("homeExpandedDomains").strings().toSet())
        private set
    var hiddenHomeSources by mutableStateOf(data.optJSONArray("homeHiddenSources").strings().toSet())
        private set
    private val homeEdits = kotlinx.coroutines.sync.Mutex()
    suspend fun toggleHomeSection(id: String, domain: Boolean) {
        homeEdits.lock()
        try {
            val current = if (domain) expandedDomains else hiddenHomeSources
            val next = if (id in current) current - id else current + id
            save(if (domain) "homeExpandedDomains" else "homeHiddenSources", org.json.JSONArray(next.toList()))
            if (domain) expandedDomains = next else hiddenHomeSources = next
        } finally { homeEdits.unlock() }
    }
    var homeDimension by mutableStateOf(data.optString("homeDimension").takeIf { it in dimensionLabels } ?: "all")
        private set
    var homeMedia by mutableStateOf(data.optString("homeMedia").takeIf { it in mediaLabels } ?: "all")
        private set
    val homeDomains by derivedStateOf { uniffi.park_ffi.discoveryDomains(domainOrder, homeDimension, homeMedia) }
    suspend fun setHomeScope(dimension: String, media: String) {
        withContext(Dispatchers.IO) { store.saveDiscoveryScope(dimension, media) }
        homeDimension = dimension
        homeMedia = media
    }
    var filterJson by mutableStateOf(JSONObject().apply {
        for (key in listOf("blockedTags","blockedTagAliases","blockPresets","blockedWorks","blockedAuthors"))
            data.opt(key)?.let { put(key,it) }
    }.toString())
        private set
    fun contentFilter() = uniffi.park_ffi.ContentFilter(filterJson)
    val hasBlockRules by derivedStateOf {
        val rules=JSONObject(filterJson)
        (rules.optJSONArray("blockedTags")?.length() ?: 0)>0 ||
            listOf("blockedAuthors","blockedWorks").any { (rules.optJSONObject(it)?.length() ?: 0)>0 } ||
            rules.optJSONObject("blockPresets")?.let { p -> p.keys().asSequence().any { p.optJSONObject(it)?.optBoolean("on")==true } }==true
    }
    suspend fun changeBlockRules(patch: JSONObject) {
        withContext(Dispatchers.IO) {store.saveBlockRules(patch.toString())}
        filterJson=JSONObject(filterJson).apply { for(key in patch.keys()) put(key,patch.get(key)) }.toString()
    }
    suspend fun addBlockedTag(tag: String) {
        val tags = withContext(Dispatchers.IO) { store.addBlockedTag(tag) }
        filterJson = JSONObject(filterJson).put("blockedTags", org.json.JSONArray(tags)).toString()
    }
    var aggregateExcluded by mutableStateOf(data.optJSONArray("aggregateExcluded").strings().toSet())
        private set
    suspend fun aggregateScope(excluded:Set<String>){
        save("aggregateExcluded",org.json.JSONArray(excluded.toList()))
        aggregateExcluded=excluded
    }
    val downloadDirectory = data.optString("downloadDirectory")
    var libraryHours by mutableIntStateOf(data.optInt("libraryUpdateHours",0))
        private set
    var subscriptionHours by mutableIntStateOf(data.optInt("subscriptionUpdateHours",6))
        private set
    var subscriptionNotifications by mutableStateOf(data.optBoolean("subscriptionNotifications"))
        private set
    var subscriptionPreview by mutableStateOf(data.optBoolean("subscriptionNotificationPreview"))
        private set
    suspend fun updateInterval(subscriptions:Boolean,hours:Int) {
        save(if(subscriptions)"subscriptionUpdateHours" else "libraryUpdateHours",hours)
        if(subscriptions) subscriptionHours=hours else libraryHours=hours
    }
    suspend fun updateNotificationOption(preview:Boolean,value:Boolean) {
        save(if(preview)"subscriptionNotificationPreview" else "subscriptionNotifications",value)
        if(preview) subscriptionPreview=value else subscriptionNotifications=value
    }
    val libraryOptions = mutableStateMapOf(
        "updateOnlyMultiChapter" to data.optBoolean("updateOnlyMultiChapter",true),
        "updateSkipUnread" to data.optBoolean("updateSkipUnread"),
        "updateSkipNotStarted" to data.optBoolean("updateSkipNotStarted"),
        "autoDownloadNew" to data.optBoolean("autoDownloadNew")
    )
    var askCategory by mutableStateOf(data.optBoolean("askCategoryOnFavorite"))
        private set
    suspend fun askFavoriteCategory(enabled: Boolean) {
        save("askCategoryOnFavorite", enabled)
        askCategory = enabled
    }
    suspend fun libraryOption(key:String,value:Boolean){
        require(key in libraryOptions)
        save(key,value)
        libraryOptions[key]=value
    }
    var deleteAfterRead by mutableStateOf(data.optBoolean("deleteAfterRead"))
        private set
    suspend fun changeDeleteAfterRead(enabled:Boolean) {
        save("deleteAfterRead",enabled)
        deleteAfterRead=enabled
    }
    var downloadWifiOnly by mutableStateOf(data.optBoolean("downloadWifiOnly"))
        private set
    suspend fun wifiDownloads(enabled: Boolean) {
        save("downloadWifiOnly", enabled)
        downloadWifiOnly = enabled
    }
    val downloadLimits = mutableStateMapOf(
        "downloadSiteConcurrency" to data.optInt("downloadSiteConcurrency",3).coerceIn(1,8),
        "downloadTaskConcurrency" to data.optInt("downloadTaskConcurrency",1).coerceIn(1,8),
        "downloadConcurrency" to data.optInt("downloadConcurrency",3).coerceIn(1,8),
    )
    val downloadSites get() = downloadLimits.getValue("downloadSiteConcurrency").toUInt()
    val downloadWorks get() = downloadLimits.getValue("downloadTaskConcurrency").toUInt()
    val downloadPages get() = downloadLimits.getValue("downloadConcurrency").toUInt()
    suspend fun downloadLimit(key: String, value: Int) {
        require(key in downloadLimits && value in 1..8)
        save(key,value)
        downloadLimits[key] = value
    }
    var pdfPages by mutableIntStateOf(data.optInt("pdfPagesPerFile",300).coerceIn(0,5000))
        private set
    suspend fun pdfLimit(pages:Int) {
        save("pdfPagesPerFile", pages)
        pdfPages=pages
    }
    val translateEngine = data.optString("translateEngine").ifBlank { "google" }
    var autoTranslate by mutableStateOf(data.optBoolean("autoTranslateContent"))
        private set
    var dictionaryReminders by mutableStateOf(data.optBoolean("tagDownloadReminders",true))
        private set
    var ignoredDictionaries by mutableStateOf(data.optJSONArray("tagDownloadIgnoredSources")?.strings()?.toSet().orEmpty())
        private set
    suspend fun setDictionaryReminders(enabled: Boolean) {
        save("tagDownloadReminders",enabled)
        dictionaryReminders = enabled
        if (enabled) ignoredDictionaries = emptySet()
    }
    suspend fun ignoreDictionary(site: String) {
        val ignored = ignoredDictionaries + site
        save("tagDownloadIgnoredSources",org.json.JSONArray(ignored.toList()))
        ignoredDictionaries = ignored
    }
    var translateTargets by mutableStateOf(data.optJSONArray("translateTargets")?.strings()?.toSet() ?: translationLanguages.keys)
        private set
    suspend fun autoTranslation(enabled: Boolean) {
        save("autoTranslateContent", enabled)
        autoTranslate = enabled
    }
    suspend fun translationTargets(targets: Set<String>) {
        save("translateTargets", org.json.JSONArray(targets.toList()))
        translateTargets = targets
    }
    var fontSize by mutableFloatStateOf(data.optDouble("novelFontSize", 22.0).toFloat().coerceIn(12f,42f))
        private set
    var novelFont by mutableStateOf(data.optString("novelFont", "serif"))
        private set
    var novelBold by mutableStateOf(data.optBoolean("novelBold", false))
        private set
    var novelJustify by mutableStateOf(data.optBoolean("novelJustify", false))
        private set
    var novelLineHeight by mutableFloatStateOf(data.optDouble("novelLineHeight", 1.8).toFloat().coerceIn(1.2f, 2.8f))
        private set
    var novelLetterSpacing by mutableFloatStateOf(data.optDouble("novelLetterSpacing", 0.0).toFloat().coerceIn(0f, 4f))
        private set
    var novelMargin by mutableFloatStateOf(data.optDouble("novelMargin", 20.0).toFloat().coerceIn(8f, 48f))
        private set
    var novelParagraphGap by mutableFloatStateOf(data.optDouble("novelParagraphGap", 12.0).toFloat().coerceIn(0f, 36f))
        private set
    var novelIndent by mutableStateOf(data.optBoolean("novelIndent", true))
        private set
    var novelTheme by mutableStateOf(data.optString("novelTheme", "paper"))
        private set
    var novelOrientation by mutableStateOf(data.optString("novelOrientation", "auto"))
        private set
    var novelDim by mutableFloatStateOf(data.optDouble("novelDim", 0.0).toFloat().coerceIn(0f,.7f))
        private set
    var novelBrightness by mutableFloatStateOf(data.optDouble("novelBrightness", -1.0).toFloat().coerceIn(-1f,1f))
        private set
    var novelMode by mutableStateOf(if (data.optString("novelMode") == "paged") "paged" else "scroll")
        private set
    var novelSpeechRate by mutableFloatStateOf(data.optDouble("novelSpeechRate", .5).toFloat().coerceIn(.2f,.8f))
        private set
    suspend fun changeNovelSpeechRate(value: Float) {
        val rate = value.coerceIn(.2f,.8f)
        save("novelSpeechRate", rate)
        novelSpeechRate = rate
    }
    var novelAutoScroll by mutableFloatStateOf(data.optDouble("novelAutoScroll", 30.0).toFloat().coerceIn(10f,100f))
        private set
    var novelShowStatus by mutableStateOf(data.optBoolean("novelShowStatus", true))
        private set
    suspend fun changeNovelMode(value: String) {
        require(value == "paged" || value == "scroll")
        save("novelMode", JSONObject.quote(value))
        novelMode = value
    }
    suspend fun changeNovelAutoScroll(value: Float) {
        val speed = value.coerceIn(10f,100f)
        save("novelAutoScroll", speed)
        novelAutoScroll = speed
    }
    suspend fun changeNovelShowStatus(enabled: Boolean) {
        save("novelShowStatus", enabled)
        novelShowStatus = enabled
    }
    var novelTapToPage by mutableStateOf(data.optBoolean("novelTapToPage", true))
        private set
    var novelAnimate by mutableStateOf(data.optBoolean("novelAnimate", true))
        private set
    suspend fun changeNovelTapToPage(enabled: Boolean) {
        save("novelTapToPage", enabled)
        novelTapToPage = enabled
    }
    suspend fun changeNovelAnimate(enabled: Boolean) {
        save("novelAnimate", enabled)
        novelAnimate = enabled
    }
    var novelVolumeKeys by mutableStateOf(data.optBoolean("novelVolumeKeys", false))
        private set
    suspend fun changeNovelBrightness(value: Float) {
        save("novelBrightness", value)
        novelBrightness = value
    }
    suspend fun changeNovelVolumeKeys(enabled: Boolean) {
        save("novelVolumeKeys", enabled)
        novelVolumeKeys = enabled
    }
    var novelKeepScreenOn by mutableStateOf(data.optBoolean("novelKeepScreenOn", true))
        private set
    suspend fun changeNovelGap(value: Float) {
        save("novelParagraphGap", value)
        novelParagraphGap = value
    }
    suspend fun changeNovelIndent(value: Boolean) {
        save("novelIndent", value)
        novelIndent = value
    }
    suspend fun changeNovelTheme(value: String) {
        save("novelTheme", JSONObject.quote(value))
        novelTheme = value
    }
    suspend fun changeNovelOrientation(value: String) {
        save("novelOrientation", JSONObject.quote(value))
        novelOrientation = value
    }
    suspend fun changeNovelDim(value: Float) {
        save("novelDim", value)
        novelDim = value
    }
    suspend fun changeNovelKeepScreenOn(value: Boolean) {
        save("novelKeepScreenOn", value)
        novelKeepScreenOn = value
    }
    suspend fun setNovelFamily(value: String) {
        save("novelFont", JSONObject.quote(value))
        novelFont = value
    }
    suspend fun setNovelWeight(bold: Boolean) {
        save("novelBold", bold)
        novelBold = bold
    }
    suspend fun setNovelAlignment(justify: Boolean) {
        save("novelJustify", justify)
        novelJustify = justify
    }
    suspend fun setNovelLineHeight(value: Float) {
        save("novelLineHeight", value)
        novelLineHeight = value
    }
    suspend fun setNovelLetterSpacing(value: Float) {
        save("novelLetterSpacing", value)
        novelLetterSpacing = value
    }
    suspend fun setNovelMargin(value: Float) {
        save("novelMargin", value)
        novelMargin = value
    }
    val language = data.optString("language")
    suspend fun saveLanguage(code: String) = save("language", JSONObject.quote(code))
    val copy = CopyCatalog(language.ifBlank { systemLanguage(activity.resources.configuration.locales) }, null)
    val locale = copy.locale()
    val layoutDirection = if (android.text.TextUtils.getLayoutDirectionFromLocale(Locale.forLanguageTag(locale)) ==
        android.view.View.LAYOUT_DIRECTION_RTL) LayoutDirection.Rtl else LayoutDirection.Ltr
    // 语言随 ReaderPreferences 实例固定。避免每次重组为同一条界面文案跨 JNI 构造空参数表。
    private val labels = android.util.LruCache<String, String>(512)
    fun tr(key: String): String {
        if (key.length > 96 || incognito) return copy.text(key, emptyMap())
        return labels.get(key) ?: copy.text(key, emptyMap()).also { labels.put(key, it) }
    }
    fun tr(key: String, params: Map<String,String>) = copy.text(key,params)

    suspend fun confirm() {
        if (!fullOnboarding && !onboarded) {
            save("onboarded", true)
            onboarded = true
        }
        save("adultConfirmed", true)
        confirmed = true
    }
    suspend fun finishOnboarding(categories: Set<String>) {
        setOnboardingCategories(categories)
        save("onboarded", true)
        onboarded = true
    }
    suspend fun setAppLock(value: Boolean) { save("appLock", value); locked = value }
    suspend fun setSecureScreen(value: Boolean) { save("secureScreen", value); secure = value }
    suspend fun setBlurCovers(value: Boolean) { save("blurCovers", value); blurCovers = value }
    suspend fun changeImageConcurrency(value: Int) {
        require(value in 2..12)
        save("imageConcurrency", value)
        imageConcurrency = value
    }
    suspend fun setDataSavingMode(value: String) {
        save("dataSavingMode", JSONObject.quote(value))
        dataSavingMode = value
    }
    suspend fun setOnboardingCategories(value: Set<String>) {
        save("homeCategories", org.json.JSONArray(value.toList()))
        homeCategories = value
    }
    suspend fun resize(points: Float) {
        val value = points.coerceIn(12f,42f)
        save("novelFontSize", value.toDouble())
        fontSize = value
    }
    var backupHours by mutableIntStateOf(data.optInt("autoBackupHours",24))
        private set
    var backupKeep by mutableIntStateOf(data.optInt("autoBackupKeep",3))
        private set
    var backupRevision by mutableIntStateOf(0)
    var backupFailed by mutableStateOf(false)
    suspend fun backupInterval(hours: Int) {
        save("autoBackupHours",hours)
        backupHours=hours
    }
    suspend fun backupRetention(count: Int) {
        save("autoBackupKeep",count)
        backupKeep=count
    }
    private suspend fun save(key: String,value: Any) {
        withContext(Dispatchers.IO) { store.savePreference(key, value.toString()) }
    }
}

internal fun storageMessage(error: StorageException) = when (error) {
    is StorageException.UnsupportedSchema -> "数据库版本不受支持"
    is StorageException.CorruptDatabase -> "数据库损坏，原文件已保留"
    is StorageException.MissingDatabase -> "未找到原书库数据库"
    is StorageException.InvalidJournal, is StorageException.PendingRecovery -> "恢复记录需要处理，原数据已保留"
    is StorageException.UnavailableDownload -> "离线文件不可用，请检查存储位置后重试"
    else -> "加载失败"
}

@Suppress("DEPRECATION")
internal fun Activity.currentSizeModes(): List<android.view.Display.Mode> {
    val screen = if (android.os.Build.VERSION.SDK_INT >= 30) display else windowManager.defaultDisplay
    val current = screen?.mode ?: return emptyList()
    return screen.supportedModes.filter { it.physicalWidth == current.physicalWidth && it.physicalHeight == current.physicalHeight }
}

class MainActivity : ComponentActivity() {
    private fun applyRefreshRate(hz: Int) {
        val modes = currentSizeModes()
        val target = (if (hz <= 0) modes.maxByOrNull { it.refreshRate }
            else modes.minByOrNull { kotlin.math.abs(it.refreshRate - hz) }) ?: return
        val attrs = window.attributes
        if (attrs.preferredDisplayModeId != target.modeId || attrs.preferredRefreshRate != target.refreshRate) {
            attrs.preferredDisplayModeId = target.modeId
            attrs.preferredRefreshRate = target.refreshRate
            window.attributes = attrs
        }
    }
    internal var readerKey: ((Int) -> Boolean)? = null
    override fun onKeyDown(keyCode: Int, event: android.view.KeyEvent?): Boolean {
        if (resumed && !locked && event != null && event.repeatCount == 0 && event.hasNoModifiers()
            && readerKey?.invoke(keyCode) == true) return true
        return super.onKeyDown(keyCode, event)
    }
    internal var readerSystemBars by mutableStateOf(false)
    private var foreground by mutableIntStateOf(0)
    private var activityStarted by mutableStateOf(false)
    private var notificationEntry by mutableIntStateOf(0)
    internal var libraryLink by mutableStateOf(false)
        private set
    internal fun consumeLibraryLink() { libraryLink=false;intent.action=null }
    internal var subscriptionLink by mutableStateOf(false)
        private set
    internal fun consumeSubscriptionLink() { subscriptionLink=false; intent.action=null }
    override fun onNewIntent(intent:android.content.Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        if(intent.action==OPEN_SUBSCRIPTIONS || intent.action==OPEN_LIBRARY_UPDATES) {
            subscriptionLink=intent.action==OPEN_SUBSCRIPTIONS
            libraryLink=intent.action==OPEN_LIBRARY_UPDATES
            notificationEntry++
        }
    }
    private var locked by mutableStateOf(true)
    private var authPending = false
    private var resumed by mutableStateOf(false)
    private var unlockResult: Boolean? = null
    private var awayAt: Long? = null
    internal var preferences: ReaderPreferences? = null
        private set
    private val auth = registerForActivityResult(ActivityResultContracts.StartActivityForResult()) {
        authPending = false
        val authenticated = it.resultCode == Activity.RESULT_OK
        if (preferences == null) unlockResult = authenticated
        locked = !authenticated
        awayAt = null
    }
    private fun promptUnlock(prefs: ReaderPreferences) {
        if (authPending || !resumed) return
        val intent = getSystemService(KeyguardManager::class.java)
            .createConfirmDeviceCredentialIntent(prefs.tr("验证身份以解锁 HentaiPark"), null) ?: return
        authPending = true
        auth.launch(intent)
    }
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        libraryLink=intent.action==OPEN_LIBRARY_UPDATES
        authPending = savedInstanceState?.getBoolean("credentialPending") == true
        subscriptionLink=intent.action==OPEN_SUBSCRIPTIONS
        window.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
        PlayerProfiles.cleanup(applicationContext)
        setContent {
            var attempt by remember { mutableIntStateOf(0) }
            var library by remember { mutableStateOf<Pair<ReaderPreferences, ProgressStore>?>(null) }
            var failure by remember { mutableStateOf<String?>(null) }
            val startupEvents = remember { mutableListOf<String>() }
            LaunchedEffect(attempt) {
                var stage = "storage"
                fun log(outcome: String, code: String? = null) {
                    val entry = JSONObject().put("time", System.currentTimeMillis()).put("event", "startup")
                        .put("stage", stage).put("attempt", attempt + 1).put("outcome", outcome)
                    if (code != null) entry.put("code", code)
                    if (startupEvents.size >= 60) startupEvents.removeAt(0)
                    startupEvents.add(entry.toString())
                }
                log("started")
                var opened: ProgressStore? = null
                failure = null
                try {
                    val settings = withContext(Dispatchers.IO) {
                        opened = openLibrary(this@MainActivity)
                        stage = "preferences"
                        ReaderPreferences(this@MainActivity,opened!!).also {
                            WebViewProxy.apply(it.proxy)
                        }
                    }
                    preferences = settings
                    locked = settings.locked && unlockResult != true
                    unlockResult = null
                    if (settings.protectWindow) window.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
                    else window.clearFlags(WindowManager.LayoutParams.FLAG_SECURE)
                    library = settings to opened!!
                    opened = null
                } catch (cancel: CancellationException) { throw cancel }
                catch (error: StorageException) {
                    val code = when (error) {
                        is StorageException.UnsupportedSchema -> "UNSUPPORTED_SCHEMA"
                        is StorageException.CorruptDatabase -> "CORRUPT_DATABASE"
                        is StorageException.MissingDatabase -> "MISSING_DATABASE"
                        is StorageException.InvalidJournal, is StorageException.PendingRecovery -> "PENDING_RECOVERY"
                        else -> "STORAGE"
                    }
                    log("failed", code)
                    failure = storageMessage(error)
                }
                catch (_: Exception) { log("failed", "INITIALIZATION"); failure = "加载失败" }
                finally { opened?.close() }
            }
            DisposableEffect(library) {
                val owned = library
                onDispose { owned?.first?.copy?.close(); owned?.second?.close() }
            }
            val state = library
            if (state == null) {
                val message = failure
                if (message != null) {
                    val locale = systemLanguage(resources.configuration.locales)
                    val fallback = remember(locale) { CopyCatalog(locale, null) }
                    DisposableEffect(fallback) { onDispose { fallback.close() } }
                    val tr: (String) -> String = { fallback.text(it, emptyMap()) }
                    var copyState by remember(attempt) { mutableStateOf("复制诊断信息") }
                    FailurePanel(message, tr, { attempt++ }) {
                        TextButton(onClick = {
                            try {
                                getSystemService(ClipboardManager::class.java)
                                    .setPrimaryClip(ClipData.newPlainText(tr("复制诊断信息"), startupEvents.joinToString("\n")))
                                copyState = "已复制"
                            } catch (_: SecurityException) { copyState = "复制失败，请重试" }
                        }) { Text(tr(copyState)) }
                    }
                } else Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) { CircularProgressIndicator() }
                return@setContent
            }
            val (prefs, store) = state
            LaunchedEffect(prefs) {
                val notify = try { RuntimeJournal.takeStartupNotice() }
                    catch (e: CancellationException) { throw e }
                    catch (_: Exception) { false }
                if (notify) android.widget.Toast.makeText(this@MainActivity, prefs.tr("已开启 debug 模式"), android.widget.Toast.LENGTH_SHORT).show()
            }
            LaunchedEffect(prefs.refreshRate) { applyRefreshRate(prefs.refreshRate) }
            LaunchedEffect(prefs.protectWindow) {
                if (prefs.protectWindow) window.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
                else window.clearFlags(WindowManager.LayoutParams.FLAG_SECURE)
            }
            val navigation = androidx.compose.runtime.saveable.rememberSaveableStateHolder()
            LaunchedEffect(store,prefs.confirmed,prefs.libraryHours,prefs.subscriptionHours,prefs.subscriptionNotifications,activityStarted,locked,prefs.incognito) {
                if (!prefs.confirmed) return@LaunchedEffect
                val enabled=prefs.libraryHours>0 || prefs.subscriptionHours>0
                scheduleUpdateWork(this@MainActivity,prefs.libraryHours,prefs.subscriptionHours)
                if(prefs.incognito || !activityStarted || locked || !enabled && !prefs.subscriptionNotifications)return@LaunchedEffect
                while(true) {
                    try { checkAutomaticUpdates(this@MainActivity,store) }
                    catch(cancel:CancellationException){throw cancel}
                    catch(_:Exception){ /* 单个目标的错误与退避保存在检查记录。 */ }
                    kotlinx.coroutines.delay(60000)
                }
            }
            LaunchedEffect(store,foreground,prefs.confirmed,locked,prefs.backupHours) {
                if (!prefs.confirmed || locked) return@LaunchedEffect
                try {
                    val created=withContext(Dispatchers.IO) {
                        Request().use { store.automaticBackupIfDue(backupDirectory(this@MainActivity).path,backupTimestamp(),it) }
                    }
                    prefs.backupFailed=false
                    if (created!=null) prefs.backupRevision++
                } catch (cancel: CancellationException) { throw cancel }
                catch (_: Exception) { prefs.backupFailed=true }
            }
            val dark = prefs.mode == 2 || (prefs.mode == 0 && isSystemInDarkTheme())
            val scheme = remember(dark, prefs.accent) { parkColors(dark, prefs.accent) }
            LaunchedEffect(dark, readerSystemBars) {
                val lightBackground = !dark && !readerSystemBars
                val controller = WindowCompat.getInsetsController(window, window.decorView)
                controller.isAppearanceLightStatusBars = lightBackground
                controller.isAppearanceLightNavigationBars = lightBackground
                if (android.os.Build.VERSION.SDK_INT < 35) {
                    val background = if (readerSystemBars) Color.Black else scheme.surface
                    @Suppress("DEPRECATION")
                    window.statusBarColor = background.toArgb()
                    @Suppress("DEPRECATION")
                    window.navigationBarColor = if (android.os.Build.VERSION.SDK_INT >= 26) background.toArgb() else android.graphics.Color.BLACK
                }
            }
            CompositionLocalProvider(LocalLayoutDirection provides prefs.layoutDirection, LocalParkPreferences provides prefs) {
                MaterialTheme(colorScheme = scheme, shapes = parkShapes) {
                    FoldViewport(this@MainActivity) {
                        if (!prefs.confirmed) {
                            var failed by remember { mutableStateOf(false) }
                            var saving by remember { mutableStateOf(false) }
                            val actions = rememberCoroutineScope()
                            OnboardingFrame(prefs,if (prefs.fullOnboarding) 0 else null, "HentaiPark",
                                prefs.tr("这里的内容来自第三方站点，可能包含成人内容。继续前请确认：你已年满 18 周岁（或所在地区的法定成年年龄），并且在你所在的地区浏览此类内容是合法的。"),
                                actions = {
                                    OnboardingSecondary(prefs.tr("退出")) { finish() }
                                    OnboardingPrimary(prefs.tr("我已成年，继续"), !saving) {
                                        saving = true
                                        actions.launch {
                                            try { prefs.confirm() } catch (e: CancellationException) { throw e }
                                            catch (_: Exception) { failed = true } finally { saving = false }
                                        }
                                    }
                                }) {
                                OnboardingPoint(R.drawable.settings_network,prefs.tr("应用本身不存放内容，作品都来自你启用的站点。"))
                                OnboardingPoint(R.drawable.settings_info,prefs.tr("成年确认只保存在本机，后续启动无需重复确认。此声明仅用于本应用，不能替代第三方站点的独立验证；第三方内容及服务适用相应站点条款和当地法律。"))
                                OnboardingPoint(R.drawable.settings_privacy,prefs.tr("书架、历史和账号只保存在这台设备上，可以随时备份或删除。"))
                                if (failed) Text(prefs.tr("保存失败，请重试"), color = MaterialTheme.colorScheme.error)
                            }
                        } else if (locked) {
                            var prompted by androidx.compose.runtime.saveable.rememberSaveable { mutableStateOf(false) }
                            LaunchedEffect(resumed) {
                                if (resumed && !prompted) {
                                    prompted = true
                                    promptUnlock(prefs)
                                }
                            }
                            Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                                Column(horizontalAlignment = Alignment.CenterHorizontally,
                                    verticalArrangement = Arrangement.spacedBy(20.dp)) {
                                    Text(prefs.tr("HentaiPark 已锁定"), style = MaterialTheme.typography.headlineSmall,
                                        fontFamily = androidx.compose.ui.text.font.FontFamily.Serif)
                                    Button(onClick = { promptUnlock(prefs) }) { Text(prefs.tr("解锁")) }
                                }
                            }
                        } else if (!prefs.onboarded) {
                            OnboardingSetup(prefs)
                        } else {
                            navigation.SaveableStateProvider("library") {
                                TranslationPage(store) {
                                    key(notificationEntry) {
                                        CoverMotionHost(resumed && !prefs.blurCovers) {
                                            WorkUndoHost(store, prefs) {
                                                OfflineLibrary(store, prefs) { library=null;attempt++ }
                                            }
                                        }
                                    }
                                }
                            }
                        }
                    }
                }
            }
        }
    }
    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putBoolean("credentialPending", authPending)
    }
    override fun onResume() {
        super.onResume()
        resumed = true
        preferences?.let { applyRefreshRate(it.refreshRate) }
    }
    override fun onPause() {
        resumed = false
        super.onPause()
    }
    override fun onStop() {
        AndroidSources.detach(this)
        activityStarted=false
        if (!authPending) awayAt = SystemClock.elapsedRealtime()
        super.onStop()
    }
    override fun onStart() {
        super.onStart()
        AndroidSources.attach(this)
        activityStarted=true
        foreground++
        val prefs = preferences ?: return
        val away = awayAt ?: return
        if (prefs.locked && !authPending && SystemClock.elapsedRealtime() - away >= prefs.timeout) locked = true
        awayAt = null
    }
}

@Composable
internal fun Failure(key: String, tr: (String) -> String, retry: () -> Unit) = FailurePanel(key, tr, retry) {}

@Composable
private fun FailurePanel(key: String, tr: (String) -> String, retry: () -> Unit, extra: @Composable () -> Unit) {
    Column(Modifier.fillMaxSize().padding(24.dp), verticalArrangement = Arrangement.Center,
        horizontalAlignment = Alignment.CenterHorizontally) {
        Text(tr(key))
        TextButton(onClick = retry) { Text(tr("重试")) }
        extra()
    }
}
