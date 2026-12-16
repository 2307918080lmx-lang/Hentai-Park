package com.hentaipark.hentai_park

import android.app.Activity
import android.app.KeyguardManager
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.luminance
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch

@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun OnboardingFrame(
    prefs: ReaderPreferences, step: Int?, title: String, message: String, actions: @Composable RowScope.() -> Unit,
    secondary: @Composable () -> Unit = {},
    body: @Composable ColumnScope.() -> Unit,
) {
    Box(Modifier.fillMaxSize().systemBarsPadding(), contentAlignment = Alignment.Center) {
        BoxWithConstraints(Modifier.widthIn(max = 520.dp).fillMaxSize().padding(horizontal = 16.dp)) {
            val scale = LocalDensity.current.fontScale
            val stack = maxWidth < 320.dp * scale
            val short = maxHeight < 200.dp * scale
            val scroll = key(step) { rememberScrollState() }
            Column(if (short) Modifier.fillMaxSize().verticalScroll(scroll) else Modifier.fillMaxSize()) {
                if (step != null) Row(Modifier.padding(top = 16.dp).semantics {
                    contentDescription=prefs.tr("第 {value0} 步，共 {value1} 步",mapOf("value0" to (step+1).toString(),"value1" to "3"))
                }, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    repeat(3) { index ->
                        Spacer(Modifier.size(if (index == step) 28.dp else 12.dp, 4.dp).background(
                            if (index <= step) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.surfaceContainerHighest, CircleShape))
                    }
                }
                key(step) {
                    val content = if (short) Modifier else Modifier.weight(1f).verticalScroll(scroll)
                    Column(content.fillMaxWidth().padding(vertical = 24.dp),
                        verticalArrangement = Arrangement.spacedBy(12.dp)) {
                        Text(title, Modifier.semantics { heading() }, style=MaterialTheme.typography.headlineMedium,
                            fontWeight = FontWeight.SemiBold, fontFamily=FontFamily.Serif)
                        Text(message, style=MaterialTheme.typography.bodyLarge,color = MaterialTheme.colorScheme.onSurfaceVariant)
                        body()
                    }
                }
                if (stack) FlowRow(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(12.dp)) { secondary() }
                Row(Modifier.fillMaxWidth().padding(vertical = 12.dp), horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalAlignment = Alignment.CenterVertically) {
                    if (!stack) secondary()
                    actions()
                }
            }
        }
    }
}

@Composable
internal fun RowScope.OnboardingPrimary(label: String, enabled: Boolean, onClick: () -> Unit) {
    Button(onClick, Modifier.weight(1f).heightIn(min = 48.dp), enabled,
        contentPadding = PaddingValues(horizontal = 16.dp, vertical = 8.dp)) {
        Text(label, fontWeight = FontWeight.SemiBold)
    }
}

@Composable
internal fun OnboardingSecondary(label: String, enabled: Boolean = true, onClick: () -> Unit) {
    ParkTool(label, enabled = enabled, onClick = onClick)
}

@Composable
internal fun OnboardingPoint(icon: Int, text: String) {
    Row(Modifier.fillMaxWidth(),horizontalArrangement=Arrangement.spacedBy(12.dp)) {
        Surface(shape=CircleShape,color=MaterialTheme.colorScheme.secondaryContainer) {
            Icon(painterResource(icon),null,Modifier.size(36.dp).padding(9.dp))
        }
        Text(text,Modifier.weight(1f).padding(top=6.dp),style=MaterialTheme.typography.bodyMedium)
    }
}

@Composable
internal fun PrivacyChoice(title: String, detail: String, checked: Boolean, enabled: Boolean, change: (Boolean) -> Unit) {
    ListItem(headlineContent = { Text(title) }, supportingContent = { Text(detail) },
        colors=ListItemDefaults.colors(containerColor=Color.Transparent),
        trailingContent = { Switch(checked, onCheckedChange = null, enabled = enabled) },
        modifier = Modifier.fillMaxWidth().toggleable(checked, enabled = enabled, role = Role.Switch, onValueChange = change))
}

@Composable
internal fun AppLockChoice(prefs: ReaderPreferences, enabled: Boolean, save: (Boolean) -> Unit) {
    val context = LocalContext.current
    var pending by rememberSaveable { mutableStateOf(false) }
    val launcher = rememberLauncherForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
        pending = false
        if (result.resultCode == Activity.RESULT_OK) save(true)
    }
    PrivacyChoice(prefs.tr("应用锁"), prefs.tr("打开应用时需要指纹 / 面部 / 锁屏密码验证"), prefs.locked, enabled && !pending) { value ->
        if (!value) save(false) else {
            val keyguard = context.getSystemService(KeyguardManager::class.java)
            val intent = if (keyguard.isDeviceSecure) keyguard.createConfirmDeviceCredentialIntent(prefs.tr("应用锁"), null) else null
            if (intent == null) {
                android.widget.Toast.makeText(context, prefs.tr("设备没有设置锁屏或生物识别，无法开启"),
                    android.widget.Toast.LENGTH_LONG).show()
            } else { pending = true; launcher.launch(intent) }
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun OnboardingSetup(prefs: ReaderPreferences) {
    val scope = rememberCoroutineScope()
    val domains = remember(prefs.domainOrder) { uniffi.park_ffi.discoveryDomains(prefs.domainOrder, "all", "all") }
    var interests by rememberSaveable { mutableStateOf(false) }
    var selected by rememberSaveable { mutableStateOf(ArrayList(domains.filter { prefs.homeCategories.isEmpty() || it in prefs.homeCategories })) }
    var saving by remember { mutableStateOf(false) }
    var failed by remember { mutableStateOf(false) }
    fun save(action: suspend () -> Unit) {
        if (saving) return
        saving = true
        failed = false
        scope.launch {
            try { action() } catch (e: CancellationException) { throw e }
            catch (_: Exception) { failed = true } finally { saving = false }
        }
    }
    BackHandler { if (!saving) interests = false }
    OnboardingFrame(prefs,if (interests) 2 else 1, prefs.tr(if (interests) "感兴趣的分类" else "隐私偏好"),
        prefs.tr(if (interests) "发现页会为这些分类放上书架。所有分类仍可在发现页顶部切换。" else "都可以稍后在“我的 → 隐私与安全”中修改。"),
        secondary = {
            if (interests) {
                OnboardingSecondary(prefs.tr("返回"), !saving) { interests = false }
                OnboardingSecondary(prefs.tr("跳过"), !saving) { save { prefs.finishOnboarding(emptySet()) } }
            }
        },
        actions = {
            OnboardingPrimary(prefs.tr(if (interests) "开始使用" else "下一步"), !saving && (!interests || selected.isNotEmpty())) {
                if (interests) save {
                    prefs.finishOnboarding(if (selected.size == domains.size) emptySet() else domains.filter { it in selected }.toSet())
                } else interests = true
            }
        }) {
        if (interests) {
            FlowRow(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(12.dp),
                itemVerticalAlignment = Alignment.CenterVertically) {
                val all = selected.size == domains.size
                ParkTool(prefs.tr(if (all) "取消全选" else "全选"), enabled = !saving) {
                    selected = if (all) arrayListOf() else ArrayList(domains)
                }
                Text(prefs.tr("已选 {count}", mapOf("count" to selected.size.toString())),
                    style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
            InterestChoices(prefs, domains, selected, !saving) { id ->
                selected = ArrayList(if (id in selected) selected - id else selected + id)
            }
        } else {
            val scheme=MaterialTheme.colorScheme
            val card=if(scheme.surface.luminance()<scheme.onSurface.luminance())scheme.surfaceContainer else scheme.surfaceContainerLowest
            Column(Modifier.fillMaxWidth().clip(MaterialTheme.shapes.large).background(card)) {
            PrivacyChoice(prefs.tr("模糊封面"), prefs.tr("在列表与预览中模糊所有封面"), prefs.blurCovers, !saving) {
                save { prefs.setBlurCovers(it) }
            }
            HorizontalDivider(color=scheme.outlineVariant)
            PrivacyChoice(prefs.tr("防截屏与多任务预览"), prefs.tr("最近任务中隐藏内容，并禁止截屏（Android）"), prefs.secure, !saving) {
                save { prefs.setSecureScreen(it) }
            }
            HorizontalDivider(color=scheme.outlineVariant)
            AppLockChoice(prefs, !saving) { save { prefs.setAppLock(it) } }
            }
        }
        if (failed) Text(prefs.tr("保存失败，请重试"), color = MaterialTheme.colorScheme.error)
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun InterestChoices(prefs: ReaderPreferences, domains: List<String>, selected: Collection<String>,
                            enabled: Boolean, toggle: (String) -> Unit) {
    FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        for (id in domains) ParkFilterChip(id in selected, { toggle(id) },
            { Text(prefs.tr(domainNames.getValue(id))) }, enabled = enabled, shape = CircleShape)
    }
}
