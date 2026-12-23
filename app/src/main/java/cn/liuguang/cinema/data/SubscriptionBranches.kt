package cn.liuguang.cinema.data

import kotlinx.coroutines.*

/** Match only explicitly named mirror *lists* within one warehouse. A shared
 * display name across unrelated repositories is never enough to merge them. */
internal object SubscriptionBranches {
    private const val MAX_CHILDREN = 120
    internal const val MAX_CATALOG = 64L * 1024 * 1024

    suspend fun read(roots: List<String>,raw: String?,name: String,originals: Map<String,Repository>,
                     fetch: suspend (String,Boolean,Long) -> WebResult = RepositoryTransport::fetchImport
    ): ImportResult = coroutineScope {
        data class Document(val address: String, val inline: String?, val title: String,
                            val input: Int, val fromPeer: Boolean, val parent: String = "",
                            val mirrors: List<String> = emptyList())
        val pending = ArrayDeque<Document>()
        // A refresh of a synchronized subscription must retain its network boundary.
        val linkedOrigins = originals.values.filter { it.fromPeer }.map { it.origin }.toHashSet()
        roots.forEachIndexed { index,address ->
            pending.add(Document(address,raw,name,index+1,address in linkedOrigins))
        }
        val seen = roots.toMutableSet()
        val unread = mutableListOf<Int>()
        val accepted = mutableListOf<Repository>()
        var failed = 0
        var used = 0L
        // Read one depth at a time so that all sibling manifests can be compared before
        // scheduling any leaves. Decode and release each bounded batch in declaration order.
        var remaining = MAX_CHILDREN - roots.size
        while (pending.isNotEmpty()) {
            ensureActive()
            val branches = mutableListOf<SubscriptionBranches.Branch>()
            var levelSize = pending.size
            while (levelSize > 0) {
                val batch = List(minOf(levelSize,8)) { pending.removeFirst() }
                levelSize -= batch.size
                val results = batch.map { item -> async {
                    val (address, inline, title) = item
                    val old = originals[address]
                    val linked = item.fromPeer || address in linkedOrigins
                    val nested = item.input == 0 || old?.nested == true
                    val publicOnly = linked || nested
                    val importTimeout = if (roots.size > 1 || nested) 12L else 23L
                    val choices = listOf(address) + item.mirrors
                    for ((index,target) in choices.withIndex()) {
                        try {
                            val localFile = !linked && LocalRepositoryStorage.isManagedFile(target)
                            val reply = if (inline == null && !localFile) fetch(target,publicOnly,importTimeout) else null
                            val base = reply?.url ?: target
                            val rawText = when {
                                inline != null -> inline
                                localFile -> RepositoryTransport.content(LocalRepositoryStorage.readBytes(target, RepositoryInput.LIMIT))
                                else -> RepositoryTransport.content(requireNotNull(reply))
                            }
                            val parsedDoc = RepositoryInput.document(rawText, base)
                            val doc = if (localFile) {
                                val packDir = LocalRepositoryStorage.packageDir(target)
                                val cfgFile = runCatching { java.io.File(java.net.URI(target)) }.getOrNull()
                                if (packDir != null && cfgFile != null) LocalRepositoryStorage.normalizeDocument(parsedDoc, cfgFile, packDir)
                                else parsedDoc
                            } else parsedDoc
                            val label = old?.name ?: title.ifBlank { doc.text("name") }
                            val parsed = CatalogCodec.repository(address,label,doc,linked,base)
                            val children = RepositoryInput.children(base,doc)
                            if (!parsed.hasContent && children.isEmpty()) continue
                            val backup = old?.backup?.takeIf { it.isNotEmpty() } ?: if (index > 0) target
                                else item.mirrors.firstOrNull().orEmpty()
                            return@async parsed.copy(backup = backup, automatic = old?.automatic == true,
                                nested = nested, usingBackup = index > 0) to children
                        } catch (ex: CancellationException) { throw ex }
                        catch (ex: Exception) { if (item.input > 0 && roots.size == 1) throw ex }
                    }
                    null
                } }.awaitAll()
                for ((index,result) in results.withIndex()) {
                    val item = batch[index]
                    if (result == null) {
                        if (item.input > 0) unread += item.input
                        failed++
                        continue
                    }
                    val (repo,children) = result
                    used += repo.catalogBytes
                    if (used > MAX_CATALOG) throw UserProblem("仓库内容过多，请分批导入")
                    if (repo.hasContent) accepted.add(repo)
                    if (children.isNotEmpty()) branches += SubscriptionBranches.Branch(
                        item.parent,item.address,item.title,repo.fromPeer,children)
                }
            }
            for (entry in SubscriptionBranches.expand(branches)) {
                if (entry.address in seen) continue
                if (remaining <= 0) { failed++; break }
                seen.add(entry.address)
                --remaining
                pending.add(Document(entry.address,null,entry.title,0,entry.linked,entry.parent,
                    entry.mirrors.asSequence().filter { seen.add(it) }.take(remaining).toList().also { remaining -= it.size }))
            }
        }
        if (accepted.isEmpty()) throw UserProblem("没有可导入的点播或直播站点，请检查仓库")
        ImportResult(accepted,failed,unread)
    }

    data class Branch(val parent: String, val source: String, val name: String, val linked: Boolean,
                      val children: List<Pair<String,String>>)
    data class Entry(val parent: String, val address: String, val title: String, val linked: Boolean,
                     val mirrors: MutableList<String> = mutableListOf())
    private fun key(label: String) = label.trim().take(256).lowercase()
    fun expand(branches: List<Branch>): List<Entry> {
        val groups = branches.map { branch ->
            branch.children.map { (url,label) -> Entry(branch.source,url,label,branch.linked) }
        }
        val unique = groups.map { group ->
            group.groupBy { key(it.title) }.filter { (name,rows) -> name.isNotBlank() && rows.size == 1 }
                .mapValues { it.value.single() }
        }
        val removed = hashSetOf<String>()
        for ((i, mirror) in branches.withIndex()) {
            if (mirror.parent.isBlank() || !SubscriptionManifest.isMirror(mirror.name)) continue
            val j = branches.indices.singleOrNull { index ->
                val primary = branches[index]
                primary.parent == mirror.parent && primary.linked == mirror.linked &&
                    !SubscriptionManifest.isMirror(primary.name) &&
                    unique[index].keys.count { it in unique[i] }.let { n ->
                        n >= 2 && n * 3 >= maxOf(groups[i].size,groups[index].size) * 2
                    }
            } ?: continue
            for ((title, alternate) in unique[i]) {
                val main = unique[j][title] ?: continue
                if (alternate.address == main.address || alternate.address in main.mirrors) continue
                if (main.mirrors.size >= 3 || groups[j].any { it.address == alternate.address }) continue
                main.mirrors.add(alternate.address)
                removed.add(alternate.address)
            }
        }
        return groups.flatten().filterNot { it.address in removed }
    }
}
