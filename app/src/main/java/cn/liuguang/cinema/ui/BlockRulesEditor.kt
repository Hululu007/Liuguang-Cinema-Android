package cn.liuguang.cinema.ui

import android.net.Uri
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.*
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import cn.liuguang.cinema.CinemaModel
import cn.liuguang.cinema.data.*
import cn.liuguang.cinema.player.*
import kotlinx.coroutines.*

@Composable internal fun BlockRulesEditor(model: CinemaModel) {
    val resolver=LocalContext.current.contentResolver
    val focus=androidx.compose.ui.platform.LocalFocusManager.current
    val keyboard=androidx.compose.ui.platform.LocalSoftwareKeyboardController.current
    val scope=rememberCoroutineScope()
    val revision by model.store.revision.collectAsState()
    val stored=remember(revision) { CommentRules.read(model.store) }
    val entries=remember(stored) { stored.entries() }
    var repairing by remember { mutableStateOf(false) }
    if (stored.unreadable) {
        Text("屏蔽规则损坏，已暂停弹幕显示。可清空损坏的规则后重新导入。",color=palette.error)
        Action("重置损坏的规则") { repairing=true }
        if (repairing) Confirm("清空损坏的屏蔽规则？","其他弹幕偏好不受影响。","清空",{repairing=false}) {
            if (CommentRules.read(model.store).unreadable) CommentRules().save(model.store)
            repairing=false
        }
        return
    }
    var field by androidx.compose.runtime.saveable.rememberSaveable { mutableStateOf("") }
    var regex by androidx.compose.runtime.saveable.rememberSaveable { mutableStateOf(false) }
    var message by remember { mutableStateOf("") }
    var merge by remember { mutableStateOf<List<BlockRule>?>(null) }
    var operation by remember { mutableStateOf<Job?>(null) }
    val busy=operation!=null
    fun submit(task: suspend ()->String) {
        if (operation!=null) return
        message=""
        operation=scope.launch(start=CoroutineStart.LAZY) {
            try { message=task() }
            catch (e: CancellationException) { throw e }
            catch (e: Exception) { message=e.forUser() }
            finally { operation=null }
        }
        operation?.start()
    }
    fun apply(new: List<BlockRule>, reset: Boolean=false, removing: Boolean=false) = submit {
        val changed=withContext(Dispatchers.Default) {
            if (removing) CommentRules.from(new) else CommentRules.normalize(new)
        }
        if (CommentRules.read(model.store).entries()!=entries) throw UserProblem("规则已更改，请重新操作")
        changed.save(model.store)
        if (reset) field=""
        "已应用 ${changed.entries().size} 条屏蔽规则"
    }
    val take = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri: Uri? ->
        if (uri!=null) submit {
            val loaded=withContext(Dispatchers.IO) {
                val bytes=resolver.openInputStream(uri)?.use { it.bounded(CommentRules.LIMIT) }
                    ?: throw UserProblem("文件无法读取")
                CommentRules.decode(bytes.toString(Charsets.UTF_8)).entries()
            }
            if (loaded.isEmpty()) throw UserProblem("文件中没有可导入的规则")
            merge=loaded
            ""
        }
    }
    val save = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("application/json")) { uri ->
        if (uri!=null) submit {
            withContext(Dispatchers.IO) {
                val json=CommentRules.normalize(entries).encode()
                resolver.openOutputStream(uri,"wt")?.use { it.write(json.toByteArray()) }
                    ?: throw UserProblem("文件无法写入")
            }
            "已导出 ${entries.size} 条规则"
        }
    }
    Panel { SavedToggle(model,"filter","基础广告屏蔽规则","过滤整条招揽信息，不替换普通句子",true) }
    Text("自定义屏蔽词 · ${entries.size} 条",style=typography.titleMedium)
    Tags(listOf("关键词","正则表达式"),if(regex) 1 else 0) { regex=it==1; message="" }
    Field(if(regex) "RE2 正则 · 每行一条" else "关键词 · 空格、逗号或换行分隔",
        field,lines=2,limit=4096,paste=true) { field=it; message="" }
    FlowRow(horizontalArrangement=Arrangement.spacedBy(7.dp),verticalArrangement=Arrangement.spacedBy(6.dp)) {
        Action("添加",Icons.Outlined.Add,true,field.isNotBlank() && !busy) {
            keyboard?.hide()
            focus.clearFocus()
            val values=if (regex || '\n' in field) field.lines() else field.split(Regex("""[\s,，、]+"""))
            apply(entries+values.filter(String::isNotBlank).map { BlockRule(it,regex) },true)
        }
        Action("导入规则",enabled=!busy) {
            runCatching { take.launch(arrayOf("application/json","text/*","application/octet-stream")) }
                .onFailure { message="系统未提供文件选择器" }
        }
        Action("导出规则",enabled=!busy && entries.isNotEmpty()) {
            runCatching { save.launch("liuguang-danmaku.json") }.onFailure { message="系统未提供保存位置" }
        }
    }
    if (busy) LinearProgressIndicator(Modifier.fillMaxWidth())
    if (message.isNotEmpty()) Text(message,color=palette.secondary,style=typography.bodyMedium)
    Text("可与电脑交换 JSON 文件。最多 64 条，其中正则最多 32 条。",style=typography.bodySmall,color=palette.onSurfaceVariant)
    if (entries.isNotEmpty()) Panel {
        entries.forEachIndexed { i,rule ->
            Row(Modifier.fillMaxWidth().padding(start=12.dp),verticalAlignment=Alignment.CenterVertically,
                horizontalArrangement=Arrangement.spacedBy(8.dp)) {
                Text(if (rule.regex) "正则" else "词",style=typography.labelMedium,color=palette.secondary)
                Text(rule.text,Modifier.weight(1f),style=typography.bodyMedium)
                Tool(Icons.Outlined.DeleteOutline,"删除规则 ${i+1}") { if (!busy) apply(entries.filterIndexed { j,_ -> j!=i },removing=true) }
            }
        }
    }
    merge?.let { incoming ->
        Confirm("合并 ${incoming.size} 条规则？","保留当前规则，自动去重。超限或格式错误时全部保持原样。","合并",{ merge=null }) {
            merge=null
            apply(entries+incoming)
        }
    }
}
