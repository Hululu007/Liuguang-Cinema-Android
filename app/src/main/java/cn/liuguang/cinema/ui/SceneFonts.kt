package cn.liuguang.cinema.ui

import android.content.Context
import android.graphics.Typeface
import android.net.Uri
import android.provider.OpenableColumns
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.*
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.*
import cn.liuguang.cinema.CinemaModel
import cn.liuguang.cinema.data.UserProblem
import kotlinx.coroutines.*
import java.io.File
import java.nio.file.Files
import java.nio.file.StandardCopyOption

private const val FILE = "customTypeface"
private const val FONT_LIMIT = 26 * 1024 * 1024
private val roles = linkedMapOf("body" to "正文与控件", "title" to "标题", "poster" to "封面与列表",
    "time" to "时间与数字", "player" to "播放器", "danmaku" to "弹幕", "subtitle" to "字幕与实时转写")

internal class SceneFonts(private val map: Map<String, Typeface> = emptyMap(), builtin: Typeface? = null, mi: FontFamily? = null) {
    fun face(role: String) = map[role] ?: map["body"] ?: Typeface.DEFAULT
    private val families = map.mapValues { if (it.value === builtin && mi != null) mi else FontFamily(it.value) }
    fun family(role: String) = families[role] ?: families["body"] ?: FontFamily.Default
}
internal val LocalFonts = staticCompositionLocalOf { SceneFonts() }

@Composable internal fun rememberSceneFonts(model: CinemaModel): SceneFonts {
    val context = LocalContext.current.applicationContext
    val store = model.store
    val revision by store.revision.collectAsState()
    val selection = remember(revision) { roles.keys.associateWith { store.string("font.$it",if (it == "body") "mi" else "inherit") } }
    val stamp = remember(revision) { store.string("font.stamp") }
    val builtin by produceState<Typeface?>(null,context) {
        value = withContext(Dispatchers.IO) { runCatching { Typeface.createFromAsset(context.assets,"fonts/MiSansVF.ttf") }.getOrNull() }
    }
    val custom by produceState<Typeface?>(null,stamp) {
        value = if (stamp.isBlank()) null else withContext(Dispatchers.IO) {
            runCatching { Typeface.Builder(File(context.filesDir,FILE)).build() }.getOrNull()
        }
    }
    // MiSans VF uses a nonstandard 330 default and tops out at 700. Give Compose
    // real instances for each role instead of asking Android to synthesize bold.
    val mi = remember(builtin) {
        if (builtin == null) null else FontFamily(
            *listOf(400 to 330,500 to 410,600 to 490,700 to 560).map { (css,axis) ->
                Font("fonts/MiSansVF.ttf",context.assets,weight = FontWeight(css),
                    variationSettings = FontVariation.Settings(FontVariation.weight(axis)))
            }.toTypedArray()
        )
    }
    return remember(selection,builtin,custom,mi) {
        val faces = mapOf("mi" to (builtin ?: Typeface.DEFAULT), "system" to Typeface.DEFAULT, "serif" to Typeface.SERIF,
            "mono" to Typeface.MONOSPACE, "file" to (custom ?: Typeface.DEFAULT))
        SceneFonts(selection.mapNotNull { (role, value) -> faces[value]?.let { role to it } }.toMap(),builtin,mi)
    }
}

private suspend fun importFont(context: Context, uri: Uri): String = withContext(Dispatchers.IO) {
    if (uri.scheme != "content") throw UserProblem("请选择本机字体文件")
    val resolver = context.contentResolver
    val name = resolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME),null,null,null)?.use { cursor ->
        if (cursor.moveToFirst()) cursor.getString(0) else null
    }?.filter { !it.isISOControl() }?.take(90).orEmpty()
    val temp = File.createTempFile("new-font",".tmp",context.filesDir)
    try {
        val stream = resolver.openInputStream(uri) ?: throw UserProblem("无法打开该字体")
        stream.use { source ->
            temp.outputStream().use { dest ->
                val bytes = ByteArray(65536)
                var size = 0
                while (true) {
                    ensureActive()
                    val read = source.read(bytes)
                    if (read < 0) break
                    if (read == 0 || size + read > FONT_LIMIT) throw UserProblem("请选择 26 MB 以内的字体")
                    size += read
                    dest.write(bytes,0,read)
                }
            }
        }
        val signature = if (temp.length() < 12) 0 else java.io.DataInputStream(temp.inputStream()).use { it.readInt() }
        if (signature !in setOf(0x00010000,0x4F54544F,0x74746366) ||
            runCatching { Typeface.Builder(temp).build() }.getOrNull() == null) throw UserProblem("请使用有效的 TTF、OTF 或 TTC 字体")
        ensureActive()
        Files.move(temp.toPath(),File(context.filesDir,FILE).toPath(),StandardCopyOption.REPLACE_EXISTING,StandardCopyOption.ATOMIC_MOVE)
        name.ifBlank { "本机字体" }
    } finally { temp.delete() }
}

@Composable internal fun FontChooser(model: CinemaModel) {
    val context = LocalContext.current
    val store = model.store
    val revision by store.revision.collectAsState()
    val face = remember(revision) { store.string("font.name") }
    var editing by rememberSaveable { mutableStateOf(false) }
    var remove by rememberSaveable { mutableStateOf(false) }
    val picker = rememberLauncherForActivityResult(ReadDocument()) { uri ->
        if (uri != null) model.work {
            val title = importFont(context.applicationContext,uri)
            store.put("font.name",title)
            store.put("font.stamp",System.currentTimeMillis())
            store.put("font.body","file")
            model.alert("已应用本机字体")
        }
    }
    Entry("分场景字体","正文、标题、封面、时间、播放器、弹幕和字幕",Icons.Outlined.TextFields) { editing = true }
    if (editing) Form("分场景字体", { editing = false }) {
        val named = listOf("MiSans","系统","衬线","等宽") + if (face.isNotEmpty()) listOf("本机") else emptyList()
        val ids = listOf("mi","system","serif","mono") + if (face.isNotEmpty()) listOf("file") else emptyList()
        Text("流光影院  •  Cinema  01:24:56",style = typography.headlineMedium)
        roles.forEach { (role,label) ->
            val primary = role == "body"
            SavedChoice(model,"font.$role",label,if (primary) named else listOf("随正文") + named,
                if (primary) ids else listOf("inherit") + ids)
        }
        Entry(if (face.isBlank()) "导入本机字体" else "替换本机字体",face.ifBlank { "TTF、OTF 或 TTC，仅在本机使用" },Icons.Outlined.FileOpen) {
            runCatching { picker.launch(arrayOf("*/*")) }.onFailure { model.alert("此设备没有可用的文件选择器") }
        }
        if (face.isNotBlank()) Entry("移除本机字体","相关样式将恢复默认",Icons.Outlined.Delete) { remove = true }
        Action("恢复默认字体",Icons.Outlined.Restore) { roles.keys.forEach { store.put("font.$it",null) } }
    }
    if (remove) Confirm("移除本机字体","将清除应用内的副本，保留原文件。","移除",{ remove = false }) {
        remove = false
        model.work {
            val ok = withContext(Dispatchers.IO) { File(context.filesDir,FILE).let { !it.exists() || it.delete() } }
            if (!ok) throw UserProblem("无法移除字体，请稍后再试")
            roles.keys.forEach { if (store.string("font.$it") == "file") store.put("font.$it",null) }
            store.put("font.name",null)
            store.put("font.stamp",null)
        }
    }
}
