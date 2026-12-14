package com.hentaipark.hentai_park

import androidx.compose.foundation.layout.*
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
        present(value) && !sameChoice(value, default) &&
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

@OptIn(ExperimentalMaterial3Api::class)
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
        if(present(value))next.put(key,value) else next.remove(key)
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
    AlertDialog(onDismissRequest={if (!saving) close()},title={Text(prefs.tr("筛选"))},text={
        Column(Modifier.verticalScroll(rememberScrollState()),verticalArrangement=Arrangement.spacedBy(10.dp)){
            if (presetKey != null) {
                TextButton(onClick={dates=true}) {
                    Text(prefs.tr("日期范围"))
                    start?.let { from -> end?.let { to -> Text("  ${filterDate(from)} – ${filterDate(to)}") } }
                }
                if (start != null) TextButton(onClick={start=null;end=null}) { Text(prefs.tr("清除日期")) }
            }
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
                            OutlinedTextField(text,{input->
                                text=input
                                val n=input.toDoubleOrNull()
                                val ok=!number || input.isBlank() || n!=null && option.acceptsNumber(n)
                                valid(k,ok)
                                if(ok)put(k,if(number) input.toLongOrNull() ?: n else input)
                            },singleLine=true,enabled=enabled,isError=k in invalid,label={Text(label)},modifier=Modifier.fillMaxWidth(),
                                visualTransformation=if(option.optString("type")=="password") androidx.compose.ui.text.input.PasswordVisualTransformation() else androidx.compose.ui.text.input.VisualTransformation.None,
                                keyboardOptions=KeyboardOptions(keyboardType=if(number) KeyboardType.Decimal else KeyboardType.Text))
                        }
                        "switch"->Row(Modifier.fillMaxWidth(),horizontalArrangement=Arrangement.SpaceBetween){
                            Text(label);Switch(checked=active==true,onCheckedChange={put(k,it)},enabled=enabled)
                        }
                        else->{
                            var menu by remember{mutableStateOf(false)}
                            var search by remember{mutableStateOf("")}
                            var choices by remember(dependencies.toString()){mutableStateOf(option.optJSONArray("values").objects())}
                            var failure by remember{mutableStateOf(false)}
                            var reload by remember{mutableIntStateOf(0)}
                            LaunchedEffect(menu,enabled,dependencies.toString(),reload){
                                if(!menu || !enabled || !option.optBoolean("dynamic"))return@LaunchedEffect
                                failure=false
                                try {
                                    choices=readFilterChoices(context,siteReader,prefs,source,feed,keyword,searchScope,k,dependencies)
                                    val current=values.opt(k)
                                    if(current is JSONArray) {
                                        val kept=JSONArray()
                                        for(i in 0 until current.length()) if(choices.any {sameChoice(it.opt("value"),current.opt(i))}) kept.put(current.opt(i))
                                        if(kept.length()!=current.length()) put(k,kept)
                                    } else if(current!=null && choices.none { sameChoice(it.opt("value"),current) }) put(k,null)
                                }
                                catch(e:CancellationException){throw e}
                                catch(_:Exception){failure=true}
                            }
                            val multi=option.optString("type")=="multi"
                            val selected=if(active is JSONArray) active.strings() else listOfNotNull(active?.toString())
                            val selectedLabels=choices.filter{it.optString("value") in selected}.map{copy.text(it.optString("label",it.optString("value")),emptyMap())}
                            OutlinedButton(onClick={menu=!menu},enabled=enabled){Text(listOf(label,selectedLabels.joinToString()).filter{it.isNotBlank()}.joinToString(" · "))}
                            if(menu){
                                if(failure)Failure("站点加载失败，请重试",prefs::tr){reload++}
                                if (choices.size > 8) ParkSearchInput(search, { search = it }, prefs.tr("搜索"))
                                for(choice in choices){
                                    val value=choice.get("value")
                                    val name=copy.text(choice.optString("label",value.toString()),emptyMap())
                                    if(search.isNotEmpty() && !name.contains(search,true))continue
                                    val checked=value.toString() in selected
                                    ParkFilterChip(checked,{
                                        if(multi){
                                            val old=active as? JSONArray ?: JSONArray()
                                            val chosen=JSONArray()
                                            for(i in 0 until old.length())if(old.optString(i)!=value.toString())chosen.put(old.get(i))
                                            if(!checked)chosen.put(value)
                                            put(k,chosen)
                                        }else{put(k,value);menu=false}
                                    },{Text(name)})
                                }
                            }
                        }
                    }
                }}
                val titles=mapOf("pages" to "页数","likes" to "点赞数","duration" to "时长","score" to "分数","favorites" to "收藏数")
                titles.forEach{(k,title)->common.optJSONObject(k)?.let{spec->
                    Text(prefs.tr(title),style=MaterialTheme.typography.titleMedium)
                    val rules=limits.optJSONObject(k) ?: JSONObject()
                    for(field in listOf("min","max"))if(permitted(spec,"range",field)){
                        var input by remember{mutableStateOf(rules.optString(field))}
                        val key="$k.$field"
                        OutlinedTextField(input,{raw->
                            input=raw
                            val num=raw.toLongOrNull()
                            valid(key,raw.isBlank() || num!=null && (num>=0 || k=="score"))
                            if(raw.isBlank() || num!=null)bound(k,field,num)
                        },singleLine=true,isError=key in invalid,label={Text(prefs.tr(if(field=="min")"最小值" else "最大值"))},
                            keyboardOptions=KeyboardOptions(keyboardType=KeyboardType.Number))
                    }
                    Row(horizontalArrangement=Arrangement.spacedBy(6.dp)){for(order in listOf("asc","desc"))if(permitted(spec,"sort",order)){
                        val chosen=rules.optString("order")==order
                        ParkFilterChip(chosen,{bound(k,"order",if(chosen)null else order)},{Text(prefs.tr(if(order=="asc")"升序" else "降序"))})
                    }}
                }}
            }
            if (presetKey != null) Row(verticalAlignment=androidx.compose.ui.Alignment.CenterVertically) {
                Checkbox(rememberChoice,{rememberChoice=it},enabled=!saving)
                Text(prefs.tr("记住筛选项"))
            }
            if (failedSave) Text(prefs.tr("保存失败，请重试"))
            TextButton(enabled=!saving,onClick={values=JSONObject();limits=JSONObject();start=null;end=null;invalid=emptySet();reset++}){Text(prefs.tr("重置"))}
        }
    },confirmButton={
        val ordered=limits.keys().asSequence().all{k->val v=limits.getJSONObject(k);v.optLong("min",Long.MIN_VALUE)<=v.optLong("max",Long.MAX_VALUE)}
        TextButton(enabled=!saving && invalid.isEmpty() && ordered,onClick={
            val next=JSONObject().put("options",values).put("common",limits)
            start?.let { next.put("start",filterDate(it)+"T00:00:00.000") }
            end?.let { next.put("end",filterDate(it)+"T00:00:00.000") }
            if (presetKey == null) apply(next.toString()) else {
                saving=true
                scope.launch {
                    try {
                        val preset = JSONObject(next.toString())
                        preset.put("filters", preset.remove("options"))
                        prefs.rememberFilter(presetKey,preset.takeIf { rememberChoice })
                        apply(next.toString())
                    } catch(e:CancellationException){throw e}
                    catch(_:Exception){failedSave=true}
                    finally {saving=false}
                }
            }
        }){Text(prefs.tr("应用"))}
    },dismissButton={TextButton(enabled=!saving,onClick=close){Text(prefs.tr("取消"))}})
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
