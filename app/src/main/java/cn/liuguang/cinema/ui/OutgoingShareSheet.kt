package cn.liuguang.cinema.ui

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.selection.toggleable
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Share
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import cn.liuguang.cinema.CinemaModel
import cn.liuguang.cinema.MainActivity
import cn.liuguang.cinema.data.*
import cn.liuguang.cinema.platform.*
import kotlinx.coroutines.*

@Composable private fun ShareCheck(label: String, hint: String, checked: Boolean, enabled: Boolean,
                                   change: (Boolean) -> Unit) {
    Row(Modifier.fillMaxWidth().heightIn(min=54.dp).focusRing()
        .toggleable(checked,enabled,Role.Checkbox,onValueChange=change).padding(vertical=6.dp,horizontal=4.dp),
        verticalAlignment=Alignment.CenterVertically,horizontalArrangement=Arrangement.spacedBy(12.dp)) {
        Checkbox(checked,null,enabled=enabled)
        Column(Modifier.weight(1f)) {
            Text(label,style=typography.titleSmall)
            if (hint.isNotEmpty()) Text(hint,style=typography.bodySmall,color=palette.onSurfaceVariant)
        }
    }
}

@Composable internal fun OutgoingShareSheet(model: CinemaModel, draft: ShareDraft, host: MainActivity) {
    val film=draft.film
    val episode=film.lines.getOrNull(draft.line)?.episodes?.getOrNull(draft.index)?.name.orEmpty()
    val link=remember { FilmShare.link(film,draft.line,draft.index) }
    val details=remember { FilmShare.details(film,episode) }
    val picture=remember { CoverArt.candidates(film,false).isNotEmpty() }
    var includeLink by remember { mutableStateOf(link!=null) }
    var includeInfo by remember { mutableStateOf(details.isNotBlank()) }
    var includeArt by remember { mutableStateOf(false) }
    var includeTime by remember { mutableStateOf(false) }
    var notice by remember { mutableStateOf("") }
    var busy by remember { mutableStateOf(false) }
    var attachment by remember { mutableStateOf<ShareExport.Cover?>(null) }
    val scope=rememberCoroutineScope()
    val text=FilmShare.text(details.takeIf { includeInfo },link?.takeIf { includeLink },
        draft.position.takeIf { includeTime })
    fun dismiss() { if (model.outgoingShare === draft) model.outgoingShare=null }
    DisposableEffect(host) {
        host.refreshPip()
        onDispose { host.refreshPip() }
    }
    val save=rememberLauncherForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
        val dest = result.data?.data?.takeIf { result.resultCode == android.app.Activity.RESULT_OK && it.scheme=="content" }
        val file=attachment
        if (dest!=null && file!=null) scope.launch {
            busy=true
            try {
                withContext(Dispatchers.IO) {
                    val resolver=host.contentResolver
                    requireNotNull(resolver.openInputStream(file.uri)).use { input ->
                        requireNotNull(resolver.openOutputStream(dest,"w")).use { output -> input.copyTo(output) }
                    }
                }
                notice="封面已保存"
            } catch (cancel: CancellationException) { throw cancel }
            catch (_: Exception) { notice="未能保存封面，请重选保存位置" }
            finally { busy=false }
        }
    }
    fun send(saveOnly: Boolean) {
        if (busy) return
        busy=true
        notice=""
        scope.launch {
            try {
                val art=if (includeArt) attachment ?: ShareExport.prepare(host.applicationContext,film).also { attachment=it } else null
                ensureActive()
                if (model.outgoingShare !== draft || host.isFinishing || host.isDestroyed) return@launch
                if (saveOnly && art!=null) save.launch(android.content.Intent(android.content.Intent.ACTION_CREATE_DOCUMENT).apply {
                    type = art.type
                    addCategory(android.content.Intent.CATEGORY_OPENABLE)
                    putExtra(android.content.Intent.EXTRA_TITLE,"封面.${art.extension}")
                })
                else ShareExport.open(host,text,art)
            } catch (cancel: CancellationException) { throw cancel }
            catch (ex: UserProblem) { notice=ex.forUser() }
            catch (_: Exception) { notice=if (saveOnly) "无法打开系统文件选择器" else "无法打开系统分享，可复制文字或另存封面" }
            finally { busy=false }
        }
    }
    CinemaSheet("选择分享内容",::dismiss) {
        Column(Modifier.fillMaxWidth().weight(1f,false).verticalScroll(rememberScrollState())) {
            ShareCheck("视频链接",if (link==null) "没有可公开分享的页面或链接" else "",
                includeLink,link!=null && !busy) { includeLink=it }
            ShareCheck("影片详情",if (details.isEmpty()) "暂无可分享的详情" else "",
                includeInfo,details.isNotBlank() && !busy) { includeInfo=it }
            ShareCheck("封面图片",if (picture) "作为图片附件发送" else "当前作品没有封面",includeArt,picture && !busy) { includeArt=it }
            if (draft.position>0) ShareCheck("播放进度",formatTime(draft.position),includeTime,!busy) { includeTime=it }
            HorizontalDivider(Modifier.padding(vertical=8.dp),color=palette.outlineVariant)
            Text("分享预览",style=typography.titleSmall)
            if (includeArt) Artwork(film,false,Modifier.padding(top=8.dp).width(82.dp).height(112.dp))
            if (text.isNotBlank()) Text(text,Modifier.padding(vertical=8.dp).focusRing().focusable(),
                style=typography.bodyMedium,overflow=TextOverflow.Visible)
            if (text.isBlank() && !includeArt) Text("至少选择一项内容",style=typography.bodyMedium,color=palette.onSurfaceVariant)
            if (includeArt && text.isNotBlank()) Text("部分应用只接收图片，可单独复制文字。",style=typography.bodySmall,
                color=palette.onSurfaceVariant)
        }
        if (notice.isNotBlank()) Text(notice,style=typography.bodyMedium,color=palette.primary)
        if (busy) LinearProgressIndicator(Modifier.fillMaxWidth())
        Row(Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),verticalAlignment=Alignment.CenterVertically,
            horizontalArrangement=Arrangement.spacedBy(6.dp)) {
            Action("系统分享",Icons.Outlined.Share,true,!busy && (text.isNotBlank() || includeArt)) { send(false) }
            if (text.isNotBlank()) TextButton({
                notice=runCatching {
                    (host.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager)
                        .setPrimaryClip(ClipData.newPlainText("影片分享",text))
                    "已复制所选文字"
                }.getOrDefault("未能复制文字")
            },Modifier.focusRing(),enabled=!busy) { Text("复制文字") }
            if (includeArt) TextButton({ send(true) },Modifier.focusRing(),enabled=!busy) { Text("另存封面") }
        }
    }
}
