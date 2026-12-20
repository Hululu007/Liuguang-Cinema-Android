package cn.liuguang.cinema.catalog

import cn.liuguang.cinema.data.*
import java.io.ByteArrayOutputStream
import java.io.DataOutputStream
import java.nio.ByteBuffer
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive

/** One digest covers the entry file and every executable rule it may evaluate. No downloader is
 * available to the module loader. Referenced packages have to be supported by the fixed bridge. */
internal data class ScriptBundle(val entry:String,val rules:String?,val uzHome:String = "",val uzBinding:String = "") {
    companion object {
        const val LIMIT = 1024*1024
        private const val MAGIC = 0x4c475331

        suspend fun prepare(site:Site, local:ByteArray?):ByteArray {
            val source = requireNotNull(site.scriptSource)
            val files = source.addresses.mapIndexed { i,value ->
                val spec = DirectoryPackage.parse(value)
                val bytes = if (i==0 && local!=null) local else Net.repositoryFile(site,spec.address,LIMIT).bytes
                currentCoroutineContext().ensureActive()
                val text = checked(spec,bytes)
                source.uzVideo?.let { UzVideoSource.prepare(it,text) }
                bytes
            }
            if (files.size==1) return files.single()
            val out = ByteArrayOutputStream()
            DataOutputStream(out).use { stream ->
                stream.writeInt(MAGIC)
                files.forEach { stream.writeInt(it.size); stream.write(it) }
            }
            return out.toByteArray()
        }

        private fun checked(spec: DirectoryPackage, bytes: ByteArray): String {
            if (bytes.size !in 8..LIMIT) throw UserProblem("脚本文件为空或超过 1 MB")
            spec.verifyChecksum(bytes)
            val body = try { Charsets.UTF_8.newDecoder().decode(ByteBuffer.wrap(bytes)).toString().removePrefix("\ufeff") }
                catch (_: java.nio.charset.CharacterCodingException) { throw UserProblem("脚本需要 UTF-8 编码") }
            val lead=body.trimStart()
            if (lead.isBlank() || lead.startsWith('<') || '\u0000' in body || lead.startsWith("404 "))
                throw UserProblem("地址没有返回脚本，请核对仓库版本")
            return body
        }

        fun restore(source:ScriptSource, data:ByteArray):ScriptBundle {
            val entry=DirectoryPackage.parse(source.entry)
            source.uzVideo?.let { descriptor ->
                val (code,home,binding) = UzVideoSource.prepare(descriptor,checked(entry,data))
                return ScriptBundle(code,null,home,binding)
            }
            if (source.rules==null) return ScriptBundle(checked(entry,data),null)
            val buffer=ByteBuffer.wrap(data)
            fun invalid():Nothing = throw UserProblem("脚本文件不完整，请重新核对")
            if (buffer.remaining()<12 || buffer.int!=MAGIC) invalid()
            fun next():ByteArray {
                if (buffer.remaining()<4) invalid()
                val n=buffer.int
                if (n !in 8..LIMIT || n>buffer.remaining()) invalid()
                return ByteArray(n).also { buffer.get(it) }
            }
            val base=checked(entry,next())
            val rules=checked(DirectoryPackage.parse(source.rules),next())
            if (buffer.hasRemaining()) invalid()
            return ScriptBundle(base,rules)
        }
    }
}
