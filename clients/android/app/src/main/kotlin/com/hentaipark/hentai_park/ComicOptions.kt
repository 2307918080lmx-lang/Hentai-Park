package com.hentaipark.hentai_park

import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.rotate
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch
import org.json.JSONObject

internal class ComicOptions(data: JSONObject, private val write: suspend (String,Any)->Unit) {
    private val values = mutableStateMapOf<String,Any>()
    init {
        val defaults = mapOf("readerCoverSingle" to true, "readerSplitWide" to false, "readerCrop" to false,
            "tapToPage" to true, "readerTapInvertH" to false, "readerTapInvertV" to false, "volumeKeyPaging" to true,
            "readerShowPageNumber" to true, "keepScreenOn" to true, "readerGrayscale" to false, "readerInvert" to false,
            "readerAnimate" to true)
        defaults.forEach { (k,v) -> values[k]=data.optBoolean(k,v) }
        values["readerTapLayout"]=data.optInt("readerTapLayout").coerceIn(0,5)
        values["readerGap"]=data.optDouble("readerGap",0.0).coerceIn(0.0,32.0).toFloat()
        values["readerWarm"]=data.optDouble("readerWarm",0.0).coerceIn(0.0,0.5).toFloat()
        values["readerDim"]=data.optDouble("readerDim",0.0).coerceIn(0.0,0.8).toFloat()
        values["readerBackground"]=data.optString("readerBackground","black")
        values["readerOrientation"]=data.optString("readerOrientation","auto")
    }
    fun flag(key:String) = values.getValue(key) as Boolean
    fun amount(key:String) = (values.getValue(key) as Number).toFloat()
    fun choice(key:String) = values.getValue(key).toString()
    suspend fun set(key:String,value:Any) {
        require(key in values)
        write(key,if(value is String) JSONObject.quote(value) else value)
        values[key]=value
    }

    fun tapDirection(horizontal:Float, vertical:Float, mode:Int):Int {
        if (!flag("tapToPage")) return 0
        val x=if((mode==2) != flag("readerTapInvertH")) 1f-horizontal else horizontal
        val y=if(flag("readerTapInvertV")) 1f-vertical else vertical
        val a=1f/3f;val b=2f/3f
        val selected=amount("readerTapLayout").toInt()
        return when(if(selected==0) (if(mode==0) 2 else 1) else selected) {
            1 -> when {x<a -> -1; x>b -> 1; else -> 0}
            2 -> when {x in a..b && y in a..b -> 0; y<a || x<a && y<=b -> -1; else -> 1}
            3 -> when {y<a -> 0; x<a -> -1; else -> 1}
            4 -> when {x !in a..b -> 1; y>b -> -1; else -> 0}
            else -> 0
        }
    }
}

internal val comicModes = listOf("上下滚动（条漫）","左右翻页（从左到右）","左右翻页（日漫，从右到左）")

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun ComicSettings(prefs:ReaderPreferences, mode:Int, overridden:Boolean, select:suspend(Int?)->Unit, dismiss:()->Unit) {
    var tab by remember { mutableIntStateOf(0) }
    var failure by remember { mutableStateOf(false) }
    var writing by remember { mutableStateOf(false) }
    val scope=rememberCoroutineScope()
    val settings=prefs.comicOptions
    fun change(action:suspend()->Unit) {
        if(writing)return
        writing=true
        scope.launch {
            try {action();failure=false}
            catch(e:CancellationException){throw e}
            catch(_:Exception){failure=true}
            finally{writing=false}
        }
    }
    @Composable fun flag(key:String,label:String,available:Boolean=true,description:String?=null) {
        val enabled = available && !writing
        val checked = settings.flag(key)
        ListItem(
            modifier = Modifier.toggleable(checked, enabled = enabled, role = androidx.compose.ui.semantics.Role.Switch) { value ->
                change { settings.set(key,value) }
            },
            headlineContent = { Text(prefs.tr(label)) },
            supportingContent = description?.let { text -> { Text(prefs.tr(text)) } },
            trailingContent = { Switch(checked=checked, enabled=enabled, onCheckedChange=null) }
        )
    }
    @Composable fun choices(label:String,options:List<Pair<String,String>>,selected:String,available:Boolean=true,update:suspend(String)->Unit) {
        Text(prefs.tr(label),style=MaterialTheme.typography.titleMedium)
        FlowRow(horizontalArrangement=Arrangement.spacedBy(6.dp)) {
            for((key,text) in options) ParkFilterChip(selected=selected==key,enabled=available && !writing,
                onClick={change{update(key)}},label={Text(prefs.tr(text))})
        }
    }
    @Composable fun slider(key:String,label:String,max:Float,steps:Int) {
        val saved=settings.amount(key)
        var value by remember(saved){mutableFloatStateOf(saved)}
        Text(prefs.tr(label)); Slider(value=value,onValueChange={value=it},valueRange=0f..max,steps=steps,
            enabled=!writing,onValueChangeFinished={change{settings.set(key,value)}})
    }
    ModalBottomSheet(onDismissRequest=dismiss, sheetState=rememberModalBottomSheetState(skipPartiallyExpanded=true)) {
        Column(Modifier.fillMaxWidth().padding(horizontal = ParkGap.page)) {
            Row { ParkBarTitle(prefs.tr("阅读设置")) }
            Row(Modifier.horizontalScroll(rememberScrollState()).selectableGroup(),
                horizontalArrangement = Arrangement.spacedBy(ParkGap.m)) {
                listOf("阅读模式","通用","滤镜").forEachIndexed { i,label ->
                    ParkTab(prefs.tr(label), selected = tab == i) { tab = i }
                }
            }
            HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
        }
        Column(Modifier.fillMaxWidth().verticalScroll(rememberScrollState()).padding(16.dp),verticalArrangement=Arrangement.spacedBy(6.dp)) {
            if(failure) Text(prefs.tr("保存失败，请重试"),color=MaterialTheme.colorScheme.error)
            when(tab){
                0 -> {
                    Column(Modifier.selectableGroup()) {
                        comicModes.forEachIndexed { index, label ->
                            ListItem(
                                headlineContent = { Text(prefs.tr(label)) },
                                leadingContent = { RadioButton(selected = mode == index, onClick = null, enabled = !writing) },
                                trailingContent = {
                                    val icon = if (index == 0) R.drawable.reader_vertical else R.drawable.back_action
                                    Icon(painterResource(icon), null, Modifier.rotate(if (index == 1) 180f else 0f))
                                },
                                modifier = Modifier.selectable(mode == index, enabled = !writing, role = Role.RadioButton) {
                                    change { select(index) }
                                }
                            )
                        }
                    }
                    val defaultMode = prefs.tr(comicModes[prefs.readerMode])
                    Text(
                        if (overridden) prefs.tr("仅对本作生效（默认：{value0}）", mapOf("value0" to defaultMode))
                        else prefs.tr("使用默认阅读模式"),
                        style = MaterialTheme.typography.bodySmall
                    )
                    if (overridden) FlowRow(horizontalArrangement=Arrangement.spacedBy(8.dp)) {
                        if (prefs.readerMode != mode) {
                            OutlinedButton(onClick={change{prefs.readingDirection(mode)}},enabled=!writing){Text(prefs.tr("设为默认"))}
                        }
                        OutlinedButton(onClick={change{select(null)}},enabled=!writing){Text(prefs.tr("跟随默认"))}
                    }
                    if(mode!=0){
                        choices("双页显示",listOf("off" to "关闭","landscape" to "横屏时","always" to "总是"),prefs.readerDual){prefs.dualMode(it)}
                        flag("readerCoverSingle","首页单独显示",prefs.readerDual!="off","双页时让封面独占一屏，使后续页面正确配对")
                        flag("readerSplitWide","拆分宽页",description="单页显示时把跨页大图拆成两屏")
                        flag("readerAnimate","翻页动画")
                    }else slider("readerGap","页间距",32f,7)
                    flag("readerCrop","裁剪白边",description="去掉页面四周的纯色空白")
                }
                1 -> {
                    flag("tapToPage","点击翻页")
                    val enabled=settings.flag("tapToPage")
                    val layouts = listOf("自动（随阅读模式）","左右分区","L 形","Kindle 式","边缘","已关闭")
                    SettingChoice(prefs.tr("点击区域"), settings.amount("readerTapLayout").toInt(),
                        layouts.mapIndexed { index, label -> index to prefs.tr(label) }.toMap(), enabled && !writing) { layout ->
                        change { settings.set("readerTapLayout",layout) }
                    }
                    flag("readerTapInvertH","左右反转点击区域",enabled);flag("readerTapInvertV","上下反转点击区域",enabled)
                    flag("volumeKeyPaging","音量键翻页")
                    choices("背景颜色",listOf("black" to "黑","gray" to "灰","white" to "白"),settings.choice("readerBackground")){settings.set("readerBackground",it)}
                    choices("屏幕方向",listOf("auto" to "跟随系统","portrait" to "竖屏","landscape" to "横屏"),settings.choice("readerOrientation")){settings.set("readerOrientation",it)}
                    flag("readerShowPageNumber","显示页码");flag("keepScreenOn","保持屏幕常亮")
                }
                2 -> {
                    slider("readerDim","调暗",0.8f,15);slider("readerWarm","护眼（暖色）",0.5f,9)
                    flag("readerGrayscale","灰度");flag("readerInvert","反色")
                    TextButton(onClick={change{settings.set("readerDim",0f);settings.set("readerWarm",0f);settings.set("readerGrayscale",false);settings.set("readerInvert",false)}},enabled=!writing){Text(prefs.tr("重置滤镜"))}
                }
            }
        }
    }
}
