package cn.liuguang.cinema.data

import java.io.IOException
import java.net.Proxy
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.channels.Channel
import okhttp3.*
import okhttp3.HttpUrl.Companion.toHttpUrl
import okio.ByteString
import org.json.JSONObject

/** Only the capability for the current, confirmed LAN item. Never serialize this as a bookmark. */
data class CastStart(val paused: Boolean, val level: Int) {
    companion object {
        private val path = Regex("""/media/[A-Fa-f0-9]{40}/[0-9]{1,5}(?:\.(?:m3u8|ts|m4s|vtt|mp4|m4v|mov|webm|mp3|m4a|aac|flac|wav|ogg|opus))?""")
        internal fun valid(value: String) = path.matches(value)
        internal fun allows(root: HttpUrl, target: HttpUrl): Boolean =
            root.scheme == "http" && root.scheme == target.scheme && root.host == target.host && root.port == target.port &&
                root.username.isEmpty() && root.password.isEmpty() && root.query == null && root.fragment == null &&
                cn.liuguang.cinema.link.localV4(root.host) && target.username.isEmpty() && target.password.isEmpty() &&
                target.query == null && target.fragment == null && valid(root.encodedPath) && valid(target.encodedPath) &&
                root.encodedPath.substringBeforeLast('/') == target.encodedPath.substringBeforeLast('/')
    }
}

internal class CastCommand(json: JSONObject) {
    val version = json.getLong("version")
    val sequence = json.getLong("sequence")
    val path = json.getString("path")
    val title = json.getString("title").filterNot(Char::isISOControl).trim().take(120).ifBlank { "电脑投屏" }
    val music = json.getBoolean("music")
    val position = json.getLong("position")
    val seek = json.getLong("seek")
    val pause = json.getLong("pause")
    val level = json.getLong("level")
    val paused = json.getBoolean("paused")
    val volume = json.getInt("volume")
    init {
        require(version > 0 && sequence > 0 && position in 0L..604800000L && volume in 0..100 &&
            seek in 1..sequence && pause in 1..sequence && level in 1..sequence && CastStart.valid(path))
    }
    fun after(previous: CastCommand?) = previous == null ||
        sequence > previous.sequence && (version > previous.version || version == previous.version &&
            path == previous.path && seek >= previous.seek && pause >= previous.pause && level >= previous.level)
    fun feedback(type: String) = JSONObject().put("type",type).put("version",version).put("sequence",sequence)
}

/** Uses the same one-time, same-origin handshake as the desktop's browser receiver.
 * No account client, HTTP redirects, ambient proxy, cookies or persistent pairing state. */
internal class ComputerCast(code: String) {
    private val origin: HttpUrl
    private val protocol: String
    private val session = java.util.UUID.randomUUID()
    init {
        require(Casting.address(code) == false)
        val url = code.toHttpUrl()
        origin = url.newBuilder().fragment(null).build()
        protocol = "tv-${url.fragment}"
    }
    fun playback(command: CastCommand): Playback {
        val uri = origin.newBuilder().encodedPath(command.path).build()
        require(CastStart.allows(uri,uri))
        val media = singleFilm(command.title,uri.toString(),"ephemeral:cast",id = "$session/${command.version}")
        return Playback(media,start = command.position,audio = command.music,
            cast = CastStart(command.paused,command.volume))
    }
    class Socket {
        val events = Channel<String>(12)
        lateinit var ws: WebSocket
        fun send(message: JSONObject) {
            if (!ws.send(message.toString())) throw IOException("投屏连接已断开")
        }
        fun exit() {
            if (!ws.send("""{"type":"exit"}""") || !ws.close(1000,null)) ws.cancel()
            events.cancel()
        }
    }
    fun connect(): Socket {
        val ticket = Socket()
        fun fail() { ticket.events.close(IOException("投屏连接暂不可用")) }
        val request = Request.Builder().url(origin.newBuilder().encodedPath("/connect").build())
            .header("Origin",origin.toString().trimEnd('/')).header("Sec-WebSocket-Protocol",protocol).build()
        ticket.ws = transport.newWebSocket(request,object:WebSocketListener() {
            override fun onOpen(webSocket: WebSocket,response: Response) {
                if (response.header("Sec-WebSocket-Protocol") != protocol) {
                    webSocket.cancel()
                    ticket.events.close(UserProblem("投屏会话不匹配，请重新扫码"))
                } else webSocket.send("""{"type":"hello","device":"Android"}""")
            }
            override fun onMessage(webSocket: WebSocket,text: String) {
                if (text.length > 4096 || !ticket.events.trySend(text).isSuccess) {
                    ticket.events.close(UserProblem("投屏控制信息异常"))
                    webSocket.cancel()
                }
            }
            override fun onMessage(webSocket: WebSocket,bytes: ByteString) {
                ticket.events.close(UserProblem("投屏控制格式异常"))
                webSocket.cancel()
            }
            override fun onClosing(webSocket: WebSocket,code: Int,reason: String) {
                webSocket.close(1000,null)
                if (code == 1000) ticket.events.close() else fail()
            }
            override fun onFailure(webSocket: WebSocket,t: Throwable,response: Response?) {
                if (response?.code in setOf(403,404))
                    ticket.events.close(UserProblem("电脑投屏码已失效，请重新扫码"))
                else fail()
            }
        })
        return ticket
    }
    companion object {
        private val transport by lazy {
            OkHttpClient.Builder().proxy(Proxy.NO_PROXY).followRedirects(false).followSslRedirects(false)
                .retryOnConnectionFailure(false).connectTimeout(4,TimeUnit.SECONDS)
                .readTimeout(5,TimeUnit.SECONDS).pingInterval(4,TimeUnit.SECONDS).build()
        }
    }
}
