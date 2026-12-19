package cn.liuguang.cinema

import cn.liuguang.cinema.catalog.DirectoryHost
import cn.liuguang.cinema.catalog.componentId
import cn.liuguang.cinema.catalog.requiresDirectory
import cn.liuguang.cinema.data.*
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.File
import org.json.JSONArray
import org.json.JSONObject

/**
 * Transfer a freshly imported guest repository and ONE reviewed component to a
 * disconnected test device. No user vault, cookies or sandbox files are copied.
 * The sender and receiver use separate temporary directories. ADB transfers the
 * fixture directly between debug packages and supplies an independent digest.
 */
internal object DirectoryReplay {
    private const val FORMAT = 0x4c474631
    private const val CONFIG_LIMIT = 8 * 1024 * 1024

    suspend fun capture(file: File, scratch: File, source: Catalog, repo: Repository, vault: Vault, position: Int) {
        check(!repo.publicOrigin && repo.backup.isEmpty())
        val site = repo.sites[position]
        check(site.isSpider && !site.script && !site.fromPeer && site.requiresDirectory)
        check(source.ensureLocal(site))
        val digest = vault.string(site.componentId)
        check(digest.matches(Regex("[0-9a-f]{64}")))
        val jar = File(scratch,"directories/$digest")
        val config = repo.json().toString().toByteArray()
        check(config.size in 1..CONFIG_LIMIT && jar.length() in 1L..DirectoryHost.MAX_JAR.toLong())
        check(file.createNewFile())
        try {
            DataOutputStream(file.outputStream().buffered()).use { out ->
                out.writeInt(FORMAT)
                out.writeInt(config.size)
                out.write(config)
                out.writeInt(position)
                out.writeUTF(digest)
                out.writeInt(jar.length().toInt())
                jar.inputStream().use { it.copyTo(out) }
            }
        } catch (failure: Throwable) {
            file.delete()
            throw failure
        }
    }

    suspend fun restore(file: File, sha: String, expectedOrigin: String, source: Catalog, vault: Vault): ImportResult {
        check(sha.matches(Regex("[0-9a-f]{64}")))
        check(file.isFile && file.length() in 1L..(CONFIG_LIMIT+DirectoryHost.MAX_JAR+512).toLong())
        val hash = java.security.MessageDigest.getInstance("SHA-256")
        file.inputStream().use { input ->
            val buffer = ByteArray(64 * 1024)
            while (true) {
                val count = input.read(buffer)
                if (count < 0) break
                hash.update(buffer,0,count)
            }
        }
        check(hash.digest().hex() == sha)
        return DataInputStream(file.inputStream().buffered()).use { input ->
            check(input.readInt() == FORMAT)
            val config = ByteArray(input.readInt().also { check(it in 1..CONFIG_LIMIT) })
            input.readFully(config)
            val row = JSONObject(config.toString(Charsets.UTF_8))
            val declared = Repository.restore(row)
            check(!declared.publicOrigin && declared.origin == expectedOrigin && declared.backup.isEmpty())
            val position = input.readInt()
            val digest = input.readUTF()
            val data = ByteArray(input.readInt().also { check(it in 1..DirectoryHost.MAX_JAR) })
            input.readFully(data)
            check(input.read() == -1 && data.sha256() == digest)
            check(vault.array("repos").length() == 0)
            vault.put("repos",JSONArray().put(row))
            source.load()
            val repo = source.entries.value.single()
            val site = repo.sites[position]
            check(site.isSpider && !site.script && !site.fromPeer && site.requiresDirectory)
            check(source.review(site,data) == digest)
            source.trust(site,digest)
            check(source.authorized(site))
            ImportResult(listOf(repo),0)
        }
    }
}
