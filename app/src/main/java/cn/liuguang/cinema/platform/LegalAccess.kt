package cn.liuguang.cinema.platform

import android.content.Context
import android.util.AtomicFile
import cn.liuguang.cinema.data.sha256
import java.io.File

internal enum class Reading { Notice, Agreement, Offline, Ready }

internal data class LegalTexts(val notice: String, val agreement: String) {
    val noticeId = notice.sha256()
    val agreementId = agreement.sha256()

    fun stage(record: String): Reading {
        val fields = record.split('|')
        if (fields.size != 3 || fields[0] != noticeId) return Reading.Notice
        if (fields[1] != agreementId) return Reading.Agreement
        return when (fields[2]) {
            "accept" -> Reading.Ready
            "decline" -> Reading.Offline
            else -> Reading.Agreement
        }
    }

    fun decide(record: String, page: Reading, agree: Boolean): String {
        val fields = record.split('|')
        return when (page) {
            Reading.Notice -> {
                require(agree)
                val prior = if (fields.size == 3 && fields[1] == agreementId && fields[0].length == 64 &&
                    fields[0].all { it in '0'..'9' || it in 'a'..'f' || it in 'A'..'F' }) fields[2] else ""
                if (prior == "accept" || prior == "decline") "$noticeId|$agreementId|$prior" else "$noticeId||"
            }
            Reading.Agreement -> {
                check(stage(record) == Reading.Agreement || stage(record) == Reading.Offline)
                "$noticeId|$agreementId|" + if (agree) "accept" else "decline"
            }
            else -> error("No reading decision for this page")
        }
    }

    companion object {
        const val WAIT_MS = 5_000L
        fun seconds(visibleMs: Long) = ((WAIT_MS - visibleMs.coerceIn(0,WAIT_MS) + 999) / 1000).toInt()
    }
}

/** Per-installation decision, separate from imports, account backups and device sync. */
internal object LegalAccess {
    private var bundled: LegalTexts? = null
    private fun file(context: Context) = AtomicFile(File(context.noBackupFilesDir,"legal-decision-v1"))
    private fun record(context: Context) = try {
        file(context).openRead().use { input ->
            if (input.channel.size() > 160L) "" else input.readBytes().decodeToString()
        }
    } catch (_: java.io.IOException) { "" }

    @Synchronized fun documents(context: Context): LegalTexts = bundled ?: run {
        fun text(name: String) = context.assets.open("legal/$name.md").bufferedReader().use {
            it.readText().replace("\r\n","\n").trim().also { content -> check(content.startsWith("# ") && content.contains("## ")) }
        }
        LegalTexts(text("免责声明"),text("用户协议")).also { bundled = it }
    }

    @Synchronized fun stage(context: Context) = documents(context).stage(record(context))

    fun allowed(context: Context) = runCatching { stage(context) == Reading.Ready }.getOrDefault(false)

    @Synchronized fun decide(context: Context, page: Reading, agree: Boolean): Reading {
        val texts = documents(context)
        val updated = texts.decide(record(context),page,agree)
        val target = file(context)
        val stream = target.startWrite()
        try {
            stream.write(updated.toByteArray())
            target.finishWrite(stream)
        } catch (e: Exception) {
            target.failWrite(stream)
            throw e
        }
        check(record(context) == updated)
        return texts.stage(updated)
    }
}
