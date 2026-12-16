package com.hentaipark.hentai_park

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.ui.Alignment
import androidx.compose.ui.draw.clip
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone
import org.json.JSONArray
import org.json.JSONObject
import uniffi.park_ffi.BrowseMethod
import uniffi.park_ffi.CopyCatalog

internal fun JSONArray?.strings()=if(this==null) emptyList() else List(length()){optString(it)}
private fun JSONObject.cloneJson()=JSONObject(toString())
private fun present(value:Any?)=value!=null && value!=JSONObject.NULL && value!="" && !(value is JSONArray && value.length()==0)
private fun permitted(declaration:JSONObject,key:String,choice:String)=
    declaration.opt(key)==true || choice in declaration.optJSONArray(key).strings()

internal fun dependentFilters(options:List<JSONObject>, roots:Set<String>): Set<String> {
    val keys = roots.toMutableSet()
    do {
        val size = keys.size
        for (option in options) {
            if (option.optJSONArray("dependsOn").strings().any { it in keys }) keys += option.getString("key")
        }
    } while (keys.size != size)
    return keys
}

private fun JSONObject.acceptsNumber(value: Double) =
    value.isFinite() && (optDouble("step",1.0)<1 || value%1.0==0.0) &&
        value>=optDouble("min",0.0) && value<=optDouble("max",Double.POSITIVE_INFINITY)

private fun sameChoice(a:Any?,b:Any?):Boolean =
    if (a is Number && b is Number) a.toDouble()==b.toDouble() else a==b

internal fun activeFilterCount(options: List<JSONObject>, selection: JSONObject): Int {
    val values = selection.optJSONObject("options") ?: JSONObject()
    val nonDefault = values.keys().asSequence().count { key ->
        val value = values.opt(key)
        val default = options.find { it.optString("key") == key }?.opt("default")
        (present(value) || present(default)) && !sameChoice(value, default) &&
            !(value is JSONArray && default is JSONArray && value.toString() == default.toString())
    }
    val common = selection.optJSONObject("common")
    val bounds = common?.keys()?.asSequence()?.count { (common.optJSONObject(it)?.length() ?: 0) > 0 } ?: 0
    return nonDefault + bounds + if (selection.has("start") && selection.has("end")) 1 else 0
}

internal suspend fun restoreFilterValues(definitions:List<JSONObject>, saved:JSONObject,
                                         load:suspend (String,JSONObject)->List<JSONObject>): JSONObject {
    val result=JSONObject()
    val resolved=mutableSetOf<String>()
    val pending=definitions.toMutableList()
    while (pending.isNotEmpty()) {
        val index=pending.indexOfFirst { option -> option.optJSONArray("dependsOn").strings().all { it in resolved } }
        if (index<0) break
        val option=pending.removeAt(index)
        val key=option.getString("key")
        resolved+=key
        val parents=option.optJSONArray("dependsOn").strings()
        if (!parents.all { present(result.opt(it)) }) continue
        val fallback=option.opt("default")
        if (present(fallback)) result.put(key,fallback)
        if (!saved.has(key)) continue
        val value=saved.opt(key)
        if (value==JSONObject.NULL) { result.remove(key);continue }
        val choices=if (option.optBoolean("dynamic")) {
            val dependencies=JSONObject().apply { parents.forEach { put(it,result.opt(it)) } }
            try { load(key,dependencies) }
            catch(e:CancellationException) { throw e }
            catch(_:Exception) { option.optJSONArray("values").objects() }
        } else option.optJSONArray("values").objects()
        fun offered(v:Any?)=choices.any { sameChoice(it.opt("value"),v) }
        val valid=when (option.optString("type","select")) {
            "number" -> value.toString().toDoubleOrNull()?.let(option::acceptsNumber)==true
            "switch" -> value is Boolean
            "text","password" -> value is String
            "multi" -> value is JSONArray && (0 until value.length()).all { offered(value.opt(it)) }
            else -> offered(value)
        }
        if(valid) result.put(key,value)
        else if(option.optBoolean("dynamic") && !offered(fallback)) result.remove(key)
    }
    return result
}

internal suspend fun readFilterChoices(context:android.content.Context,reader:ManualSiteReader,prefs:ReaderPreferences,
                                       source:String,feed:String,keyword:String,search:Boolean,key:String,parents:JSONObject):List<JSONObject> {
    val req=JSONObject().put("scope",if(search) "search" else "feed").put("filter",key).put("values",parents)
    if(search) req.put("keyword",keyword) else req.put("feed",feed)
    return JSONArray(reader.read(context,prefs.proxy){s,r->s.browse(source,BrowseMethod.FILTER_OPTIONS,JSONArray().put(req).toString(),r)}).objects()
}

private fun filterDate(day: Long): String =
    SimpleDateFormat("yyyy-MM-dd",Locale.ROOT).apply { timeZone = TimeZone.getTimeZone("UTC") }.format(Date(day))

internal fun JSONObject.workDay(): Long? {
    val value = opt("date")
    val raw = if (value is Number) {
        val timestamp = value.toLong()
        val millis = if (timestamp in -99999999999L..99999999999L) timestamp * 1000 else timestamp
        if (millis !in -8640000000000000L..8640000000000000L) return null
        SimpleDateFormat("yyyy-MM-dd",Locale.ROOT).format(Date(millis))
    } else (value as? String)?.takeIf { it.isNotBlank() } ?: optString("uploaded")
    return runCatching { albumDay(raw.trim()) }.getOrNull()
}

internal fun parseFilterBound(key: String, text: String): Number? =
    if (key == "duration") text.toDoubleOrNull()?.takeIf { it.isFinite() && it >= 0 }
    else text.toLongOrNull()?.takeIf { it in -9007199254740991L..9007199254740991L && (key == "score" || it >= 0) }

private fun JSONObject.orderedBounds(): Boolean =
    optDouble("min", Double.NEGATIVE_INFINITY) <= optDouble("max", Double.POSITIVE_INFINITY)

@Composable
private fun FilterChoiceChip(name: String, checked: Boolean, multi: Boolean, enabled: Boolean, select: () -> Unit) {
    val colors = MaterialTheme.colorScheme
    Box(Modifier.heightIn(min = 48.dp).clip(CircleShape)
        .selectable(checked, enabled, if (multi) Role.Checkbox else Role.RadioButton, onClick = select),
        contentAlignment = Alignment.Center) {
        Surface(shape = CircleShape, color = if (checked) colors.secondaryContainer else colors.surfaceContainerHighest,
            contentColor = if (checked) colors.onSecondaryContainer else colors.onSurface) {
            Text(name, Modifier.padding(horizontal = ParkGap.m, vertical = ParkGap.s),
                style = MaterialTheme.typography.labelLarge,
                fontWeight = if (checked) FontWeight.SemiBold else FontWeight.Normal,
                maxLines = 2, overflow = TextOverflow.Ellipsis)
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun FilterChoiceGroup(
    option: JSONObject, label: String, active: Any?, enabled: Boolean, copy: CopyCatalog, prefs: ReaderPreferences,
    load: suspend () -> List<JSONObject>, put: (Any?) -> Unit,
) {
    val dynamic = option.optBoolean("dynamic")
    val multi = option.optString("type") == "multi"
    var choices by remember { mutableStateOf(option.optJSONArray("values").objects()) }
    var failure by remember { mutableStateOf(false) }
    var loading by remember { mutableStateOf(false) }
    var reload by remember { mutableIntStateOf(0) }
    var expanded by remember { mutableStateOf(false) }
    var search by remember { mutableStateOf("") }
    val current by rememberUpdatedState(active)
    val update by rememberUpdatedState(put)
    LaunchedEffect(enabled, reload) {
        if (!enabled || !dynamic) return@LaunchedEffect
        loading = true
        failure = false
        try {
            val loaded = load()
            choices = loaded
            val value = current
            fun offered(candidate: Any?) = loaded.any { sameChoice(it.opt("value"), candidate) }
            if (value is JSONArray) {
                val kept = JSONArray()
                for (i in 0 until value.length()) if (offered(value.opt(i))) kept.put(value.opt(i))
                if (kept.length() != value.length()) update(kept)
            } else if (present(value) && !offered(value)) update(null)
        } catch (cancel: CancellationException) { throw cancel }
        catch (_: Exception) { failure = true }
        finally { loading = false }
    }
    val longList = choices.size > 10
    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
        Text(label, Modifier.weight(1f), style = MaterialTheme.typography.titleSmall,
            color = if (enabled) LocalContentColor.current else MaterialTheme.colorScheme.onSurfaceVariant)
        if (enabled && longList) TextButton(onClick = { expanded = !expanded; search = "" }) {
            Text(prefs.tr(if (expanded) "收起" else "展开"))
        }
    }
    if (!enabled) return
    if (loading) LinearProgressIndicator(Modifier.fillMaxWidth())
    if (failure) Failure("站点加载失败，请重试", prefs::tr) { reload++ }
    if (expanded && longList) ParkSearchInput(search, { search = it }, prefs.tr("搜索"))
    val labels = remember(choices, copy) {
        choices.map { choice ->
            val name = choice.optString("label", choice.optString("value"))
            choice.get("value") to if (dynamic) name else copy.text(name, emptyMap())
        }
    }
    fun selected(value: Any) = if (active is JSONArray) {
        (0 until active.length()).any { sameChoice(value, active.opt(it)) }
    } else sameChoice(value, active)
    val shown = when {
        search.isNotBlank() -> labels.filter { it.second.contains(search.trim(), true) }
        longList && !expanded -> labels.filterIndexed { index, (value, _) -> index < 8 || selected(value) }
        else -> labels
    }
    if (shown.isEmpty() && !loading && !failure) Text(prefs.tr("暂时没有内容"), style = MaterialTheme.typography.bodySmall)
    FlowRow(horizontalArrangement = Arrangement.spacedBy(ParkGap.s)) {
        for ((value, name) in shown) {
            val checked = selected(value)
            FilterChoiceChip(name, checked, multi, !loading) {
                if (multi) {
                    val old = active as? JSONArray ?: JSONArray()
                    val chosen = JSONArray()
                    for (i in 0 until old.length()) if (!sameChoice(old.opt(i), value)) chosen.put(old.get(i))
                    if (!checked) chosen.put(value)
                    put(chosen)
                } else if (!checked) put(value)
            }
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class, ExperimentalLayoutApi::class)
@Composable
internal fun DiscoveryFilters(source:String,feed:String,keyword:String,options:List<JSONObject>,common:JSONObject,
                              initial:String,copy:CopyCatalog,prefs:ReaderPreferences,close:()->Unit,
                              presetKey:String?=null,searchScope:Boolean=false,apply:(String)->Unit) {
    val context=LocalContext.current
    val siteReader = rememberSiteReader(prefs)
    val prior=remember(initial){JSONObject(initial)}
    val scope=rememberCoroutineScope()
    var rememberChoice by remember(presetKey) { mutableStateOf(presetKey?.let(prefs::filterPreset) != null) }
    var saving by remember { mutableStateOf(false) }
    var failedSave by remember { mutableStateOf(false) }
    var start by remember { mutableStateOf(runCatching { albumDay(prior.optString("start")) }.getOrNull()) }
    var end by remember { mutableStateOf(runCatching { albumDay(prior.optString("end")) }.getOrNull()) }
    var dates by remember { mutableStateOf(false) }
    var values by remember {mutableStateOf(prior.optJSONObject("options") ?: JSONObject())}
    var limits by remember {mutableStateOf(prior.optJSONObject("common") ?: JSONObject())}
    var invalid by remember {mutableStateOf(emptySet<String>())}
    var reset by remember{mutableIntStateOf(0)}
    fun valid(key:String,ok:Boolean){invalid=if(ok)invalid-key else invalid+key}
    fun put(key:String,value:Any?){
        val next=values.cloneJson()
        // Empty is a real "all" choice when the plugin's default is non-empty.
        val fallback = options.firstOrNull { it.optString("key") == key }?.opt("default")
        if (present(value) || (value != null && present(fallback))) next.put(key, value) else next.remove(key)
        for(child in dependentFilters(options,setOf(key)) - key) { next.remove(child);valid(child,true) }
        values=next
    }
    fun bound(key:String,field:String,value:Any?){
        val next=limits.cloneJson()
        if(field=="order" && value!=null)next.keys().forEach{next.optJSONObject(it)?.remove("order")}
        val dimension=next.optJSONObject(key) ?: JSONObject()
        if(value!=null)dimension.put(field,value) else dimension.remove(field)
        next.put(key,dimension)
        for(k in next.keys().asSequence().toList())if(next.getJSONObject(k).length()==0)next.remove(k)
        limits=next
    }
    ModalBottomSheet(
        onDismissRequest = { if (!saving) close() },
        sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true),
        containerColor = MaterialTheme.colorScheme.surfaceContainerLow,
    ) {
        Row(Modifier.fillMaxWidth().padding(horizontal = ParkGap.page), verticalAlignment = Alignment.CenterVertically) {
            Text(prefs.tr("筛选"), Modifier.weight(1f), style = MaterialTheme.typography.titleLarge)
            TextButton(enabled = !saving, onClick = {
                values = JSONObject(); limits = JSONObject(); start = null; end = null; invalid = emptySet(); reset++
            }) { Text(prefs.tr("重置")) }
        }
        HorizontalDivider()
        Column(Modifier.fillMaxWidth().weight(1f, fill = false).verticalScroll(rememberScrollState())
            .padding(horizontal = ParkGap.page, vertical = ParkGap.m), verticalArrangement = Arrangement.spacedBy(ParkGap.m)) {
            key(reset) {
                options.forEach{option->key(option.getString("key")){
                    val k=option.getString("key");val label=copy.text(option.optString("label",k),emptyMap())
                    val parents=option.optJSONArray("dependsOn").strings()
                    val effective={name:String->values.opt(name) ?: options.find{it.optString("key")==name}?.opt("default")}
                    val dependencies=JSONObject()
                    parents.forEach{p->effective(p)?.let{dependencies.put(p,it)}}
                    val enabled=parents.all{present(dependencies.opt(it))}
                    val active=effective(k)
                    when(option.optString("type","select")){
                        "number","text","password"->{
                            var text by remember(dependencies.toString()){mutableStateOf(active?.toString().orEmpty())}
                            val number=option.optString("type")=="number"
                            Text(label, style = MaterialTheme.typography.titleSmall)
                            OutlinedTextField(text,{input->
                                text=input
                                val n=input.toDoubleOrNull()
                                val ok=!number || input.isBlank() || n!=null && option.acceptsNumber(n)
                                valid(k,ok)
                                if(ok)put(k,if(number) input.toLongOrNull() ?: n else input)
                            },singleLine=true,enabled=enabled,isError=k in invalid,modifier=Modifier.fillMaxWidth(),
                                visualTransformation=if(option.optString("type")=="password") androidx.compose.ui.text.input.PasswordVisualTransformation() else androidx.compose.ui.text.input.VisualTransformation.None,
                                keyboardOptions=KeyboardOptions(keyboardType=if(number) KeyboardType.Decimal else KeyboardType.Text))
                        }
                        "switch" -> Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                            Text(label, Modifier.weight(1f))
                            Switch(checked = active == true, onCheckedChange = { put(k, it) }, enabled = enabled)
                        }
                        else -> key(source, feed, keyword, searchScope, dependencies.toString()) {
                            Column(Modifier.fillMaxWidth()) {
                                FilterChoiceGroup(option, label, active, enabled, copy, prefs, load = {
                                    readFilterChoices(context, siteReader, prefs, source, feed, keyword, searchScope, k, dependencies)
                                }) { put(k, it) }
                            }
                        }
                    }
                }}
                val titles=mapOf("pages" to "页数","likes" to "点赞数","duration" to "时长（秒）","score" to "分数","favorites" to "收藏数")
                titles.forEach{(k,title)->common.optJSONObject(k)?.let{spec->
                    Text(prefs.tr(title),style=MaterialTheme.typography.titleMedium)
                    val rules=limits.optJSONObject(k) ?: JSONObject()
                    for(field in listOf("min","max"))if(permitted(spec,"range",field)){
                        var input by remember{mutableStateOf(rules.optString(field))}
                        val key="$k.$field"
                        OutlinedTextField(input,{raw->
                            input=raw
                            val num = parseFilterBound(k, raw)
                            valid(key,raw.isBlank() || num!=null)
                            if(raw.isBlank() || num!=null)bound(k,field,num)
                        },singleLine=true,isError=key in invalid,label={Text(prefs.tr(if(field=="min")"最小值" else "最大值"))},
                            modifier = Modifier.fillMaxWidth(),
                            keyboardOptions=KeyboardOptions(keyboardType=if(k=="duration") KeyboardType.Decimal else KeyboardType.Number))
                    }
                    if (!rules.orderedBounds()) Text(prefs.tr("最小值不能大于最大值"), color = MaterialTheme.colorScheme.error)
                    FlowRow(horizontalArrangement=Arrangement.spacedBy(6.dp)){for(order in listOf("asc","desc"))if(permitted(spec,"sort",order)){
                        val chosen=rules.optString("order")==order
                        FilterChoiceChip(prefs.tr(if (order == "asc") "升序" else "降序"), chosen, false, true) {
                            bound(k, "order", if (chosen) null else order)
                        }
                    }}
                }}
            }
            if (presetKey != null) FlowRow(horizontalArrangement = Arrangement.spacedBy(ParkGap.s)) {
                TextButton(onClick = { dates = true }) {
                    Text(prefs.tr("日期范围"))
                    start?.let { from -> end?.let { to -> Text("  ${filterDate(from)} – ${filterDate(to)}") } }
                }
                if (start != null) TextButton(onClick = { start = null; end = null }) { Text(prefs.tr("清除日期")) }
            }
            if (presetKey != null) Row(verticalAlignment=Alignment.CenterVertically) {
                Checkbox(rememberChoice,{rememberChoice=it},enabled=!saving)
                Text(prefs.tr("记住筛选项"))
            }
            if (failedSave) Text(prefs.tr("保存失败，请重试"))
        }
        HorizontalDivider()
        val ordered = limits.keys().asSequence().all { limits.getJSONObject(it).orderedBounds() }
        Row(Modifier.fillMaxWidth().padding(horizontal = ParkGap.page, vertical = ParkGap.s),
            horizontalArrangement = Arrangement.spacedBy(ParkGap.m)) {
            OutlinedButton(modifier = Modifier.weight(1f), enabled = !saving, onClick = close) { Text(prefs.tr("取消")) }
            Button(modifier = Modifier.weight(1f), enabled = !saving && invalid.isEmpty() && ordered, onClick = {
                val next = JSONObject().put("options", values).put("common", limits)
                start?.let { next.put("start", filterDate(it) + "T00:00:00.000") }
                end?.let { next.put("end", filterDate(it) + "T00:00:00.000") }
                if (presetKey == null) apply(next.toString()) else {
                    saving = true
                    scope.launch {
                        try {
                            val preset = JSONObject(next.toString())
                            preset.put("filters", preset.remove("options"))
                            prefs.rememberFilter(presetKey, preset.takeIf { rememberChoice })
                            apply(next.toString())
                        } catch (e: CancellationException) { throw e }
                        catch (_: Exception) { failedSave = true }
                        finally { saving = false }
                    }
                }
            }) { Text(prefs.tr("应用")) }
        }
    }
    if (dates) {
        val narrow = androidx.compose.ui.platform.LocalConfiguration.current.screenWidthDp /
            androidx.compose.ui.platform.LocalDensity.current.fontScale < 340
        val picker=rememberDateRangePickerState(start,end,yearRange=1900..2100,
            initialDisplayMode=if(narrow) DisplayMode.Input else DisplayMode.Picker)
        DatePickerDialog(onDismissRequest={dates=false},confirmButton={
            TextButton(enabled=picker.selectedEndDateMillis!=null,onClick={
                start=picker.selectedStartDateMillis;end=picker.selectedEndDateMillis;dates=false
            }) { Text(prefs.tr("确定")) }
        },dismissButton={TextButton(onClick={dates=false}) { Text(prefs.tr("取消")) }}) { DateRangePicker(picker) }
    }
}
