package com.hentaipark.hentai_park

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.*
import org.json.JSONArray
import org.json.JSONObject
import uniffi.park_ffi.reviewTavernProposal

/** 只展示接收方主机，避免将含路径的连接地址或认证信息显示在对话页。 */
@Composable
internal fun TavernRecipientNotice(prefs:ReaderPreferences, conversation:Boolean) {
    val context = LocalContext.current
    val recipient by produceState<Result<String?>?>(null, context) {
        try {
            val base = TavernService.config(context).optString("baseUrl")
            value = Result.success(android.net.Uri.parse(base).host)
        } catch (cancel: CancellationException) {
            throw cancel
        } catch (error: Exception) {
            value = Result.failure(error)
        }
    }
    val message = if (conversation) "生成时，消息、对话历史、角色、人设、记忆和匹配的世界书内容可能发送给 {host}。"
        else "生成时，创作要求和编辑中的内容会发送给 {host}。"
    val host = recipient?.getOrNull() ?: prefs.tr("你配置的 AI 服务")
    Text(prefs.tr(message, mapOf("host" to host)), style=MaterialTheme.typography.bodySmall)
    if (recipient?.isFailure == true) Text(prefs.tr("加载失败"), color=MaterialTheme.colorScheme.error)
}

@Composable
internal fun TavernSettings(prefs:ReaderPreferences,leave:()->Unit) {
    val context=LocalContext.current
    val scope=rememberCoroutineScope()
    var prompt by remember { mutableStateOf("") }
    var temperature by remember { mutableStateOf("") }
    var maxTokens by remember { mutableStateOf("") }
    var contextTokens by remember { mutableStateOf("") }
    var storedKey by remember { mutableStateOf(false) }
    var notice by remember { mutableStateOf("") }
    var base by remember {mutableStateOf("")}
    var model by remember {mutableStateOf("")}
    var key by remember {mutableStateOf("")}
    var clear by remember {mutableStateOf(false)}
    var ready by remember {mutableStateOf(false)}
    var failed by remember {mutableStateOf(false)}
    var busy by remember {mutableStateOf(false)}
    var loadingModels by remember { mutableStateOf(false) }
    var choices by remember { mutableStateOf<List<String>>(emptyList()) }
    var catalogError by remember(base,key,clear) { mutableStateOf("") }
    var retry by remember {mutableIntStateOf(0)}
    LaunchedEffect(retry) {
        try {val config=TavernService.config(context);base=config.optString("baseUrl");model=config.optString("model")
            prompt=config.optString("systemPrompt");temperature=config.optDouble("temperature",0.7).toString()
            maxTokens=config.optInt("maxTokens",4096).toString();contextTokens=config.optInt("contextTokens",65536).toString()
            storedKey=config.optString("secretRef").isNotBlank();clear=false;ready=true;failed=false}
        catch (_:Exception) {failed=true}
    }
    if (choices.isNotEmpty()) AlertDialog(onDismissRequest={choices=emptyList()},title={Text(prefs.tr("选择模型"))},
        text={ androidx.compose.foundation.lazy.LazyColumn { items(choices.size) { i ->
            TextButton(onClick={model=choices[i];choices=emptyList()}) {Text(choices[i])}
        } } },confirmButton={},dismissButton={TextButton(onClick={choices=emptyList()}){Text(prefs.tr("取消"))}})
    BackHandler {leave()}
    Column(Modifier.fillMaxSize().systemBarsPadding().imePadding().verticalScroll(rememberScrollState())
        .padding(horizontal = ParkGap.page).padding(bottom = ParkGap.page),
        verticalArrangement=Arrangement.spacedBy(12.dp)) {
        TavernBar(prefs, prefs.tr("AI 服务设置"), leave)
        Text(prefs.tr("酒馆需要自行配置兼容 OpenAI 的 AI 服务；对话内容会发送到所选服务。"),
            style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
        if(failed && !ready){TextButton(onClick={retry++}){Text(prefs.tr("加载失败"))};return@Column}
        if(!ready){CircularProgressIndicator();return@Column}
        OutlinedTextField(base,{base=it},Modifier.fillMaxWidth(),enabled=!loadingModels && !busy,label={Text(prefs.tr("接口地址"))},singleLine=true)
        OutlinedTextField(model,{model=it},Modifier.fillMaxWidth(),label={Text(prefs.tr("模型名称"))},singleLine=true)
        TextButton(enabled=!busy && !loadingModels && base.isNotBlank(),onClick={
            loadingModels=true;catalogError=""
            scope.launch {
                try {
                    choices=TavernService.models(context,prefs,base,key,clear)
                    if(choices.isEmpty()) catalogError="未找到可用模型"
                } catch(e:CancellationException) { throw e }
                catch(_:Exception) { catalogError="获取模型失败，请检查接口地址和密钥" }
                finally { loadingModels=false }
            }
        }) { Text(prefs.tr("获取模型")) }
        if(catalogError.isNotBlank()) Text(prefs.tr(catalogError))
        OutlinedTextField(key,{key=it},Modifier.fillMaxWidth(),enabled=!loadingModels && !busy,label={Text("API Key")},supportingText={Text(prefs.tr("留空保留已保存的密钥；更换服务地址时需重新填写。"))},
            visualTransformation=PasswordVisualTransformation(),singleLine=true)
        if(storedKey) Row {Checkbox(clear,{clear=it},enabled=!loadingModels && !busy);Text(prefs.tr("清除已保存的密钥"))}
        OutlinedTextField(prompt,{prompt=it},Modifier.fillMaxWidth(),label={Text(prefs.tr("系统 Prompt"))},minLines=2,
            placeholder={Text(prefs.tr("生成的所有内容请使用简体中文回复。"))})
        OutlinedTextField(temperature,{temperature=it},Modifier.fillMaxWidth(),label={Text(prefs.tr("温度"))},singleLine=true)
        OutlinedTextField(maxTokens,{maxTokens=it},Modifier.fillMaxWidth(),label={Text(prefs.tr("最大输出 Token 数"))},singleLine=true)
        OutlinedTextField(contextTokens,{contextTokens=it},Modifier.fillMaxWidth(),label={Text(prefs.tr("上下文 Token 数"))},singleLine=true)
        if(notice.isNotEmpty()) Text(prefs.tr(notice))
        if(failed) Text(prefs.tr("保存失败，请重试"))
        Button(enabled=!busy && !loadingModels,onClick={scope.launch {
            busy=true
            try {
                failed=false;notice=""
                TavernService.save(context,base,model,key,clear,prompt,temperature.trim().toDouble(),maxTokens.trim().toInt(),contextTokens.trim().toInt())
                key="";clear=false;storedKey=TavernService.config(context).optString("secretRef").isNotEmpty();notice="已保存"
            } catch(e:CancellationException) { throw e }
            catch(_:IllegalArgumentException) { notice="模型配置无效" }
            catch (_:Exception) {failed=true} finally {busy=false}
        }}){Text(prefs.tr("保存"))}
    }
}

@Composable
internal fun TavernTextEditor(prefs:ReaderPreferences,initial:String,task:String,requireGeneration:Boolean,
                              apply:(String)->Unit,leave:()->Unit) {
    val context=LocalContext.current
    val scope=rememberCoroutineScope()
    var text by remember { mutableStateOf(initial) }
    var brief by remember { mutableStateOf("") }
    var job by remember { mutableStateOf<Job?>(null) }
    var generated by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf("") }
    BackHandler(onBack=leave)
    Column(Modifier.fillMaxSize().systemBarsPadding().imePadding().verticalScroll(rememberScrollState())
        .padding(horizontal = ParkGap.page).padding(bottom = ParkGap.page),
        verticalArrangement=Arrangement.spacedBy(8.dp)) {
        TavernBar(prefs, prefs.tr("AI 创作"), leave) {
            TextButton(enabled=job==null && (!requireGeneration || generated),onClick={apply(text)}){Text(prefs.tr("应用"))}
        }
        TavernRecipientNotice(prefs, conversation=false)
        OutlinedTextField(text,{text=it},Modifier.fillMaxWidth(),enabled=job==null,label={Text(prefs.tr("内容"))})
        OutlinedTextField(brief,{brief=it},Modifier.fillMaxWidth(),enabled=job==null,label={Text(prefs.tr("描述你想创作的内容"))})
        if (job!=null) TextButton(onClick={job?.cancel()}) { Text(prefs.tr("停止生成")) }
        else Button(onClick={job=scope.launch {
            error=""
            try {
                val cfg=TavernService.config(context)
                if(cfg.optString("baseUrl").isBlank() || cfg.optString("model").isBlank()) {
                    error="请先在酒馆设置中配置 AI 服务";return@launch
                }
                val messages=JSONArray()
                    .put(JSONObject().put("role","system").put("content","Return the requested edited text in the original language. "+task))
                    .put(JSONObject().put("role","user").put("content",text+"\n\n"+brief))
                val answer=StringBuilder()
                TavernService.generate(context,prefs,messages) { answer.append(it) }
                check(answer.isNotBlank())
                text=answer.toString()
                generated=true
            } catch(e:CancellationException){throw e}
            catch(_:Exception){error="生成失败，请检查模型连接后重试"}
            finally { job=null }
        }}) {Text(prefs.tr("生成草稿"))}
        if (error.isNotBlank()) Text(prefs.tr(error))
    }
}

@Composable
internal fun TavernProposal(prefs:ReaderPreferences,kind:String,base:String,apply:(String)->Unit,leave:()->Unit) {
    val context=LocalContext.current
    val scope=rememberCoroutineScope()
    var instructions by remember {mutableStateOf("")}
    var preview by remember {mutableStateOf("")}
    var omitted by remember {mutableStateOf(setOf<String>())}
    var reviewed by remember {mutableStateOf<JSONObject?>(null)}
    var job by remember {mutableStateOf<Job?>(null)}
    var error by remember {mutableStateOf("")}
    fun review(text:String,skip:Set<String>)=JSONObject(reviewTavernProposal(kind,base,text,skip.toList()))
    var structured by remember { mutableStateOf(false) }
    var outlining by remember { mutableStateOf(false) }
    val inputs=remember { mutableStateMapOf<String,String>() }
    val fields=if(kind=="character") listOf("name" to "名称","creator" to "作者","tags" to "标签","description" to "描述",
        "personality" to "性格","scenario" to "场景","system_prompt" to "系统提示词","post_history_instructions" to "后置指令",
        "first_mes" to "开场白","mes_example" to "示例对话","alternate_greetings" to "其他开场白")
        else listOf("name" to "名称","purpose" to "描述","entries" to "世界书词条")
    val brief=if (structured) fields.mapNotNull { (field,label) ->
        inputs[field]?.trim()?.takeIf(String::isNotEmpty)?.let { prefs.tr(label)+"："+it }
    }.joinToString("\n\n") else instructions.trim()
    if (outlining) {
        TavernTextEditor(prefs,brief,"Create an editable world book outline with distinct trigger keywords, titles and scopes.",true,
            {instructions=it;structured=false;outlining=false}) { outlining=false }
        return
    }
    BackHandler {leave()}
    Column(Modifier.fillMaxSize().systemBarsPadding().imePadding().verticalScroll(rememberScrollState())
        .padding(horizontal = ParkGap.page).padding(bottom = ParkGap.page),
        verticalArrangement=Arrangement.spacedBy(10.dp)) {
        TavernBar(prefs, prefs.tr("AI 创作酒馆资源"), leave)
        TavernRecipientNotice(prefs, conversation=false)
        Column {
            Row(Modifier.horizontalScroll(rememberScrollState()).selectableGroup(),
                horizontalArrangement = Arrangement.spacedBy(ParkGap.m)) {
                ParkTab(prefs.tr("自然语言"), !structured, enabled = job == null) { structured = false }
                ParkTab(prefs.tr("结构化输入"), structured, enabled = job == null) { structured = true }
            }
            HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
        }
        if (structured) fields.forEach { (field,label) ->
            OutlinedTextField(inputs[field].orEmpty(),{inputs[field]=it},Modifier.fillMaxWidth(),enabled=job==null,label={Text(prefs.tr(label))})
        } else OutlinedTextField(instructions,{instructions=it},Modifier.fillMaxWidth(),enabled=job==null,label={Text(prefs.tr("描述你想创作的内容"))})
        if(kind=="lorebook") TextButton(enabled=job==null,onClick={outlining=true}) {Text(prefs.tr("生成世界书大纲"))}
        if(job!=null) TextButton(onClick={job?.cancel()}) {Text(prefs.tr("取消"))}
        else Button(enabled=brief.isNotBlank(),onClick={ job=scope.launch {
            error="";preview="";reviewed=null;omitted=emptySet()
            try {
                val messages=JSONArray().put(JSONObject().put("role","system").put("content",
                    "Propose changes to this "+kind+" as JSON. Keep unspecified fields intact. Lore entries have keys and content."))
                    .put(JSONObject().put("role","user").put("content",JSONObject().put("request",brief).put("resource",JSONObject(base)).toString()))
                TavernService.generate(context,prefs,messages){preview+=it}
                reviewed=review(preview,emptySet())
            } catch(e:CancellationException) {throw e}
              catch(_:Exception){error="生成失败，请检查模型连接后重试"}
            finally {job=null}
        }}){Text(prefs.tr("生成草稿"))}
        if(error.isNotEmpty()) Text(prefs.tr(error))
        if(preview.isNotEmpty() && reviewed==null) Text(preview)
        val result=reviewed
        if(result!=null){
            val rows=result.getJSONArray("changes")
            repeat(rows.length()){i->
                val row=rows.getJSONObject(i);val id=row.getString("id")
                val label=mapOf("field:name" to "名称","field:description" to "描述","field:personality" to "性格","field:first_mes" to "开场白")[id]
                ListItem(headlineContent={Text(label?.let(prefs::tr)?:row.getString("label"))},supportingContent={Text(row.optString("value"),maxLines=4)},
                    leadingContent={Checkbox(id !in omitted,{enabled->
                        val skip=if(enabled) omitted-id else omitted+id
                        reviewed=review(preview,skip);omitted=skip
                    })})
            }
            Button(onClick={apply(result.getString("card"))}) {Text(prefs.tr("应用"))}
        }
    }
}
