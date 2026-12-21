package cn.liuguang.cinema.data

import cn.liuguang.cinema.data.BiliLibraryProtocol.Cursor
import cn.liuguang.cinema.data.BiliLibraryProtocol.Entry
import cn.liuguang.cinema.data.BiliLibraryProtocol.Reports
import cn.liuguang.cinema.data.BiliLibraryProtocol.Settings
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import org.json.JSONObject

/** The cloud layer belongs to one verified session. No remote bookmarks,
 * progress, folder names or cursors go into the local/linked library. */
internal class BiliMediaLibrary(private val store: Vault,private val io: CoroutineScope) {
    data class Shelf(
        val rows: Map<String,Entry> = emptyMap(), val loading: Boolean = false, val error: String = "",
        val page: Int = 0, val more: Boolean = false, val cursor: Cursor? = null,
        val folders: List<BiliClient.Folder> = emptyList(), val index: Int = 0, val number: Int = 1,
        val refreshed: Long = 0L, val retryMore: Boolean = false
    ) {
        private val aliases = rows.values.mapNotNull { item -> item.alias?.let { it to item } }.toMap()
        fun entry(identity: String) = rows[identity] ?: aliases[identity]
    }
    private var history = Shelf()
    private var favorites = Shelf()
    private var tasks = SupervisorJob(io.coroutineContext.job)
    private val posting = Mutex()
    private val sent = mutableSetOf<String>()
    private var pending = Reports()
    private var submitting = false
    private var cachedSettings: Settings? = null
    val generation = MutableStateFlow(0L)
    val status = MutableStateFlow("")

    private fun tag(user: Long, session: String) = (user.toString()+"|"+session).sha256()

    private fun tag(): String {
        val user = BiliClient.profile(store) ?: return ""
        return tag(user.id,store.string("bili.session"))
    }

    fun settings(): Settings = synchronized(store) {
        cachedSettings ?: (if (store.flag("private")) Settings() else
            BiliLibraryProtocol.settings(store.json("bili.sync"),tag(),false)).also { cachedSettings = it }
    }

    /** A fresh sign-in never inherits permission to modify a previous session. */
    fun loginRecord(result: LoginStep.Bili): String = JSONObject()
        .put("tag",tag(result.profile.id,result.session))
        .put("proof",BiliLibraryProtocol.csrf("bili_jct=${result.syncProof}")).toString()

    fun configure(expected: Long, read: Boolean, folder: Long, progress: Boolean) = synchronized(store) {
        val owner = tag()
        if (owner.isBlank() || store.flag("private") || generation.value != expected)
            throw UserProblem("账号或同步设置已变化，请重新打开")
        if (folder < 0L || (folder > 0L || progress) && (!read || !settings().canWrite))
            throw UserProblem("请重新扫码登录，再开启写入")
        val row = store.json("bili.sync").takeIf { it.text("tag") == owner } ?: JSONObject().put("tag",owner)
        store.put("bili.sync",row.put("read",read).put("folder",folder).put("history",progress))
    }

    fun invalidate() = synchronized(store) {
        tasks.cancel()
        tasks = SupervisorJob(io.coroutineContext.job)
        cachedSettings = null
        status.value = ""
        pending = Reports()
        submitting = false
        sent.clear()
        history = Shelf()
        favorites = Shelf()
        generation.value++
        store.libraryRevision.value++
    }

    fun shelf(recent: Boolean) = synchronized(store) { if (recent) history else favorites }

    fun resume(film: Film,episode: String,local: Long) = synchronized(store) {
        history.entry(film.identity)?.takeIf { it.at > local }?.forEpisode(film,episode)
    }

    fun merged(recent: Boolean): List<Film> = synchronized(store) {
        val local = store.bookmarked(if (recent) "history" else "favorites")
        val remote = shelf(recent).rows.values
        if (remote.isEmpty()) return@synchronized local
        val dates = if (recent) emptyMap() else store.array("favorites").objects()
            .associate { it.text("identity") to it.optLong("updated") }
        val positions = store.progressIndex()
        BiliLibraryProtocol.merge(local,remote) { if (recent) positions.updated(it.identity) else dates[it.identity] ?: 0L }
    }

    private fun publish(recent: Boolean, value: Shelf) {
        if (recent) history = value else favorites = value
        store.libraryRevision.value++
    }

    private fun guard(expected: Long) = synchronized(store) {
        if (generation.value != expected || !settings().read) throw CancellationException("Bili library changed")
    }

    fun load(recent: Boolean, more: Boolean = false, force: Boolean = false) = synchronized(store) {
        if (!settings().read) return@synchronized
        val profile = BiliClient.profile(store) ?: return@synchronized
        val current = shelf(recent)
        if (current.loading || more && !current.more ||
            !more && !force && current.refreshed > 0 && System.currentTimeMillis()-current.refreshed in 0..60_000L)
            return@synchronized
        val before = if (more) current else Shelf()
        val expected = generation.value
        publish(recent,current.copy(loading=true,error=""))
        io.launch(tasks) {
            try {
                guard(expected)
                val result = if (recent) readHistory(profile,before) else readFavorites(profile,before,expected)
                currentCoroutineContext().ensureActive()
                synchronized(store) {
                    guard(expected)
                    publish(recent,result.copy(refreshed=System.currentTimeMillis()))
                }
            } catch (cancel: CancellationException) {
                throw cancel
            } catch (error: Exception) {
                synchronized(store) {
                    if (expected == generation.value) {
                        if (error is BiliPermissionProblem && error.expired) signOutExpired()
                        else publish(recent,current.copy(error=error.forUser(),retryMore=more))
                    }
                }
            }
        }
        Unit
    }

    private fun signOutExpired() {
        store.signOutBili()
        BiliClient.clearCache()
        store.errors.value = "哔哩哔哩登录已过期，请重新扫码"
    }

    private fun append(before: Shelf, rows: List<Entry>): Map<String,Entry> {
        val next = before.rows.toMutableMap()
        for (row in rows) {
            val key = row.film.identity
            if ((next[key]?.at ?: -1L) < row.at) next[key] = row
        }
        return next
    }

    private suspend fun readHistory(profile: BiliClient.Profile, before: Shelf): Shelf {
        val cursor = before.cursor
        val path = "/x/web-interface/history/cursor?ps=20&type=archive" +
            (cursor?.let { "&max=${it.max}&view_at=${it.at}&business=${it.business}" } ?: "")
        val page = BiliLibraryProtocol.history(BiliClient.get(store,path,expected=profile.id))
        val next = page.next?.takeIf { cursor == null || it != cursor && it.at <= cursor.at }
        return Shelf(append(before,page.entries),page=before.page+1,more=next != null,cursor=next)
    }

    private suspend fun readFavorites(profile: BiliClient.Profile, before: Shelf, expected: Long): Shelf {
        val folders = before.folders.ifEmpty { BiliClient.folders(store,profile).distinctBy { it.id } }
        var index = before.index
        var number = before.number
        var requests = 0
        var added = emptyList<Entry>()
        while (index in folders.indices && added.isEmpty() && requests++ < 3) {
            guard(expected)
            val id = folders[index].id
            val path = "/x/v3/fav/resource/list?media_id=$id&pn=$number&ps=20&platform=web&order=mtime"
            val data = BiliClient.get(store,path,expected=profile.id)
            if (data.optJSONObject("info")?.optLong("id")?.let { it > 0 && it != id } == true)
                throw UserProblem("收藏夹已变化，请刷新")
            added = BiliLibraryProtocol.favorites(data)
            if (data.optBoolean("has_more") && (data.optJSONArray("medias")?.length() ?: 0) > 0) number++
            else { index++; number = 1 }
        }
        return Shelf(append(before,added),page=before.page+1,more=index < folders.size,
            folders=folders,index=index,number=number)
    }

    /** Only called when the user explicitly adds a local favorite. Deletions,
     * incoming sync and reopening a cloud entry never submit a mutation. */
    fun added(film: Film) = synchronized(store) {
        val folder = settings().folder
        if (folder <= 0 || film.site != "bili" || !BiliLibraryProtocol.ugc(film.id)) return@synchronized
        val profile = BiliClient.profile(store) ?: return@synchronized
        if (!sent.add(film.id)) return@synchronized
        val expected = generation.value
        io.launch(tasks) {
            val ok = submit(expected,"收藏") {
                val folders = BiliClient.folders(store,profile,refresh=true)
                if (folders.none { it.id == folder }) throw UserProblem("请重新选择自己的收藏夹")
                guard(expected)
                val detail = BiliClient.get(store,BiliClient.detailPath(film.id),expected=profile.id)
                val aid = BiliLibraryProtocol.favoriteAid(film.id,detail) ?: throw UserProblem("视频信息已变化")
                guard(expected)
                if (!store.savedFilms("favorites").contains(film.identity)) return@submit false
                post(expected,"/x/v3/fav/resource/deal","rid=$aid&type=2&add_media_ids=$folder")
                true
            }
            synchronized(store) {
                if (generation.value == expected) {
                    if (!ok) sent.remove(film.id)
                    else favorites = favorites.copy(refreshed=0L)
                }
            }
        }
        Unit
    }

    /** Coalesce frequent player checkpoints. A pause/exit still leaves the
     * final observed position queued. The queue is transient, never replayed. */
    fun played(play: Playback, position: Long, duration: Long, completed: Boolean?) = synchronized(store) {
        if (!settings().history) return@synchronized
        val report = BiliLibraryProtocol.progress(play,position,duration,completed,store.biliRevision.value)
            ?: return@synchronized
        pending.offer(report)
        if (submitting || pending.isEmpty()) return@synchronized
        submitting = true
        val expected = generation.value
        io.launch(tasks) {
            while (isActive) {
                val next = synchronized(store) {
                    guard(expected)
                    pending.take().also { if (it == null) submitting = false }
                } ?: break
                val ok = submit(expected,"观看进度") {
                    post(expected,"/x/v2/history/report","aid=${next.aid}&cid=${next.cid}&progress=${next.seconds}")
                    true
                }
                if (ok) synchronized(store) {
                    guard(expected)
                    history = history.copy(refreshed=0L)
                }
                delay(15_000L)
            }
        }
        Unit
    }

    private suspend fun submit(expected: Long, label: String, action: suspend () -> Boolean): Boolean =
        posting.withLock {
            try {
                guard(expected)
                if (!action()) return@withLock false
                synchronized(store) {
                    guard(expected)
                    status.value = "$label · B 站已接收"
                }
                true
            } catch (cancel: CancellationException) {
                throw cancel
            } catch (error: Exception) {
                synchronized(store) {
                    if (generation.value == expected) {
                        if (error is BiliPermissionProblem && error.expired) signOutExpired()
                        else {
                            val message = "$label · 本机已保存，B 站未确认。" + error.forUser()
                            if (status.value != message && store.errors.value.isBlank()) store.errors.value = message
                            status.value = message
                        }
                    }
                }
                false
            }
        }

    private suspend fun post(expected: Long, path: String, fields: String) {
        val (session,proof) = synchronized(store) {
            guard(expected)
            val config = settings()
            val permitted = when (path) {
                "/x/v2/history/report" -> config.history
                "/x/v3/fav/resource/deal" -> config.folder > 0
                else -> false
            }
            if (!permitted || !config.canWrite) throw UserProblem("请重新确认写入授权")
            store.string("bili.session") to store.json("bili.sync").text("proof")
        }
        currentCoroutineContext().ensureActive()
        val visitor = BiliApi.headers(store,session,true)
        val headers = visitor + mapOf(
            "Cookie" to visitor.getValue("Cookie") + "; bili_jct=$proof",
            "Content-Type" to "application/x-www-form-urlencoded")
        val response = Net.exchange(BiliClient.api+path,method="POST",headers=headers,body="$fields&csrf=$proof".toByteArray(),
            publicOnly=true,follow=false,singleAttempt=true,timeoutSeconds=10,limit=64*1024)
        currentCoroutineContext().ensureActive()
        guard(expected)
        val result = JSONObject(BiliApi.checkStatus(response).text())
        if (BiliDirectory.requiresVerification(result)) throw BiliVerificationNeeded()
        when (result.optInt("code",-1)) {
            0 -> Unit
            -101 -> throw BiliPermissionProblem("登录已过期",expired=true)
            -111 -> throw UserProblem("写入授权已失效，请重新扫码")
            else -> throw UserProblem("未收到 B 站确认")
        }
    }
}
