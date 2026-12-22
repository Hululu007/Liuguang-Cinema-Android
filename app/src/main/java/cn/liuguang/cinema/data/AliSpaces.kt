package cn.liuguang.cinema.data

import org.json.JSONObject

/** Roles issued together for one login. Only the encrypted account record stores these fields.
 * Account.userId remains the original drive anchor of older local history entries. */
data class AliDriveSet(
    internal val primary: String = "",
    internal val resource: String = "",
    internal val backup: String = "",
    internal val ownerTag: String = ""
) {
    internal fun first() = primary.ifEmpty { resource }.ifEmpty { backup }
    internal fun ids() = listOf(primary,resource,backup).filter(String::isNotEmpty).distinct()
    // A rotated token must re-establish additional spaces. Keep only the
    // historical anchor's role and the proof of its owner across rotations.
    internal fun forRenewal(anchor: String): AliDriveSet = when (anchor) {
        primary -> AliDriveSet(primary=anchor,ownerTag=ownerTag)
        resource -> AliDriveSet(resource=anchor,ownerTag=ownerTag)
        backup -> AliDriveSet(backup=anchor,ownerTag=ownerTag)
        else -> AliSpaces.conflict()
    }
    internal fun json() = JSONObject().put("defaultDriveId",primary).put("resourceDriveId",resource)
        .put("backupDriveId",backup).put("ownerTag",ownerTag)
    override fun toString() = "AliDriveSet"
}

internal class AliFileRef(val driveId: String, val fileId: String) {
    override fun toString() = "AliFileRef"
}

internal object AliSpaces {
    private val id = Regex("[A-Za-z0-9_-]{1,160}")
    private const val ROOT = "ali-root."
    private const val ENTRY = "ali-item."
    internal const val DISCOVERY_TTL_MS = 5 * 60_000L
    internal const val DISCOVERY_FAILURE_TTL_MS = 60_000L
    private class Discovery(val spaces: AliDriveSet?, val expiresAt: Long)
    internal data class CachedDiscovery(val spaces: AliDriveSet?)
    private val discoveryCache = object : LinkedHashMap<String, Discovery>(8, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, Discovery>?) = size > 16
    }

    private fun discoveryKey(account: Account) =
        listOf(account.source,account.userId,account.aliSpaces?.ownerTag.orEmpty()).joinToString("\u0000")

    internal fun cachedDiscovery(account: Account, now: Long = System.nanoTime() / 1_000_000): CachedDiscovery? =
        synchronized(discoveryCache) {
            val key = discoveryKey(account)
            val row = discoveryCache[key] ?: return null
            if (row.expiresAt <= now) {
                discoveryCache.remove(key)
                return null
            }
            CachedDiscovery(row.spaces?.let { combine(account.aliSpaces,it) })
        }

    internal fun rememberDiscovery(account: Account, spaces: AliDriveSet?,
                                   now: Long = System.nanoTime() / 1_000_000) {
        val key = discoveryKey(account)
        val missing = spaces == null || spaces.resource.isEmpty() && spaces.backup.isEmpty()
        synchronized(discoveryCache) {
            if (key !in discoveryCache && discoveryCache.size >= 16)
                discoveryCache.keys.firstOrNull()?.let { discoveryCache.remove(it) }
            discoveryCache[key] = Discovery(spaces,now + if (missing) DISCOVERY_FAILURE_TTL_MS else DISCOVERY_TTL_MS)
        }
    }

    internal fun clearDiscoveryCache() {
        synchronized(discoveryCache) { discoveryCache.clear() }
    }

    internal fun conflict(): Nothing = throw UserProblem("阿里云盘账号或空间信息不一致，请重新打开目录")
    internal fun invalid(): Nothing = throw UserProblem("阿里云盘文件与所选目录不符，请刷新后重新选择")
    internal fun valid(value: String) = id.matches(value)

    internal fun envelope(reply: JSONObject, identity: Boolean = false): List<JSONObject> {
        val data = if (reply.isNull("data")) null else reply.optJSONObject("data") ?: conflict()
        val rows = listOfNotNull(reply,data)
        if (rows.any { row ->
                val accepted = if (identity) DrivePlayerReply.aliIdentity(row) else DrivePlayerReply.successful(row)
                !accepted ||
                listOf("error_code","need_login","need_auth","need_pay").any {
                    row.text(it).lowercase() !in setOf("","0","false")
                }
            })
            throw UserProblem("阿里云盘未授权这次请求，请检查登录状态和账号权限")
        return rows
    }

    private fun join(left: String, right: String): String {
        if (left.isNotEmpty() && right.isNotEmpty() && left != right) conflict()
        return left.ifEmpty { right }
    }

    internal fun value(rows: List<JSONObject>, vararg names: String, identifier: Boolean = true): String {
        var selected = ""
        for (row in rows) for (key in names) {
            if (row.isNull(key)) continue
            val found = when (val raw = row.opt(key)) {
                is String -> raw
                is Int, is Long -> if (identifier) raw.toString() else conflict()
                else -> conflict()
            }
            if (found.isEmpty()) continue
            if (identifier && !valid(found)) conflict()
            selected = join(selected,found)
        }
        return selected
    }

    private fun ownerTag(rows: List<JSONObject>): String {
        var owner = ""
        for (row in rows) for (key in listOf("user_id","userId")) {
            if (row.isNull(key)) continue
            val value = when (val raw = row.opt(key)) {
                is String, is Int, is Long -> raw.toString()
                else -> conflict()
            }
            if (value.length > 256 || value.trim() != value || value.any(Char::isISOControl)) conflict()
            owner = join(owner,value)
        }
        return if (owner.isEmpty()) "" else owner.sha256()
    }

    internal fun declarations(rows: List<JSONObject>) = AliDriveSet(
        value(rows,"default_drive_id","defaultDriveId"),
        value(rows,"resource_drive_id","resourceDriveId"),
        value(rows,"backup_drive_id","backupDriveId"),
        ownerTag(rows)
    )

    internal fun saved(row: JSONObject): AliDriveSet? {
        val record = row.optJSONObject("aliSpaces") ?: return null
        return try {
            val owner = record.text("ownerTag")
            if (owner.isNotEmpty() && !owner.matches(Regex("[a-f0-9]{64}"))) return null
            declarations(listOf(record)).copy(ownerTag=owner).takeIf { row.text("userId") in it.ids() }
        } catch (_: UserProblem) { null }
    }

    internal fun combine(previous: AliDriveSet?, issued: AliDriveSet): AliDriveSet {
        if (previous == null) return issued
        return AliDriveSet(join(previous.primary,issued.primary),join(previous.resource,issued.resource),
            join(previous.backup,issued.backup),join(previous.ownerTag,issued.ownerTag))
    }

    /** Merge only first-party replies for the current token. An account number is never a drive ID. */
    fun verified(account: Account, reply: JSONObject): Account {
        require(account.type == Provider.ALI)
        val rows = envelope(reply,identity=true)
        val issued = declarations(rows)
        val known = account.aliSpaces
        val anchor = account.userId
        if (anchor.isNotEmpty() && anchor !in issued.ids() &&
            (known == null || known.ownerTag.isEmpty() || known.ownerTag != issued.ownerTag)) conflict()
        val roles = combine(known,issued)
        if (roles.first().isEmpty() || anchor.isNotEmpty() && anchor !in roles.ids()) conflict()
        val supplied = rows.firstNotNullOfOrNull { row ->
            row.text("nick_name").ifBlank { row.text("nickName") }
                .ifBlank { row.text("user_name") }.ifBlank { row.text("userName") }.takeIf(String::isNotBlank)
        }.orEmpty()
        val name = if (account.name.isBlank() || account.name == Provider.ALI.label)
            supplied.ifBlank { account.name } else account.name
        return account.copy(userId=anchor.ifEmpty { roles.first() },name=name,aliSpaces=roles)
    }

    // A web grant can name only the backup drive. Ask only the same issuer for
    // its personal roles. Do not persist supplementary responses across grants.
    internal fun needsPersonalDrives(account: Account): Boolean {
        val roles = account.aliSpaces ?: return false
        return account.aliWeb && roles.ownerTag.isNotEmpty() && account.userId in roles.ids() &&
            (roles.resource.isEmpty() || roles.backup.isEmpty())
    }

    internal fun personalDrives(account: Account, reply: JSONObject): Account {
        if (!needsPersonalDrives(account)) return account
        val known = account.aliSpaces ?: conflict()
        val layers = envelope(reply)
        val rows = layers.singleOrNull { !it.isNull("items") }?.optJSONArray("items") ?: conflict()
        // Never choose between duplicate role candidates on an incomplete page.
        if (rows.length() > 100 || value(layers,"next_marker","nextMarker",identifier=false).isNotEmpty()) return account
        var issued = AliDriveSet()
        for (i in 0 until rows.length()) {
            val item = rows.optJSONObject(i) ?: conflict()
            val row = listOf(item)
            if (value(row,"owner_type","ownerType") != "user" ||
                value(row,"owner").sha256() != known.ownerTag ||
                value(row,"drive_type","driveType") != "normal") continue
            val role = value(row,"category",identifier=false)
            if (role != "resource" && role != "backup") continue
            val state = value(row,"status",identifier=false)
            if (state !in setOf("","enabled","normal","active")) continue
            val drive = value(row,"drive_id","driveId").ifEmpty { conflict() }
            issued = combine(issued,if (role == "resource") AliDriveSet(resource=drive) else AliDriveSet(backup=drive))
        }
        if (issued.resource.isNotEmpty() && issued.resource == issued.backup) conflict()
        return account.copy(aliSpaces=combine(known,issued))
    }

    fun ids(account: Account): List<String> {
        if (account.type != Provider.ALI || !valid(account.userId)) conflict()
        val values = account.aliSpaces?.ids() ?: listOf(account.userId)
        if (account.userId !in values || values.any { !valid(it) }) conflict()
        return values
    }

    internal fun label(account: Account, driveId: String) = when (driveId) {
        account.aliSpaces?.resource -> "资源库"
        account.aliSpaces?.backup -> "备份盘"
        else -> "默认盘"
    }

    // This tag only identifies a role on this installation. Always intersect with
    // the current official account's drives again before list, search or playback.
    private fun tag(account: Account, driveId: String) =
        listOf("ali-space",account.id,account.userId,driveId).joinToString("\u0000").sha256()

    fun root(account: Account, driveId: String): String {
        if (driveId !in ids(account)) conflict()
        return ROOT + tag(account,driveId)
    }

    internal fun isRoot(item: RemoteFile) = item.directory && item.id.startsWith(ROOT)

    internal fun entry(account: Account, driveId: String, fileId: String): String {
        val spaces = ids(account)
        if (driveId !in spaces || !valid(fileId) || fileId == "root") invalid()
        return if (spaces.size == 1) fileId else ENTRY + tag(account,driveId) + "." + fileId
    }

    fun file(account: Account, reference: String): AliFileRef {
        val spaces = ids(account)
        if (reference.startsWith(ENTRY)) {
            val parts = reference.removePrefix(ENTRY).split('.',limit=2)
            if (parts.size != 2 || !valid(parts[1]) || parts[1] == "root") invalid()
            return AliFileRef(spaces.singleOrNull { tag(account,it) == parts[0] } ?: invalid(),parts[1])
        }
        // Legacy unqualified records used the saved anchor, never the first result of a search.
        if (!valid(reference) || reference == "root") invalid()
        return AliFileRef(account.userId,reference)
    }

    internal fun folder(account: Account, path: String): AliFileRef {
        if (path.isEmpty() || path == "root") return AliFileRef(ids(account).first { it == account.userId },"root")
        if (!path.startsWith(ROOT)) return file(account,path)
        val drive = ids(account).singleOrNull { root(account,it) == path } ?: invalid()
        return AliFileRef(drive,"root")
    }
}
