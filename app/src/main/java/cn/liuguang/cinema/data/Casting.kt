package cn.liuguang.cinema.data

import cn.liuguang.cinema.link.localV4
import java.net.*
import kotlinx.coroutines.*
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.RequestBody.Companion.toRequestBody
import org.xml.sax.Attributes
import org.xml.sax.helpers.DefaultHandler

data class Renderer(val name: String, val endpoint: String, val service: String)
object Casting {
    private const val service = "urn:schemas-upnp-org:service:AVTransport:"
    private val sender = Regex("/sender/[a-fA-F0-9]{36}")
    private val receiver = Regex("[a-fA-F0-9]{48}")
    fun address(raw: String): Boolean? = runCatching {
        val url = raw.toHttpUrl()
        if (!raw.web() || url.scheme != "http" || !localV4(url.host) || url.query != null) return null
        when {
            sender.matches(url.encodedPath) && url.fragment == null -> true
            url.encodedPath == "/" && receiver.matches(url.fragment.orEmpty()) -> false
            else -> null
        }
    }.getOrNull()
    private fun forHost(address: String, peer: String): Boolean = runCatching {
        val url = address.toHttpUrl()
        address.web() && localV4(peer) && url.host == peer && url.scheme == "http" && url.fragment == null
    }.getOrDefault(false)
    suspend fun search(): List<Renderer> = withContext(Dispatchers.IO) {
        val message = ("M-SEARCH * HTTP/1.1\r\nHOST: 239.255.255.250:1900\r\n" +
            "MAN: \"ssdp:discover\"\r\nMX: 2\r\nST: urn:schemas-upnp-org:device:MediaRenderer:1\r\n\r\n").toByteArray()
        val found = linkedSetOf<String>()
        DatagramSocket().use { socket ->
            socket.soTimeout = 320
            val multicast = InetAddress.getByName("239.255.255.250")
            socket.send(DatagramPacket(message,message.size,multicast,1900))
            val stop = System.nanoTime() + 2450000000
            while (isActive && System.nanoTime() < stop && found.size < 16) {
                val packet = DatagramPacket(ByteArray(8192),8192)
                try { socket.receive(packet) } catch (_: SocketTimeoutException) { continue }
                val peer = packet.address.hostAddress ?: continue
                val text = String(packet.data,0,packet.length,Charsets.US_ASCII)
                val location = text.lineSequence().firstOrNull { it.startsWith("location:",true) }?.substringAfter(':')?.trim() ?: continue
                if (forHost(location,peer)) found.add(location)
            }
        }
        found.map { url -> async {
            try {
                val data = Net.read(url, limit = 262144, timeoutSeconds = 4, follow = false)
                description(data.text(),url)
            } catch (ex: Exception) { if (ex is CancellationException) throw ex else null }
        } }.awaitAll().filterNotNull().distinctBy { it.endpoint }
    }
    fun description(xml: String, address: String): Renderer? {
        var name = ""
        var type = ""
        var path = ""
        var target: Renderer? = null
        var value = StringBuilder()
        val base = address.toHttpUrl()
        CatalogCodec.secureXml(xml,object: DefaultHandler() {
            override fun startElement(uri: String, local: String, tag: String, attrs: Attributes) {
                value.clear()
                if (tag.substringAfter(':') == "service") { type = ""; path = "" }
            }
            override fun characters(ch: CharArray,start: Int,length: Int) { if (value.length < 4096) value.append(ch,start,length) }
            override fun endElement(uri: String,local: String,tag: String) {
                val text = value.toString().trim()
                when (tag.substringAfter(':')) {
                    "friendlyName" -> if (name.isEmpty()) name = text.take(100)
                    "serviceType" -> type = text
                    "controlURL" -> path = text
                    "service" -> if (type in listOf(service+"1",service+"2",service+"3") && path.isNotEmpty()) {
                        val dest = base.resolve(path)
                        if (dest != null && dest.port == base.port && forHost(dest.toString(),base.host))
                            target = Renderer(name.ifBlank { base.host },dest.toString(),type)
                    }
                }
            }
        })
        return target
    }
    suspend fun control(renderer: Renderer, command: String, url: String = "", position: Long = 0) {
        val fields = when(command) {
            "SetAVTransportURI" -> {
                if (!url.web()) throw UserProblem("请选择 HTTP 媒体链接")
                "<CurrentURI>${url.replace("&","&amp;").replace("<","&lt;").replace(">","&gt;")}</CurrentURI><CurrentURIMetaData/>"
            }
            "Play" -> "<Speed>1</Speed>"
            "Seek" -> "<Unit>REL_TIME</Unit><Target>${if (position < 3600000) "00:" else ""}${formatTime(position)}</Target>"
            "Pause","Stop" -> ""
            else -> throw UserProblem("未知投屏操作")
        }
        val body = """<?xml version="1.0" encoding="utf-8"?>
            <s:Envelope xmlns:s="http://schemas.xmlsoap.org/soap/envelope/" s:encodingStyle="http://schemas.xmlsoap.org/soap/encoding/">
            <s:Body><u:$command xmlns:u="${renderer.service}"><InstanceID>0</InstanceID>$fields</u:$command></s:Body></s:Envelope>"""
        Net.read(renderer.endpoint,mapOf("SOAPAction" to "\"${renderer.service}#$command\""),262144,method = "POST",
            body = body.toRequestBody("text/xml; charset=utf-8".toMediaType()),timeoutSeconds = 7,follow = false)
    }
    suspend fun offer(code: String, url: String) {
        if (address(code) != true || !url.web()) throw UserProblem("请核对电脑的投屏链接")
        Net.read(code.replace("/sender/","/link/"),mapOf("X-Cast-Link" to "1"),limit = 65536,method = "POST",
            body = url.toRequestBody("text/plain".toMediaType()), follow = false)
    }
}
