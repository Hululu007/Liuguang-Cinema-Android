package cn.liuguang.cinema.ui

import android.app.Activity
import android.content.ClipData
import android.content.Context
import android.content.Intent
import android.net.Uri
import androidx.activity.result.contract.ActivityResultContract

/** Read a document through its provider. Never infer filesystem paths from a returned URI. */
private fun request(context: Context, types: Array<String>, multiple: Boolean, persist: Boolean): Intent {
    val allowed = types.filter { it.isNotBlank() }.distinct()
    val document=Intent(Intent.ACTION_OPEN_DOCUMENT).apply {
        addCategory(Intent.CATEGORY_OPENABLE)
        type = allowed.singleOrNull() ?: "*/*"
        if (allowed.size > 1) putExtra(Intent.EXTRA_MIME_TYPES, allowed.toTypedArray())
        putExtra(Intent.EXTRA_ALLOW_MULTIPLE,multiple)
        addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        if (persist) addFlags(Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION)
    }
    // Some television builds ship a file manager without DocumentsUI. A one-time
    // content grant is sufficient for a single import. Never persist it implicitly.
    fun resolves(intent:Intent)=runCatching { intent.resolveActivity(context.packageManager)!=null }.getOrDefault(false)
    if (resolves(document)) return document
    val once=Intent(document).apply {
        action=Intent.ACTION_GET_CONTENT
        flags=Intent.FLAG_GRANT_READ_URI_PERMISSION
    }
    return if (resolves(once)) once else document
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
    override fun createIntent(context: Context, input: Array<String>) = request(context,input,false,persist)
    override fun parseResult(resultCode: Int, intent: Intent?) = pickedUris(resultCode,intent,1).firstOrNull()
}
internal class ReadMedia : ActivityResultContract<Array<String>, List<Uri>>() {
    override fun createIntent(context: Context, input: Array<String>) = request(context,input,true,true)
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
