package cn.liuguang.cinema.data

import org.json.JSONObject
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.InputStream
import java.net.Inet4Address
import java.net.InetAddress
import java.net.NetworkInterface
import java.net.ServerSocket
import java.net.Socket
import java.security.SecureRandom
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors

/**
 * Lightweight LAN HTTP server for TV-mode QR code pushing.
 * Phones on the same Wi-Fi/LAN scan the QR code and push TVBox repositories, config files,
 * direct video/live links, magnet links, or cloud-drive share links straight to the TV.
 */
class TvPushServer(
    private val preferredPort: Int = 9978,
    private val onPush: (PushItem) -> PushResult
) {
    data class PushItem(val type: String, val content: String, val name: String = "")
    data class PushResult(val ok: Boolean, val message: String)

    val token: String = randomToken()
    @Volatile private var server: ServerSocket? = null
    @Volatile private var running = false
    private val workers: ExecutorService = Executors.newCachedThreadPool { r ->
        Thread(r, "tv-push-worker").apply { isDaemon = true }
    }
    val port: Int get() = server?.localPort ?: 0

    @Synchronized fun start(bindLoopbackOnly: Boolean = false): Int {
        if (running) return port
        val bindAddr = if (bindLoopbackOnly) InetAddress.getByName("127.0.0.1") else InetAddress.getByName("0.0.0.0")
        val socket = try {
            ServerSocket(preferredPort, 16, bindAddr)
        } catch (_: IOException) {
            ServerSocket(0, 16, bindAddr)
        }
        server = socket
        running = true
        Thread({
            while (running) {
                val client = try { socket.accept() } catch (_: IOException) { break }
                workers.execute { handle(client) }
            }
        }, "tv-push-accept").apply { isDaemon = true }.start()
        return socket.localPort
    }

    @Synchronized fun stop() {
        running = false
        runCatching { server?.close() }
        server = null
        workers.shutdownNow()
    }

    fun urlFor(host: String): String = "http://$host:$port/?t=$token"

    companion object {
        private const val MAX_BODY = 512 * 1024
        private val alphabet = "ABCDEFGHJKLMNPQRSTUVWXYZ23456789"
        private val rng = SecureRandom()

        private fun randomToken(): String = buildString(8) {
            repeat(8) { append(alphabet[rng.nextInt(alphabet.length)]) }
        }

        /** Returns candidate private LAN IPv4 addresses sorted with Wi-Fi / Ethernet first. */
        fun lanAddresses(): List<String> {
            val out = mutableListOf<Pair<Int, String>>()
            val ifaces = runCatching { NetworkInterface.getNetworkInterfaces() }.getOrNull() ?: return emptyList()
            while (ifaces.hasMoreElements()) {
                val iface = ifaces.nextElement()
                val ok = runCatching { iface.isUp && !iface.isLoopback && !iface.isVirtual }.getOrDefault(false)
                if (!ok) continue
                val ifaceName = iface.name.orEmpty().lowercase()
                val baseRank = when {
                    ifaceName.startsWith("wlan") || ifaceName.startsWith("wifi") -> 0
                    ifaceName.startsWith("eth") || ifaceName.startsWith("en") -> 1
                    ifaceName.contains("tun") || ifaceName.contains("rmnet") || ifaceName.contains("ccmni") -> 4
                    else -> 2
                }
                val addrs = iface.inetAddresses
                while (addrs.hasMoreElements()) {
                    val addr = addrs.nextElement()
                    if (addr is Inet4Address && !addr.isLoopbackAddress && !addr.isLinkLocalAddress) {
                        val host = addr.hostAddress ?: continue
                        val privateRank = if (addr.isSiteLocalAddress) 0 else 2
                        out += (baseRank + privateRank) to host
                    }
                }
            }
            return out.sortedBy { it.first }.map { it.second }.distinct()
        }
    }

    private fun handle(socket: Socket) {
        socket.use { conn ->
            conn.soTimeout = 15_000
            val input = BufferedInputStream(conn.getInputStream())
            val output = BufferedOutputStream(conn.getOutputStream(), 16 * 1024)
            val requestLine = readLine(input) ?: return
            val parts = requestLine.split(' ')
            if (parts.size < 2) return
            val method = parts[0].uppercase()
            val fullPath = parts[1]
            val path = fullPath.substringBefore('?')
            val query = fullPath.substringAfter('?', "")
            var contentLength = 0
            while (true) {
                val line = readLine(input) ?: break
                if (line.isEmpty()) break
                val colon = line.indexOf(':')
                if (colon > 0 && line.substring(0, colon).trim().equals("Content-Length", ignoreCase = true)) {
                    contentLength = line.substring(colon + 1).trim().toIntOrNull()?.coerceIn(0, MAX_BODY + 1) ?: 0
                }
            }
            val queryToken = query.split('&').firstOrNull { it.startsWith("t=") }?.substringAfter('=') ?: ""
            when {
                method == "GET" && (path == "/" || path == "/index.html") -> {
                    if (queryToken != token) {
                        writeResponse(output, 403, "text/plain; charset=utf-8", "访问令牌无效，请重新扫描电视端二维码".toByteArray(Charsets.UTF_8))
                        return
                    }
                    writeResponse(output, 200, "text/html; charset=utf-8", htmlPage(token).toByteArray(Charsets.UTF_8))
                }
                method == "GET" && path == "/api/ping" -> {
                    writeJson(output, 200, JSONObject().put("ok", true))
                }
                method == "POST" && path == "/api/push" -> {
                    if (contentLength <= 0 || contentLength > MAX_BODY) {
                        writeJson(output, 413, JSONObject().put("ok", false).put("message", "内容为空或超过 512 KB 上限"))
                        return
                    }
                    val bodyBytes = readExact(input, contentLength)
                    val doc = runCatching { JSONObject(String(bodyBytes, Charsets.UTF_8)) }.getOrNull()
                    if (doc == null) {
                        writeJson(output, 400, JSONObject().put("ok", false).put("message", "请求格式无效"))
                        return
                    }
                    val bodyToken = doc.optString("token").ifBlank { queryToken }
                    if (bodyToken != token) {
                        writeJson(output, 403, JSONObject().put("ok", false).put("message", "会话已过期，请重新扫码"))
                        return
                    }
                    val type = doc.optString("type", "repo").trim().lowercase()
                    val content = doc.optString("content").trim()
                    val name = doc.optString("name").trim().take(80)
                    if (content.isBlank()) {
                        writeJson(output, 400, JSONObject().put("ok", false).put("message", "请先输入链接或选择配置文件"))
                        return
                    }
                    val result = runCatching { onPush(PushItem(type, content, name)) }
                        .getOrElse { PushResult(false, it.message ?: "电视端处理失败") }
                    writeJson(output, if (result.ok) 200 else 400,
                        JSONObject().put("ok", result.ok).put("message", result.message))
                }
                else -> writeResponse(output, 404, "text/plain; charset=utf-8", "Not Found".toByteArray(Charsets.UTF_8))
            }
        }
    }

    private fun readLine(input: InputStream): String? {
        val sb = StringBuilder()
        var b = input.read()
        if (b < 0) return null
        while (b >= 0) {
            if (b == '\n'.code) break
            if (b != '\r'.code) sb.append(b.toChar())
            if (sb.length > 8192) return null
            b = input.read()
        }
        return sb.toString()
    }

    private fun readExact(input: InputStream, count: Int): ByteArray {
        val out = ByteArrayOutputStream(count)
        val buf = ByteArray(8192)
        var left = count
        while (left > 0) {
            val n = input.read(buf, 0, minOf(buf.size, left))
            if (n <= 0) break
            out.write(buf, 0, n)
            left -= n
        }
        return out.toByteArray()
    }

    private fun writeJson(output: BufferedOutputStream, code: Int, json: JSONObject) {
        writeResponse(output, code, "application/json; charset=utf-8", json.toString().toByteArray(Charsets.UTF_8))
    }

    private fun writeResponse(output: BufferedOutputStream, code: Int, contentType: String, body: ByteArray) {
        val status = when (code) {
            200 -> "OK"
            400 -> "Bad Request"
            403 -> "Forbidden"
            404 -> "Not Found"
            413 -> "Payload Too Large"
            else -> "Error"
        }
        val headers = "HTTP/1.1 $code $status\r\n" +
            "Content-Type: $contentType\r\n" +
            "Content-Length: ${body.size}\r\n" +
            "Cache-Control: no-store\r\n" +
            "Connection: close\r\n\r\n"
        runCatching {
            output.write(headers.toByteArray(Charsets.ISO_8859_1))
            output.write(body)
            output.flush()
        }
    }

    private fun htmlPage(sessionToken: String): String = """<!DOCTYPE html>
<html lang="zh-CN">
<head>
<meta charset="utf-8">
<meta name="viewport" content="width=device-width,initial-scale=1,maximum-scale=1">
<title>流光影院 · 电视端扫码推送</title>
<style>
:root{color-scheme:dark;--bg:#0c1118;--card:#151d28;--line:rgba(255,255,255,.12);--text:#f3f6fb;--muted:#97a5b9;--accent:#5bb8ff;--ok:#4cd98b;--err:#ff6b72}
*{box-sizing:border-box;font-family:-apple-system,BlinkMacSystemFont,"Segoe UI","PingFang SC",sans-serif}
body{margin:0;min-height:100vh;background:radial-gradient(circle at top,#18283e,var(--bg) 60%);color:var(--text);padding:18px 14px 40px}
.wrap{max-width:520px;margin:0 auto}
.head{display:flex;align-items:center;gap:10px;margin-bottom:16px}
.dot{width:12px;height:12px;border-radius:50%;background:var(--accent);box-shadow:0 0 12px var(--accent)}
h1{font-size:20px;margin:0;font-weight:700}
.sub{color:var(--muted);font-size:13px;margin:4px 0 16px;line-height:1.5}
.tabs{display:grid;grid-template-columns:repeat(3,1fr);gap:8px;margin-bottom:14px}
.tab{border:1px solid var(--line);background:rgba(255,255,255,.04);color:var(--muted);padding:10px 6px;border-radius:12px;font-size:13px;font-weight:600;cursor:pointer}
.tab.on{background:var(--accent);color:#06131f;border-color:transparent}
.card{background:var(--card);border:1px solid var(--line);border-radius:16px;padding:16px;box-shadow:0 12px 32px rgba(0,0,0,.35)}
label{display:block;font-size:13px;color:var(--muted);margin:0 0 6px}
input,textarea{width:100%;background:#0d131c;color:var(--text);border:1px solid var(--line);border-radius:12px;padding:11px 12px;font-size:15px;outline:none}
input:focus,textarea:focus{border-color:var(--accent)}
textarea{min-height:118px;resize:vertical;line-height:1.5}
.gap{height:12px}
.btn{width:100%;margin-top:14px;padding:13px;border:none;border-radius:12px;background:var(--accent);color:#06131f;font-size:15px;font-weight:700;cursor:pointer}
.btn:disabled{opacity:.5}
.msg{margin-top:12px;padding:10px 12px;border-radius:10px;font-size:13px;display:none;line-height:1.45}
.msg.ok{display:block;background:rgba(76,217,139,.14);color:var(--ok);border:1px solid rgba(76,217,139,.35)}
.msg.err{display:block;background:rgba(255,107,114,.14);color:var(--err);border:1px solid rgba(255,107,114,.35)}
.pane{display:none}.pane.on{display:block}
.filebox{border:1.5px dashed var(--line);border-radius:12px;padding:18px;text-align:center;color:var(--muted);font-size:13px}
</style>
</head>
<body>
<div class="wrap">
  <div class="head"><span class="dot"></span><h1>流光影院 · 扫码推送</h1></div>
  <div class="sub">在同一局域网内，将仓库订阅、直播源、视频直链、磁力链接或网盘分享一键推送到电视端。</div>
  <div class="tabs">
    <button class="tab on" data-t="repo" onclick="pick('repo')">推送仓库</button>
    <button class="tab" data-t="media" onclick="pick('media')">视频 / 磁力</button>
    <button class="tab" data-t="file" onclick="pick('file')">本地配置</button>
  </div>
  <div class="card">
    <div id="p-repo" class="pane on">
      <label>仓库订阅链接（支持多行批量或粘贴 JSON/TXT 配置）</label>
      <textarea id="repo-text" placeholder="https://... 或粘贴 TVBox 配置文本"></textarea>
      <div class="gap"></div>
      <label>备注名称（选填）</label>
      <input id="repo-name" placeholder="例如：家庭常用源">
      <button class="btn" onclick="send('repo')">推送并导入到电视</button>
    </div>
    <div id="p-media" class="pane">
      <label>媒体链接 / 磁力链接 / 网盘分享链接</label>
      <textarea id="media-text" placeholder="支持 http/https/rtsp/rtmp、magnet:?、thunder:// 及阿里云盘/夸克/UC/百度分享链接"></textarea>
      <div class="gap"></div>
      <label>片名（选填）</label>
      <input id="media-name" placeholder="选填，自动识别文件名">
      <button class="btn" onclick="send('media')">推送到电视播放</button>
    </div>
    <div id="p-file" class="pane">
      <label>选择本地 .json / .txt / .m3u 配置文件（最大 512 KB）</label>
      <div class="filebox">
        <input id="file-in" type="file" accept=".json,.txt,.m3u,.m3u8,application/json,text/plain">
      </div>
      <div class="gap"></div>
      <label>仓库名称（选填）</label>
      <input id="file-name" placeholder="默认使用文件名">
      <button class="btn" onclick="sendFile()">上传并导入到电视</button>
    </div>
    <div id="msg" class="msg"></div>
  </div>
</div>
<script>
const TOKEN="$sessionToken";
function pick(t){
  document.querySelectorAll('.tab').forEach(b=>b.classList.toggle('on',b.dataset.t===t));
  document.querySelectorAll('.pane').forEach(p=>p.classList.toggle('on',p.id==='p-'+t));
  show('','');
}
function show(cls,txt){
  const el=document.getElementById('msg');
  el.className='msg'+(cls?' '+cls:'');
  el.textContent=txt;
}
async function postPush(type,content,name){
  show('','');
  try{
    const r=await fetch('/api/push?t='+encodeURIComponent(TOKEN),{
      method:'POST',headers:{'Content-Type':'application/json'},
      body:JSON.stringify({token:TOKEN,type,content,name})
    });
    const d=await r.json();
    show(d.ok?'ok':'err',d.message||(d.ok?'已推送到电视':'推送失败'));
    if(d.ok){
      if(type==='repo') document.getElementById('repo-text').value='';
      if(type==='media') document.getElementById('media-text').value='';
    }
  }catch(e){show('err','网络通信失败，请确认手机与电视连接在同一局域网');}
}
function send(type){
  const content=document.getElementById(type+'-text').value.trim();
  const name=document.getElementById(type+'-name').value.trim();
  if(!content){show('err','请先输入内容');return;}
  postPush(type,content,name);
}
function sendFile(){
  const f=document.getElementById('file-in').files[0];
  if(!f){show('err','请先选择配置文件');return;}
  if(f.size>512*1024){show('err','文件超过 512 KB 限制');return;}
  const r=new FileReader();
  r.onload=()=>postPush('file',String(r.result||''),document.getElementById('file-name').value.trim()||f.name);
  r.onerror=()=>show('err','读取文件失败');
  r.readAsText(f,'utf-8');
}
</script>
</body>
</html>"""
}
