package cn.liuguang.cinema.data

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import java.time.ZonedDateTime

/** An address is transport, never an alias for an unreviewed component or a new subscription. */
object RepositoryRefresh {
    fun slot(now: ZonedDateTime = ZonedDateTime.now()): Long {
        val hour = when (now.hour) {
            in 6..11 -> 6
            in 12..17 -> 12
            else -> 18
        }
        val date = if (now.hour < 6) now.toLocalDate().minusDays(1) else now.toLocalDate()
        return date.atTime(hour,0).atZone(now.zone).toInstant().toEpochMilli()
    }

    fun configure(repo: Repository, label: String, backup: String, automatic: Boolean): Repository {
        val name = label.trim()
        if (name.isEmpty() || name.length > 80 || name.any(Char::isISOControl)) throw UserProblem("请填写 1 到 80 个字的名称")
        val second = backup.trim()
        if (second.isNotEmpty()) {
            if (!repo.origin.web() || !second.web() || second.length > 4096 || '#' in second)
                throw UserProblem("请填写完整的备用链接")
            if (repo.origin.startsWith("https:",true) && !second.startsWith("https:",true))
                throw UserProblem("主地址为 HTTPS，请使用 HTTPS 备用地址")
            if (second == repo.origin) throw UserProblem("备用地址与主地址相同")
            if (repo.publicOrigin && !Net.isPublicWeb(second)) throw UserProblem("此仓库只能使用公开的备用地址")
        }
        return repo.copy(name = name,backup = second,automatic = automatic && repo.origin.web())
    }

    suspend fun fetch(previous: Repository): Repository {
        if (LocalRepositoryStorage.isManagedFile(previous.origin)) {
            val bytes = LocalRepositoryStorage.readBytes(previous.origin, RepositoryInput.LIMIT)
            val parsedDoc = RepositoryInput.document(RepositoryTransport.content(bytes), previous.origin)
            val packDir = LocalRepositoryStorage.packageDir(previous.origin)
            val cfgFile = runCatching { java.io.File(java.net.URI(previous.origin)) }.getOrNull()
            val doc = if (packDir != null && cfgFile != null)
                LocalRepositoryStorage.normalizeDocument(parsedDoc, cfgFile, packDir) else parsedDoc
            val fresh = CatalogCodec.repository(previous.origin, previous.name, doc, false, previous.origin)
            if (!fresh.hasContent) throw UserProblem("没有有效站点，已保留上次的仓库")
            return fresh.copy(backup = "", automatic = false, usingBackup = false, nested = previous.nested)
        }
        if (!previous.origin.web()) throw UserProblem("本地单文件仓库不支持在线刷新，如需更新请重新导入")
        val targets = listOf(previous.origin,previous.backup).filter { it.isNotEmpty() }.distinct()
        for ((index, target) in targets.withIndex()) {
            currentCoroutineContext().ensureActive()
            try {
                val response = RepositoryTransport.fetch(target,publicOnly = previous.publicOrigin,timeoutSeconds = if (targets.size == 2) 12 else 20)
                val doc = RepositoryInput.document(RepositoryTransport.content(response),response.url)
                val fresh = CatalogCodec.repository(previous.origin,previous.name,doc,previous.fromPeer,response.url)
                if (!fresh.hasContent || (previous.sites.isNotEmpty() || previous.lives.isNotEmpty()) &&
                    fresh.sites.isEmpty() && fresh.lives.isEmpty()) throw UserProblem("没有有效站点，已保留上次的仓库")
                return fresh.copy(backup = previous.backup,automatic = previous.automatic,
                    usingBackup = index > 0,nested = previous.nested)
            } catch (e: CancellationException) { throw e }
            catch (e: Exception) {
                if (index == targets.lastIndex) {
                    if (index == 0) throw e
                    throw UserProblem("两个地址都未能更新，已保留上次的仓库")
                }
            }
        }
        throw UserProblem("缺少仓库地址")
    }

    /** Match only unique declared keys within a repository. Never migrate directory trust. */
    fun replacements(old: Repository, next: Repository): Map<String,String> {
        if (old.origin != next.origin) return emptyMap()
        val before = old.sites.groupBy { it.key }
        val after = next.sites.groupBy { it.key }
        return before.mapNotNull { (key, rows) ->
            val from = rows.singleOrNull() ?: return@mapNotNull null
            val to = after[key]?.singleOrNull() ?: return@mapNotNull null
            if (from.hash != to.hash) from.hash to to.hash else null
        }.toMap()
    }
}
