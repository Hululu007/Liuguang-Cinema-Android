package cn.liuguang.cinema.catalog

import cn.liuguang.cinema.data.SiteAccounts
import cn.liuguang.cinema.data.UserProblem
import cn.liuguang.cinema.data.Vault
import cn.liuguang.cinema.data.hasSiteMarker
import cn.liuguang.cinema.data.linkSensitiveValues
import cn.liuguang.cinema.data.sha256
import java.util.Collections
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import org.json.JSONArray
import org.json.JSONObject

/** SharedPreferences supports a fixed set of value types, but the option names
 * and meanings belong to the imported component. Never ask the component to
 * enumerate its preferences: that could project an active account bridge. */
internal object DirectoryOptions {
    const val LIMIT = 64 * 1024
    private val sensitive = Regex(
        "cookie|password|passwd|passphrase|token|secret|credential|api[._-]?key|authorization|session|bduss|sessdata|" +
            "__pus|__puus|lg_site|private[._-]?key|账号|密码|密钥|令牌|凭证|验证码|登录|登陆",RegexOption.IGNORE_CASE)
    private val privateText = Regex("""(?i)(?:https?://[^/\s]*@|(?:^|[?;&\s])(?:sid|auth|pwd|sign|signature|key)\s*=|bearer\s+)""")
    private val privateField = Regex("""(?i)(?:^|[._-])(?:auth|sid|pwd|pin|otp|pass|passcode|apisecret|jwt|ticket|refresh)(?:$|[._-])""")
    private val opaque = Regex("""[a-zA-Z0-9_+./=-]{32,}""")

    private fun validName(value: String) = value.length in 1..256 && value.none(Char::isISOControl) &&
        !sensitive.containsMatchIn(value) && !privateField.containsMatchIn(value) &&
        !privateText.containsMatchIn(value) && !value.hasSiteMarker()
    private fun validKey(namespace: String,key: String) =
        validName(key) && SiteAccounts.preferenceKey(namespace,key) == null
    private fun text(value: String) = value.length <= 2048 && value.none(Char::isISOControl) &&
        !sensitive.containsMatchIn(value) && !privateText.containsMatchIn(value) &&
        !value.hasSiteMarker() && !opaque.matches(value)

    @JvmStatic fun accepts(namespace: String, key: String, value: Any?): Boolean {
        if (!validName(namespace) || !validKey(namespace, key)) return false
        return value == null || encode(value) != null
    }

    private fun encode(value: Any?): JSONArray? {
        val row = JSONArray()
        return when (value) {
            is Boolean -> row.put("b").put(value)
            is Int -> row.put("i").put(value)
            is Long -> row.put("l").put(value.toString())
            is Float -> if (value.isFinite()) row.put("f").put(value.toString()) else null
            is String -> if (text(value)) row.put("s").put(value) else null
            is Set<*> -> if (value.size <= 128 && value.all { it is String && text(it) })
                row.put("a").put(JSONArray(value)) else null
            else -> null
        }
    }

    internal fun decode(row: JSONArray): Any {
        require(row.length() == 2)
        val value = row.get(1)
        return when (row.getString(0)) {
            "b" -> value as Boolean
            "i" -> value as Int
            "l" -> (value as String).toLong()
            "f" -> (value as String).toFloat().also { require(it.isFinite()) }
            "s" -> (value as String).also { require(text(it)) }
            "a" -> {
                val list = value as JSONArray
                require(list.length() <= 128)
                Collections.unmodifiableSet((0 until list.length()).mapTo(linkedSetOf()) {
                    (list.get(it) as String).also { part -> require(text(part)) }
                })
            }
            else -> throw IllegalArgumentException()
        }
    }

    /** One explicit gesture can touch several preference files. Keep deltas,
     * so two overlapping dialogs cannot overwrite each other's untouched keys. */
    class Edits {
        private val delta = JSONObject()
        /** Editors often replay a whole settings form. Ignore unchanged writes
         * from a stale worker. Explicit removals must still reach storage, and
         * clear()+put() intentionally reinstates even same-valued fields. */
        fun record(namespace: String, clear: Boolean, pending: Map<String,Any?>, changed: Set<String>) {
            val effective = if (clear) pending else pending.filter { (key,value) -> value == null || key in changed }
            if (clear || effective.isNotEmpty()) record(namespace,clear,effective)
        }

        @Synchronized fun record(namespace: String,clear: Boolean, pending: Map<String,Any?>) {
            if (!validName(namespace)) return
            val previous = delta.optJSONArray(namespace)
            val values = if (clear) JSONObject() else previous?.getJSONObject(1) ?: JSONObject()
            for ((key,value) in pending) {
                if (!validKey(namespace,key)) continue
                // Only an explicit remove/clear deletes a persisted setting.
                // A non-persistable replacement must not masquerade as remove().
                if (value == null) values.put(key,JSONObject.NULL)
                else encode(value)?.let { values.put(key,it) } ?: values.remove(key)
            }
            if (clear || values.length() > 0) delta.put(namespace,JSONArray()
                .put(clear || previous?.optBoolean(0) == true).put(values))
        }

        @Synchronized fun changes(): String? = if (delta.length() == 0) null else delta.toString()
            .also { require(it.length <= LIMIT) }
    }

    @JvmStatic fun restore(raw: String): Map<String, Map<String,Any>> {
        require(raw.length <= LIMIT)
        val settings = JSONObject(raw)
        require(settings.length() <= 32)
        return settings.keys().asSequence().associateWith { namespace ->
            require(validName(namespace))
            val fields = settings.getJSONObject(namespace)
            require(fields.length() <= 256)
            fields.keys().asSequence().associateWith { key ->
                require(validKey(namespace,key))
                decode(fields.getJSONArray(key))
            }
        }
    }

    internal fun containsSecret(value: Any, secrets: Set<String>): Boolean = when (value) {
        is String -> value.hasSiteMarker() || secrets.any { it.isNotEmpty() && value.contains(it) }
        is Set<*> -> value.any { it is String && containsSecret(it,secrets) }
        else -> false
    }

    fun safeScriptState(data: JSONObject,secrets: Set<String>): Boolean =
        data.keys().asSequence().all { key ->
            val value = data.opt(key)
            value is String && !containsSecret(key,secrets) && !containsSecret(value,secrets)
        }

    /** Old local keys encode [namespace, key] and were not digest-scoped.
     * Recover only ordinary preference strings, never a login or arbitrary blob. */
    fun legacyScriptState(previous: JSONObject,secrets: Set<String>): JSONObject {
        val result = JSONObject()
        for (name in previous.keys()) {
            if (name.length !in 5..1024) continue
            val parts = runCatching { JSONArray(name) }.getOrNull() ?: continue
            if (parts.length() != 2) continue
            val namespace = parts.opt(0) as? String ?: continue
            val key = parts.opt(1) as? String ?: continue
            val value = previous.opt(name) as? String ?: continue
            if (!validName(namespace) || !validKey(namespace,key) || !text(value)) continue
            if (containsSecret(namespace,secrets) || containsSecret(key,secrets) || containsSecret(value,secrets)) continue
            result.put(name,value)
        }
        return result
    }

    fun merge(raw: String, edits: String, secrets: Set<String> = emptySet()): String {
        require(raw.length <= LIMIT && edits.length <= LIMIT)
        val result = JSONObject(raw)
        val delta = JSONObject(edits)
        require(delta.length() <= 32)
        for (namespace in delta.keys()) {
            require(validName(namespace))
            if (containsSecret(namespace,secrets)) continue
            val row = delta.getJSONArray(namespace)
            require(row.length() == 2 && row.get(0) is Boolean)
            val fields = if (row.getBoolean(0)) JSONObject() else result.optJSONObject(namespace) ?: JSONObject()
            val changes = row.getJSONObject(1)
            for (key in changes.keys()) {
                require(validKey(namespace,key))
                if (containsSecret(key,secrets)) continue
                if (changes.isNull(key)) fields.remove(key)
                else {
                    val value = decode(changes.getJSONArray(key))
                    if (!containsSecret(value,secrets)) fields.put(key,checkNotNull(encode(value)))
                }
            }
            require(fields.length() <= 256)
            if (fields.length() == 0) result.remove(namespace) else result.put(namespace,fields)
        }
        require(result.length() <= 32)
        return result.toString().also { require(it.length <= LIMIT) }
    }
}

/** Only technical option names and primitive values with an identifiable
 * meaning may leave an account scope. Unknown vocabulary stays in that scope.
 * A new combination of e.g. transport, prefetch and size needs no site rule. */
internal object SharedDirectoryOption {
    private fun words(value: String) = value.trim().split(Regex("\\s+")).toSet()
    private val providers = words("""
        quark uc baidu bd ali alipan aliyun aliyundrive bilibili bili webdav dav alist http https ftp
        drive pan cloud media video audio vod live player play network net file stream host provider playback
        夸克 百度 阿里 阿里云 盘 云盘 网盘 本地 网络 视频 音频 播放 播放器 直播 点播 媒体
    """)
    private val containers = words("""
        default defaults global common public general shared local custom config configuration app application
        option options setting settings pref prefs preferences sp sdk spider storage performance extra advanced
        默认 常规 公共 通用 全局 应用 自定义 设置 配置 高级 参数 性能 组件 扩展
    """)
    private val properties = words("""
        thread threads worker workers parallel parallelism concurrency concurrent connection connections request requests
        prefetch preload prebuffer preread read ahead readahead buffer buffering cache caching memory disk block chunk segment
        range window speed acceleration accelerate accelerator speedup fast download downloads stream proxy relay compress
        parse parser resolver resolution quality bitrate codec format decoder engine transport protocol
        sort order priority prefer preferred source sources route line channel layout theme style mode strategy
        policy retry timeout delay interval retention ttl auto scale enabled enable disabled disable switch
        线程 并发 并行 连接 多线程 预读 预加载 预取 缓冲 缓存 分片 分块 分段 区间 加速 速度
        下载 代理 中转 压缩 解析 解析器 清晰度 分辨率 画质 码率 编码 格式 解码 内核 传输 协议
        排序 顺序 优先级 优先 来源 片源 源 线路 通道 布局 主题 样式 模式 策略 重试 超时 延迟
        间隔 自动 倍速 倍率 倍数 启用 开启 禁用 开关
    """)
    private val modifiers = words("""
        max min maximum minimum limit count number num size length total capacity level type multiplier ratio
        multi single use using is allow support active on off default custom smart extra value index flag
        byte bytes kb kib mb mib gb gib ms sec seconds second video audio high low normal
        最大 最小 上限 数 数量 大小 长度 容量 级别 类型 倍 多 单 使用 是否 允许 支持 默认 智能
        字节 兆 秒 毫秒 高 低 普通
    """)
    private val choices = words("""
        auto default smart adaptive standard normal low high best fast direct local original official
        builtin native system hardware software enabled disabled on off true false yes no none manual
        hls dash mp4 flv ts h264 h265 av1 aac sdr hdr sd hd fhd uhd 480p 720p 1080p 2k 4k 8k
        asc desc ascending descending first last list grid card compact dark light
        默认 自动 智能 自适应 标准 普通 低 高 最佳 高速 极速 直连 本地 原站 原始 原画 官方
        内置 系统 硬件 软件 硬解 软解 开启 关闭 开 关 是 否 无 手动 标清 高清 超清 蓝光
        升序 降序 正序 倒序 逆序 顺序 优先 列表 网格 卡片 紧凑 深色 浅色
    """)
    private val ordering = words("sort order priority prefer preferred source sources route line 排序 顺序 优先级 优先 来源 片源 源 线路")
    private val sizing = words("cache buffer prefetch preload block chunk size bytes capacity 缓存 缓冲 预读 预加载 分片 分块 大小 字节 容量")
    private val duration = words("timeout delay interval ms 超时 延迟 间隔 毫秒")
    private val vocabulary = (providers + containers + properties + modifiers)
        .sortedByDescending(String::length).groupBy { it.first() }
    private val separators = Regex("[._ -]")
    private val listSeparator = Regex("[,，、;|>#]+")
    private val decimal = Regex("(?:0|[1-9][0-9]{0,11})(?:\\.[0-9]{1,3})?")

    private fun parts(name: String): List<String>? {
        if (name.length !in 1..72) return null
        val text = name.lowercase().replace(separators,"")
        if (text.isEmpty()) return null
        val result = ArrayList<String>()
        var at = 0
        while (at < text.length) {
            val word = vocabulary[text[at]]?.firstOrNull { text.startsWith(it,at) } ?: return null
            result.add(word)
            at += word.length
        }
        return result
    }

    fun accepts(namespace: String, key: String, value: Any): Boolean {
        val group = parts(namespace) ?: return false
        val name = parts(key) ?: return false
        if (name.none { it in properties } && (group.none { it in properties } || name.none { it in modifiers })) return false
        val terms = group + name
        val orderingValue = terms.any { it in ordering }
        fun number(n: Double): Boolean {
            if (!n.isFinite() || n < 0) return false
            if (n <= 4096) return true
            if (terms.any { it in sizing } && n <= 512.0 * 1024 * 1024 * 1024 && n % 1024.0 == 0.0) return true
            return terms.any { it in duration } && n <= 86_400_000 && n % 1000.0 == 0.0
        }
        fun token(raw: String): Boolean {
            val item = raw.trim().lowercase()
            if (item in choices || item in providers) return true
            if (item.matches(decimal)) return number(item.toDouble())
            // Names may combine a platform and a medium, e.g. "夸克网盘".
            return orderingValue && '.' !in item && parts(item)?.all { it in providers } == true
        }
        fun option(raw: String): Boolean {
            if (raw.length !in 1..256) return false
            if (!orderingValue) return token(raw)
            val items = raw.split(listSeparator)
            return items.size <= 32 && items.all(::token)
        }
        return when (value) {
            is Boolean -> true
            is Int, is Long, is Float -> number((value as Number).toDouble())
            is String -> option(value)
            is Set<*> -> orderingValue && value.size <= 32 && value.all { it is String && token(it) }
            else -> false
        }
    }
}

/** Keep the original per-account maps readable on downgrade. An additional
 * digest-specific entry holds only newly edited public options. Each published
 * field records which private copies were written by this version, so a legacy
 * option that happens to have the same value cannot be mistaken for a mirror.
 * There are no account IDs in this index: only the existing opaque slot keys. */
internal class DirectoryOptionLayers(
    private val all: JSONObject, private val digest: String, private val scope: String,
    private val secrets: Set<String>
) {
    companion object {
        fun key(digest: String) = "options.v2.$digest"
        private val slot = Regex("[0-9a-f]{64}")
    }
    private val layer = key(digest)
    private val shared = all.optJSONObject(layer) ?: JSONObject()
    init { require(slot.matches(scope) && slot.matches(digest)) }

    private fun options(owner: String) = all.optJSONObject(owner) ?: JSONObject()

    private fun fields(map: JSONObject, namespace: String) = map.optJSONObject(namespace) ?: JSONObject()

    private fun assign(map: JSONObject, namespace: String, key: String, row: JSONArray?) {
        val values = fields(map,namespace)
        if (row == null) values.remove(key) else values.put(key,row)
        if (values.length() == 0) map.remove(namespace) else map.put(namespace,values)
    }

    private fun assignLocal(owner: String, namespace: String, key: String, row: JSONArray?) {
        val local = options(owner)
        assign(local,namespace,key,row)
        if (local.length() == 0) all.remove(owner) else all.put(owner,local)
    }

    private fun visible(namespace: String, key: String, value: Any) =
        SharedDirectoryOption.accepts(namespace,key,value) &&
            !DirectoryOptions.containsSecret(namespace,secrets) && !DirectoryOptions.containsSecret(key,secrets) &&
            !DirectoryOptions.containsSecret(value,secrets) && !DirectoryOptions.containsSecret(value.toString(),secrets)

    /** Never promote v1 settings on read. A value already present in an
     * account's map always wins, including changes made during a downgrade. */
    fun read(): String {
        val local = options(scope)
        if (shared.length() == 0) return local.toString()
        val merged = JSONObject(local.toString())
        for (namespace in shared.keys()) {
            val group = shared.getJSONObject(namespace)
            for (key in group.keys()) {
                if (fields(merged,namespace).has(key)) continue
                val row = group.getJSONArray(key).getJSONArray(0)
                if (visible(namespace,key,DirectoryOptions.decode(row))) assign(merged,namespace,key,row)
            }
        }
        return merged.toString().also { DirectoryOptions.restore(it) }
    }

    private fun edit(namespace: String, key: String, value: Any?, row: JSONArray?) {
        val old = fields(shared,namespace).optJSONArray(key)
        val oldValue = old?.getJSONArray(0)
        val owners = old?.getJSONArray(1) ?: JSONArray()
        val publish = value != null && visible(namespace,key,value)
        val mirrors = linkedSetOf<String>()
        require(owners.length() <= 64)
        // Removing a private override reveals the shared default. Only a
        // visible shared value or its current mirror can clear that default.
        val local = fields(options(scope),namespace).optJSONArray(key)
        val remove = value == null && (local == null || oldValue != null && local.toString() == oldValue.toString() &&
            (0 until owners.length()).any { owners.getString(it) == scope })
        for (index in 0 until owners.length()) {
            val owner = owners.getString(index)
            require(slot.matches(owner))
            if (owner == scope) continue
            val copy = fields(options(owner),namespace).optJSONArray(key) ?: continue
            if (copy.toString() != oldValue?.toString()) continue
            if (publish || remove) assignLocal(owner,namespace,key,row)
            if (!remove) mirrors.add(owner)
        }
        assignLocal(scope,namespace,key,row)
        if (publish) mirrors.add(scope)
        val common = when {
            remove -> null
            publish -> row
            else -> oldValue // a path or personal override stays in this scope
        }
        assign(shared,namespace,key,common?.let { JSONArray().put(it).put(JSONArray(mirrors.toList())) })
    }

    /** Apply the validated gesture to the effective snapshot, not the worker's
     * whole preference store. Echoing a legacy value cannot publish it. */
    fun update(changes: String): Boolean {
        val previous = read()
        val next = DirectoryOptions.merge(previous,changes,secrets)
        if (next == previous) return false
        val before = DirectoryOptions.restore(previous)
        val after = DirectoryOptions.restore(next)
        if (before == after) return false
        val encoded = JSONObject(next)
        for (namespace in before.keys + after.keys) {
            val old = before[namespace].orEmpty()
            val values = after[namespace].orEmpty()
            for (key in old.keys + values.keys) if (old[key] != values[key]) {
                edit(namespace,key,values[key],encoded.optJSONObject(namespace)?.optJSONArray(key))
            }
        }
        if (shared.length() == 0) all.remove(layer) else all.put(layer,shared)
        require(all.length() <= 64 && all.toString().length <= 256 * 1024)
        // Validate the merged budgets before publishing. A new option must
        // never make an existing private map or a new empty scope unreadable.
        validateBudgets()
        return true
    }

    private fun validateBudgets() {
        val common = JSONObject()
        for (namespace in shared.keys()) {
            val group = shared.getJSONObject(namespace)
            for (key in group.keys()) assign(common,namespace,key,group.getJSONArray(key).getJSONArray(0))
        }
        if (common.length() == 0) return
        val commonText = common.toString()
        DirectoryOptions.restore(commonText)
        for (owner in all.keys()) if (slot.matches(owner)) {
            val local = options(owner)
            val localText = local.toString()
            if (local.length()+common.length() <= 32 && localText.length+commonText.length <= DirectoryOptions.LIMIT &&
                common.keys().asSequence().all { key ->
                    fields(local,key).length()+common.getJSONObject(key).length() <= 256
                }) continue
            val combined = JSONObject(localText)
            for (namespace in common.keys()) {
                val group = common.getJSONObject(namespace)
                val merged = fields(combined,namespace)
                for (key in group.keys()) if (!merged.has(key)) merged.put(key,group.getJSONArray(key))
                require(merged.length() <= 256)
                combined.put(namespace,merged)
            }
            require(combined.length() <= 32 && combined.toString().length <= DirectoryOptions.LIMIT)
        }
    }
}

/** The host owns the namespace, revision and encrypted storage. The worker
 * never supplies a repository name, Vault key, account identifier or path. */
internal class DirectorySettings(
    private val store: Vault, private val component: String, private val digest: String,
    accountScope: String, val writable: Boolean, private val active: () -> Boolean
) {
    companion object {
        fun key(component: String) = "directory.options.v1." + component.sha256()
        fun scope(component: String,digest: String,accountScope: String) =
            "$component:$digest:$accountScope".sha256()
    }
    private val record = key(component)
    val scope = scope(component,digest,accountScope)
    private fun values(): JSONObject {
        if (!active() || store.flag("private") || store.string(component) != digest)
            throw UserProblem("片源或授权已变化，请重新打开设置")
        return store.json(record)
    }
    fun read(): String = synchronized(store) {
        val all = values()
        if (!all.has(DirectoryOptionLayers.key(digest))) return@synchronized all.optJSONObject(scope)?.toString() ?: "{}"
        try { DirectoryOptionLayers(all,digest,scope,store.linkSensitiveValues()).read() }
        catch (_: Exception) { throw UserProblem("组件设置过大或格式有误，请调整后重试") }
    }

    /** Only a completed, explicit gesture may commit. A no-op must not
     * invalidate live readers or trigger a redundant worker restart. */
    suspend fun save(changes: String): Boolean {
        val context = currentCoroutineContext()
        if (!writable) throw UserProblem("请重新打开站点设置")
        synchronized(store) {
            context.ensureActive()
            val all = values()
            val changed = try {
                DirectoryOptionLayers(all,digest,scope,store.linkSensitiveValues()).update(changes)
            } catch (_: Exception) { throw UserProblem("组件设置过大或格式有误，请调整后重试") }
            if (!changed) return false
            context.ensureActive()
            if (!active()) throw UserProblem("片源或授权已变化，请重新打开设置")
            store.put(record,all.takeIf { it.length() > 0 })
        }
        store.flush(record)
        return true
    }
}

/** JS/Python local state is private to one reviewed script and one site.
 * Resolve it after entering the shared sandbox mutex, not before queueing. */
internal class DirectoryScriptState(
    private val store: Vault, private val component: String, private val digest: String,
    private val site: String, private val ephemeral: Boolean, private val durable: Boolean,
    private val active: () -> Boolean
) {
    companion object {
        fun key(component: String) = "script.local.v2." + component.sha256()
        fun fresh(digest: String) = JSONObject().put("digest",digest).put("sites",JSONObject())
    }
    private val record = key(component)
    private val legacy = "script.local." + site
    private fun values(): JSONObject {
        if (!active() || store.string(component) != digest)
            throw UserProblem("片源或授权已变化，请重新选择")
        if (ephemeral) return fresh(digest)
        // trust() writes a v2 record before granting new/replaced scripts.
        // Only an unchanged pre-upgrade grant can arrive without a record.
        if (store.string(record).isEmpty()) return fresh(digest).put("upgrade",true)
        val saved = store.json(record)
        return saved.takeIf { it.optString("digest") == digest && it.optJSONObject("sites") != null } ?: fresh(digest)
    }
    fun read(): JSONObject = synchronized(store) {
        val saved = values()
        saved.getJSONObject("sites").optJSONObject(site)?.let { return@synchronized it }
        if (saved.optBoolean("upgrade") && store.string(legacy).length in 1..131072) {
            val old = runCatching { store.json(legacy) }.getOrNull() ?: return@synchronized JSONObject()
            DirectoryOptions.legacyScriptState(old,store.linkSensitiveValues())
        } else JSONObject()
    }
    suspend fun save(next: JSONObject) {
        val context = currentCoroutineContext()
        synchronized(store) {
            context.ensureActive()
            val saved = values()
            if (ephemeral) return
            val sites = saved.getJSONObject("sites")
            if (next.toString().length > 131072 || next.keys().asSequence().any { next.opt(it) !is String })
                throw UserProblem("脚本设置超过限制或格式有误")
            val upgrading = saved.optBoolean("upgrade") && store.string(legacy).isNotEmpty()
            val previous = sites.optJSONObject(site)
            if (next.toString() == (previous?.toString() ?: "{}") && (!upgrading || previous != null)) return
            if (!DirectoryOptions.safeScriptState(next,store.linkSensitiveValues()))
                throw UserProblem("脚本设置包含账号凭证或授权引用，未保存")
            // An empty migrated site is a tombstone. local.clear() must not
            // restore legacy values on the next query or after a restart.
            if (next.length() == 0 && !upgrading) sites.remove(site) else sites.put(site,next)
            if (saved.toString().length > 2 * 1024 * 1024) throw UserProblem("脚本设置超过此组件的存储上限")
            context.ensureActive()
            store.put(record,saved)
        }
        if (durable) store.flush(record)
    }
}
