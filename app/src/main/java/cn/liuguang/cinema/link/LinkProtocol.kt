package cn.liuguang.cinema.link

import cn.liuguang.cinema.data.*
import org.json.JSONArray
import org.json.JSONObject
import java.io.*
import java.net.*
import java.security.MessageDigest
import java.security.SecureRandom
import java.security.cert.CertificateException
import java.security.cert.X509Certificate
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec
import javax.net.ssl.*
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.collect

data class Peer(
    val host: String, val pin: String, val name: String, val key: String,
    val radio: String = "", val preferRadio: Boolean = false, val usb: Boolean = false
) {
    init {
        require((localV4(host) || host.isEmpty() && preferRadio && !usb) && pin.isKey() && key.isKey() && name.length <= 80)
        require(radio.isEmpty() || validRadio(radio))
    }

    fun json() = JSONObject().put("host", host).put("pin", pin).put("name", name).put("key", key)
        .put("radio", radio).put("preferRadio", preferRadio).put("usb", usb)
    fun routes(): List<Boolean> = when {
        radio.isEmpty() -> if (host.isEmpty()) emptyList() else listOf(false)
        host.isEmpty() -> listOf(true)
        else -> listOf(preferRadio, !preferRadio)
    }

    override fun toString() = "Peer($name)"
    companion object {
        fun validRadio(value: String) = value.matches(Regex("[A-F0-9]{2}(:[A-F0-9]{2}){5}"))
        fun read(data: JSONObject): Peer? = runCatching {
            Peer(data.getString("host"), data.getString("pin"), data.getString("name"), data.getString("key"),
                data.optString("radio"), data.optBoolean("preferRadio"), data.optBoolean("usb")).takeIf { it.routes().isNotEmpty() }
        }.getOrNull()
    }
}

class Invitation(val peer: Peer, val code: String, val offersRadio: Boolean = false) {
    fun withRadio(address: String, primary: Boolean): Invitation {
        require(offersRadio && Peer.validRadio(address))
        return Invitation(peer.copy(radio = address, preferRadio = primary || peer.host.isEmpty()), code, true)
    }

    companion object {
        fun parse(raw: String): Invitation {
            val invalid = UserProblem("请扫描流光影院电脑端的站点联动码，投屏码不能用于绑定")
            return try {
                require(raw.length in 100..768)
                val uri = URI(raw.trim())
                require(uri.scheme == "liuguang" && uri.rawAuthority == "site" && uri.path == "/v1" && uri.fragment == null)
                val values = uri.rawQuery.split("&").map { it.substringBefore("=") to URLDecoder.decode(it.substringAfter("="), "UTF-8") }
                val fields = values.toMap()
                require(values.size == fields.size && fields.keys.all { it in setOf("host", "pin", "name", "code", "bt", "usb") })
                require(listOfNotNull(fields["bt"], fields["usb"]).all { it == "1" })
                val code = fields.getValue("code")
                val host = fields.getValue("host")
                val bt = "bt" in fields
                require(code.isKey() && (host.isNotEmpty() || bt))
                val name = fields.getValue("name").filter { it.isLetterOrDigit() || it in " .-_" }.trim().ifEmpty { "Windows" }
                Invitation(Peer(host, fields.getValue("pin"), name,
                    ByteArray(32).apply { SecureRandom().nextBytes(this) }.hex(), preferRadio = host.isEmpty(), usb = "usb" in fields), code, bt)
            } catch (_: Exception) { throw invalid }
        }
    }
}

internal fun String.isKey() = matches(Regex("[0-9a-f]{64}"))
internal fun localV4(host: String): Boolean {
    val octets = host.split(".")
    if (octets.size != 4 || octets.any { it.toIntOrNull() !in 0..255 || it.toInt().toString() != it }) return false
    return octets[0] == "10" || octets[0] == "172" && octets[1].toInt() in 16..31 ||
        octets[0] == "192" && octets[1] == "168"
}
internal fun String.hexBytes() = chunked(2).map { it.toInt(16).toByte() }.toByteArray()
internal fun proof(key: String, nonce: String): String {
    require(key.isKey() && nonce.isKey())
    return Mac.getInstance("HmacSHA256").apply {
        init(SecretKeySpec(key.hexBytes(), "HmacSHA256"))
    }.doFinal("LGC1:$nonce".toByteArray()).hex()
}

internal class PinTrust(private val expected: String) : X509TrustManager {
    override fun getAcceptedIssuers(): Array<X509Certificate> = emptyArray()
    override fun checkClientTrusted(chain: Array<X509Certificate>, authType: String) { throw CertificateException("client") }
    override fun checkServerTrusted(chain: Array<X509Certificate>, authType: String) {
        val cert = chain.singleOrNull() ?: throw CertificateException("chain")
        cert.checkValidity()
        if (!MessageDigest.isEqual(MessageDigest.getInstance("SHA-256").digest(cert.encoded), expected.hexBytes()))
            throw CertificateException("pin")
    }
}

internal class LinkFrames(input: InputStream, output: OutputStream) {
    private val source = DataInputStream(BufferedInputStream(input))
    private val sink = DataOutputStream(BufferedOutputStream(output))
    fun receive(): JSONObject {
        val length = source.readInt()
        if (length !in 1..MAX) throw IOException("无效帧")
        val data = ByteArray(length)
        source.readFully(data)
        return JSONObject(RepositoryInput.normalizeJson(data.toString(Charsets.UTF_8)))
    }
    @Synchronized fun send(message: JSONObject) {
        val bytes = message.toString().toByteArray()
        if (bytes.size > MAX) throw UserProblem("large")
        sink.writeInt(bytes.size)
        sink.write(bytes)
        sink.flush()
    }
    companion object { const val MAX = 2 * 1024 * 1024 }
}

internal interface SyncEndpoint {
    val scopes: Int
    val changes: kotlinx.coroutines.flow.Flow<Long>
    fun negotiated(mask: Int)
    suspend fun accept(request: JSONObject, scopes: Int): JSONObject
    fun delivered()
}

/** Only advance after the TLS peer has proved its identity and read the pairing from us.
 * If the confirmation was lost the computer already knows our new secret. A failed
 * probe can still use the original, unexpired invitation on the following challenge. */
internal class PendingPairing(private val code: String) {
    private var probeKey = false
    fun codeForChallenge(): String? = if (probeKey) null else code
    fun sent() { probeKey = !probeKey }
}

/** Transport is bound to a single catalog revision. The service closes it on repository or trust changes. */
internal class LinkClient(
    private val peer: Peer,
    private val sites: Map<String, Site>,
    private val socket: Socket = Socket(),
    private val query: suspend (Site, CatalogRequest) -> CatalogPage
) : Closeable {
    override fun close() { runCatching { socket.close() } }
    suspend fun run(pairing: PendingPairing?, device: String, sync: SyncEndpoint? = null, radio: Boolean = false, ready: suspend () -> Unit) = withContext(Dispatchers.IO) {
        require(sites.size <= 4096)
        socket.tcpNoDelay = true
        if (!socket.isConnected) {
            require(!radio && localV4(peer.host))
            socket.connect(InetSocketAddress(peer.host, PORT), 3500)
        }
        val context = SSLContext.getInstance("TLS").apply { init(null, arrayOf(PinTrust(peer.pin)), SecureRandom()) }
        (context.socketFactory.createSocket(socket, peer.host.ifEmpty { "site-link.invalid" }, PORT, true) as SSLSocket).use { tls ->
            tls.enabledProtocols = tls.supportedProtocols.filter { it == "TLSv1.3" || it == "TLSv1.2" }.toTypedArray()
            tls.soTimeout = if (radio) 28_000 else 11_000
            tls.startHandshake()
            val io = LinkFrames(tls.inputStream, tls.outputStream)
            val hello = io.receive()
            require(hello.text("kind") == "hello" && hello.optInt("version") == 1)
            val code = pairing?.codeForChallenge()
            val auth = JSONObject().put("kind", "auth").put("version", 1).put("name", device.take(40))
                .put("scopes", sync?.scopes ?: 0)
                .put("proof", proof(code ?: peer.key, hello.getString("nonce")))
                .put("sites", JSONArray(sites.map { (hash, site) ->
                    JSONObject().put("hash", hash).put("search", site.searchable)
                }))
            if (code != null) auth.put("key", peer.key)
            io.send(auth)
            pairing?.sent()
            val confirmed = io.receive()
            if (confirmed.text("kind") != "ready") throw IOException("绑定失败")
            val mask = confirmed.optInt("scopes") and (sync?.scopes ?: 0) and 15
            sync?.negotiated(mask)
            tls.soTimeout = 48_000
            ready()
            loop(io, sync, mask)
        }
    }
    private suspend fun loop(io: LinkFrames, sync: SyncEndpoint?, mask: Int) = coroutineScope {
        var exchange: Job? = null
        val changed = if (sync != null && mask != 0) launch {
            try {
                var first = true
                sync.changes.collect {
                    if (first) { first = false; return@collect }
                    delay(1500)
                    io.send(JSONObject().put("kind", "syncNow"))
                }
            } catch (_: IOException) { close() }
        } else null
        val pending = java.util.concurrent.ConcurrentHashMap<Long, Job>()
        val heartbeat = launch {
            try {
                while (isActive) { delay(15_000); io.send(JSONObject().put("kind", "ping")) }
            } catch (_: IOException) { close() }
        }
        try {
            while (isActive) {
                val frame = io.receive()
                when (frame.text("kind")) {
                    "pong" -> Unit
                    "sync" -> {
                        val id = frame.getLong("id")
                        require(sync != null && mask != 0 && frame.getInt("scopes") == mask && id > 0 && exchange?.isActive != true)
                        exchange = launch {
                            val response = try { sync.accept(frame, mask) }
                                catch (ex: CancellationException) { throw ex }
                                catch (_: Exception) { JSONObject().put("error", "sync") }
                            ensureActive()
                            try {
                                io.send(response.put("id", id).put("kind", "synced").put("scopes", mask))
                                sync.delivered()
                            } catch (_: Exception) { close() }
                        }
                    }
                    "cancel" -> pending.remove(frame.getLong("id"))?.cancel()
                    "query" -> {
                        val id = frame.getLong("id")
                        val hash = frame.getString("hash")
                        require(id > 0 && !pending.containsKey(id) && pending.size < 8)
                        val job = launch(start = CoroutineStart.LAZY) {
                            val result = JSONObject().put("kind", "result").put("id", id).put("hash", hash)
                            try {
                                val site = sites[hash] ?: throw UserProblem("unsupported")
                                val opts = frame.optJSONObject("filters") ?: JSONObject()
                                val filters = opts.keys().asSequence().associateWith { opts.getString(it) }
                                val req = CatalogRequest(frame.getString("op"), frame.getString("value"), frame.getInt("page"), filters)
                                val page = withTimeout(22_000) { query(site, req) }
                                ensureActive()
                                result.put("data", page.wire(req.op == "detail", site, req.op == "search"))
                            } catch (_: TimeoutCancellationException) { result.put("error", "timeout") }
                            catch (ex: CancellationException) { throw ex }
                            catch (_: Exception) { result.put("error", "unsupported") }
                            ensureActive()
                            try {
                                io.send(result)
                            } catch (_: UserProblem) {
                                result.remove("data")
                                io.send(result.put("error", "large"))
                            } catch (_: IOException) { close() }
                        }
                        pending[id] = job
                        job.invokeOnCompletion { pending.remove(id, job) }
                        job.start()
                    }
                    else -> throw IOException("未知消息")
                }
            }
        } finally {
            close()
            heartbeat.cancel()
            exchange?.cancel()
            changed?.cancel()
            pending.values.forEach { it.cancel() }
        }
    }
    companion object {
        const val PORT = 41765
        fun discover(peer: Peer): String? = runCatching {
            DatagramSocket(PORT + 1).use { udp ->
                udp.soTimeout = 5500
                val packet = DatagramPacket(ByteArray(64), 64)
                udp.receive(packet)
                val ip = packet.address.hostAddress.orEmpty()
                if (localV4(ip) && String(packet.data, 0, packet.length, Charsets.US_ASCII) == "LGC1:" + peer.pin.take(16)) ip else null
            }
        }.getOrNull()
    }
}
