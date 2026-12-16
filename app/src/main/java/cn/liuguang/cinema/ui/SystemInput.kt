package cn.liuguang.cinema.ui

import android.app.Activity
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContract
import androidx.compose.foundation.layout.*
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.ContentPaste
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import com.os.widget.SecurityPasteView

/** Read a document through its provider. Never infer filesystem paths from a returned URI. */
private fun request(types: Array<String>, multiple: Boolean, persist: Boolean): Intent {
    val allowed = types.filter { it.isNotBlank() }.distinct()
    return Intent(Intent.ACTION_OPEN_DOCUMENT).apply {
        addCategory(Intent.CATEGORY_OPENABLE)
        type = allowed.singleOrNull() ?: "*/*"
        if (allowed.size > 1) putExtra(Intent.EXTRA_MIME_TYPES, allowed.toTypedArray())
        putExtra(Intent.EXTRA_ALLOW_MULTIPLE,multiple)
        addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        if (persist) addFlags(Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION)
    }
}

internal fun Uri?.providerItem() = this?.takeIf { it.scheme == "content" && !it.authority.isNullOrEmpty() }

internal fun pickedUris(resultCode: Int, data: Intent?, limit: Int): List<Uri> {
    if (resultCode != Activity.RESULT_OK || data == null || limit < 1) return emptyList()
    val chosen = linkedSetOf<Uri>()
    data.data.providerItem()?.let(chosen::add)
    data.clipData?.let { clip ->
        for (i in 0 until minOf(clip.itemCount,1000)) {
            if (chosen.size >= limit) break
            clip.getItemAt(i).uri.providerItem()?.let(chosen::add)
        }
    }
    return chosen.toList()
}
internal class ReadDocument(private val persist: Boolean = false) : ActivityResultContract<Array<String>, Uri?>() {
    override fun createIntent(context: Context, input: Array<String>) = request(input,false,persist)
    override fun parseResult(resultCode: Int, intent: Intent?) = pickedUris(resultCode,intent,1).firstOrNull()
}
internal class ReadMedia : ActivityResultContract<Array<String>, List<Uri>>() {
    override fun createIntent(context: Context, input: Array<String>) = request(input,true,true)
    override fun parseResult(resultCode: Int, intent: Intent?) = pickedUris(resultCode,intent,1000)
}

/** The callback is only allowed to insert plain text. Never open a clipboard URI, launch an
 * intent or submit the field. A restricted secure paste must not fall through to another read. */
internal fun pasteText(data: ClipData?, limit: Int): String? {
    if (data == null || data.itemCount != 1) return null
    val item = data.getItemAt(0)
    if (item.uri != null || item.intent != null) return null
    val value = item.text?.takeIf { it.length in 1..limit }?.toString()?.trim()
    return value?.takeUnless { it.isEmpty() || '\u0000' in it }
}

@Composable internal fun PasteButton(limit: Int = 4096, paste: (String) -> Unit) {
    val context = LocalContext.current
    val root = LocalView.current
    val owner = LocalLifecycleOwner.current
    val current by rememberUpdatedState(paste)
    val maximum by rememberUpdatedState(limit)
    fun foreground() = root.isAttachedToWindow && root.hasWindowFocus() &&
        owner.lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED)
    fun hint(text: String) = Toast.makeText(context,text,Toast.LENGTH_SHORT).show()
    fun receive(data: ClipData?) {
        if (!foreground()) return
        pasteText(data,maximum)?.let(current) ?: hint("请选择一段不超过 $maximum 字的纯文本")
    }
    val back = palette.surfaceContainerHigh.toArgb()
    val foregroundColor = palette.primary.toArgb()
    val secure = remember(context,owner,root) {
        if (Build.VERSION.SDK_INT < 36) null else runCatching {
            SecurityPasteView(context).takeIf { it.securityWidgetAvailable() }?.apply {
                addCallback(object : SecurityPasteView.PasteCallback {
                    override fun onPaste(clipData: ClipData?) {
                        root.post { if (isAttachedToWindow && isShown) receive(clipData) }
                    }
                    override fun onRestrict(reason: String?) = unavailable()
                    override fun onException(reason: String?, code: Int) = unavailable()
                    private fun unavailable() {
                        root.post {
                            if (isAttachedToWindow && foreground()) hint("粘贴受限，可长按输入框使用系统菜单")
                        }
                    }
                })
            }
        }.getOrNull()
    }
    if (secure != null) {
        AndroidView(factory = { secure },modifier = Modifier.padding(horizontal = 5.dp).size(52.dp,48.dp),
            update = { view -> view.commitMultiple {
                view.setIconTextVisible(true,false)
                view.setIconColor(foregroundColor)
                view.setBgColor(back)
                view.setBorderRadius(18)
                view.contentDescription = "粘贴"
            } })
    } else Tool(Icons.Outlined.ContentPaste,"粘贴") {
        if (foreground()) {
            val data = runCatching { context.getSystemService(ClipboardManager::class.java)?.primaryClip }.getOrNull()
            receive(data)
        }
    }
}
