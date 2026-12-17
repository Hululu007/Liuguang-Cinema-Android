package cn.liuguang.cinema

import android.content.ContextWrapper
import android.os.Build
import android.os.Bundle
import androidx.test.platform.app.InstrumentationRegistry
import cn.liuguang.cinema.catalog.*
import cn.liuguang.cinema.data.*
import java.io.File
import kotlinx.coroutines.*
import org.junit.Assume.assumeTrue
import org.junit.Test
import okhttp3.HttpUrl.Companion.toHttpUrl

/** Unattended only with an explicit fixture list and explicit permission to test the publishers' components.
 * No titles, URLs, exception text, initialization data or one-use addresses are emitted. */
class LiveDirectoryDeviceTest {
    private val runner = InstrumentationRegistry.getInstrumentation()
    private val args = InstrumentationRegistry.getArguments()
    private fun log(value: String) = runner.sendStatus(0,Bundle().apply { putString("stream","\nQA $value\n") })
    private fun cause(e: Throwable): String = when (e) {
        is TimeoutCancellationException -> "timeout"
        is CancellationException -> throw e
        is UserProblem -> {
            val problem = e.message.orEmpty()
            DirectoryFault.entries.find { it.text == problem }?.name ?: when {
                "不符" in problem || "不一致" in problem -> "DIGEST"
                "摘要格式" in problem -> "DECLARATION"
                "移除" in problem -> "GONE"
                "公开网站" in problem -> "SCOPE"
                "已变更" in problem -> "REDIRECT"
                "重新授权" in problem -> "LOGIN"
                "频繁" in problem -> "THROTTLED"
                "HTTP" in problem && "HTTPS" !in problem -> "HTTP"
                "过大" in problem -> "LARGE"
                "地址没有返回脚本" in problem -> "FORMAT"
                "HTTPS" in problem -> "TLS"
                "目录组件已中断" in problem || "已停止" in problem -> "DISCONNECTED"
                "额外的脚本" in problem -> "MODULE"
                "网页规则" in problem -> "RULE"
                "脚本格式" in problem -> "SYNTAX"
                "目录以外" in problem -> "METHOD"
                "WebView" in problem -> "RUNTIME"
                "站点未能读取此目录" in problem -> "GUEST"
                "未提供" in problem -> "NO_OPERATION"
                "未及时" in problem -> "TIMEOUT"
                "没有返回可用目录" in problem || "没有读取到" in problem -> "EMPTY"
                "官方页面验证" in problem -> "VERIFY"
                "响应超时" in problem -> "TIMEOUT"
                "限制访问" in problem -> "LIMITED"
                "组件" in problem -> "ARCHIVE"
                "目录进程" in problem -> "PROCESS"
                "切换站点" in problem -> "UNAVAILABLE"
                "JAR" in problem -> "PACKAGE"
                "没有读取" in problem || "空" in problem -> "EMPTY"
                "片单" in problem -> "LIST"
                "未授权" in problem -> "GRANT"
                "作品" in problem -> "DETAIL"
                else -> "SERVICE"
            }
        }
        else -> e.javaClass.simpleName.takeIf { it.matches(Regex("[a-zA-Z]{1,44}")) } ?: "failure"
    }

    private suspend fun decode(item: Playback): String = withContext(Dispatchers.Main) {
        check(item.publicOnly && Net.isPublicWeb(item.episode.url))
        val images = android.media.ImageReader.newInstance(1280,720,android.graphics.ImageFormat.PRIVATE,3)
        images.setOnImageAvailableListener({ frame -> runCatching { frame.acquireLatestImage()?.close() } },null)
        val media = cn.liuguang.cinema.player.MediaNetwork.source(item)
        val player = androidx.media3.exoplayer.ExoPlayer.Builder(runner.targetContext)
            .setMediaSourceFactory(androidx.media3.exoplayer.source.DefaultMediaSourceFactory(media)).build()
        try {
            player.volume = 0f
            player.setVideoSurface(images.surface)
            player.setMediaItem(androidx.media3.common.MediaItem.fromUri(item.episode.url))
            player.prepare()
            player.play()
            withTimeoutOrNull(17000L) {
                while (player.playerError == null && player.currentPosition < 1500L) delay(150)
            }
            " position=${player.currentPosition} video=${player.videoDecoderCounters?.renderedOutputBufferCount ?: 0}" +
                " audio=${player.audioDecoderCounters?.renderedOutputBufferCount ?: 0} mediaError=${player.playerError?.errorCode ?: 0}"
        } finally { player.release(); images.close() }
    }

    private suspend fun describe(label: String, address: String, site: Site) {
        if (!Net.isPublicWeb(address) && !Net.sameRepositoryFile(site,address)) {
            log("metadata $label not-public web=${address.web()} default=${if(address.web()) address.toHttpUrl().run { port==okhttp3.HttpUrl.defaultPort(scheme) } else false} sameHost=${site.source.label()==address.label()}")
            return
        }
        try {
            val raw = Net.repositoryFile(site,address,3*1024*1024)
                .catalogText(4*1024*1024)
            val flags = listOf("var rule","const rule","let rule","__jsEvalReturn","drpy","export default","homeContent","homeVod",
                "home(","__jsEvalReturn","function home","function search","import ","Spider(","class Spider","getName(","self.host",
                "requests.","js:","pdfa(","new Spider","base64","local.","req(","require(","fetch(","cheerio",
                "首页","分类url","分类","数组","搜索url","播放列表","站点","/provide/vod","/api.php","api","url","host","type_id","filter",
                ":function", "class_name", "一级","二级","搜索","推荐","全局","动态","headers","cookie","eval(","lxml","Crypto.","from Crypto","from base","BeautifulSoup","bs4","from urllib","import json","import re","import sys","import requests","import time","import random","from datetime","import base64","import hashlib","import os","import gzip","import uuid","import threading","import hmac","import math","import string","import socket","douyu","huya","bilibili","douyin","xiaohongshu","let rule","模板.","模板:", "首图", "海螺", "mxpro",
                "muban","getMubans","lazy:","getProxyUrl","getHtml","getCookie","buildUrl","searchUrl","request(","getItem(","String.prototype","pq(","proxy_rule","urljoin","rc(","pdfh(","jsp.","setResult","require(","fetch_params","CryptoJS","$." ,"rule.").distinct().filter { it in raw }
            if (raw.contains("var rule") || raw.contains("let rule") || raw.contains("const rule")) {
                val fields = listOf("一级","二级","推荐","搜索","title","tabs","lists","class_parse","class_name","detailUrl","hostJs","模板","脚本").mapNotNull { field ->
                    val match = Regex("""["']?$field["']?\s*:\s*""").find(raw) ?: return@mapNotNull null
                    val value = raw.substring(match.range.last+1).trimStart().take(80)
                    val kind = when {
                        value.startsWith("{") -> "object"
                        value.startsWith("[") -> "array"
                        value.startsWith("function") -> "function"
                        value.drop(1).startsWith("js:") -> "js"
                        value.drop(1).startsWith("*") -> "direct"
                        else -> "value"
                    }
                    field+"-"+kind
                }
                log("rule $label fields=$fields")
            }
            if (raw.contains("class Spider")) {
                val names = listOf("random.","md5","sha256","sha1","uuid4","uuid1","os.path","os.remove","os.environ","os.system","os.urandom",
                    "sys.path","sys.version","time.time","time.localtime","time.sleep","requests.Session","requests.get","requests.post","import requests","self.fetch","self.req",
                    "open(",".hexdigest(","from urllib","def init(","def homeContent(","ThreadPoolExecutor","getCache(","setCache(","b64decode","AES","socket","subprocess")
                log("python $label fields=${names.filter { it in raw }}")
            }
            log("metadata $label bytes=${raw.length} type=${when(raw.firstOrNull()) { '{'->"json"; '<'->"html";else->"body" }} flags=${flags.joinToString(",")}")
        } catch (e: Exception) { log("metadata $label status=${cause(e)}") }
    }

    private suspend fun probeBili(site: Site) {
        val directory = BiliDirectory { url,headers ->
            val raw = Net.read(url,headers,publicOnly=true,follow=false).catalogText()
            if (url.contains("/wbi/search/type?")) {
                val reply = org.json.JSONObject(raw)
                val data = reply.optJSONObject("data")
                log("web code=${reply.optInt("code")} pages=${data?.optInt("numPages")} " +
                    "results=${data?.optJSONArray("result")?.length()} verify=${data?.has("v_voucher")}")
            }
            raw
        }
        try { directory.query(site,CatalogRequest("search","三体")) } catch (e: Exception) { log("probe=${cause(e)}") }
    }

    @Test fun publicCatalogs() {
        assumeTrue(args.getString("checkCatalogs")=="1")
        val app = runner.targetContext
        check(BuildConfig.DEBUG && Build.HARDWARE == "ranchu" && app.packageName.endsWith(".debug"))
        val input = File(app.cacheDir,"qa-configs.txt")
        val urls = try { input.readLines().map(String::trim).filter(String::isNotEmpty) } finally { input.delete() }
        // The explicit fixture list contains a custom port. Validate its origin and
        // all resolved addresses separately, then use the normal manual-import path.
        check(urls.size in 1..12 && urls.all { it.web() && Net.publicTarget(it.toHttpUrl().newBuilder()
            .port(okhttp3.HttpUrl.defaultPort(it.toHttpUrl().scheme)).build()) })
        val scratch = File(app.cacheDir,"qa-live-directories")
        val context = object : ContextWrapper(app) { override fun getNoBackupFilesDir() = scratch }
        val dns = Net.lookup.provider
        val allowCode = args.getString("reviewedOnline") == "1"
        val limit = args.getString("limit")?.toIntOrNull()?.coerceIn(1,500) ?: 1
        val offset = args.getString("offset")?.toIntOrNull()?.coerceAtLeast(0) ?: 0
        val deep = args.getString("details") == "1"
        try {
            args.getString("dns")?.let { Net.lookup.configure(it) }
            runBlocking {
                withContext(Dispatchers.IO) {
                    urls.forEach { url ->
                        val addresses = Net.lookup.lookup(url.toHttpUrl().host)
                        check(addresses.isNotEmpty() && addresses.all(Net::publicAddress))
                    }
                }
                val vault = Vault(context)
                val source = Catalog(context,vault)
                source.load()
                if (args.getString("refresh") == "1" || source.entries.value.map { it.origin }.toSet() != urls.toSet())
                    source.importAddresses(urls)
                val origins = mutableSetOf<String>()
                for ((idx,url) in urls.withIndex()) {
                    if (args.getString("index")?.toIntOrNull()?.let { it != idx+1 } == true) continue
                    val repo = source.entries.value.find { it.origin == url }
                    val id = idx+1
                    if (repo == null) { log("input=$id unavailable"); continue }
                    val groups = source.pending(listOf(repo))
                    log("input=$id total=${repo.sites.size} builtin=${repo.sites.count { it.builtIn }} pending=${groups.size}")
                    if (args.getString("addressShape") == "1") {
                        for ((position,site) in repo.sites.withIndex()) {
                            if (!site.script && site.api.lowercase() !in setOf("csp_hbpqcat","csp_hbcms10cat")) continue
                            val addrs = site.scriptSource?.addresses ?: listOfNotNull(site.ext as? String)
                            for (raw in addrs) {
                                val target=raw.substringBefore(';')
                                if (!target.web() || Net.isPublicWeb(target)) continue
                                val u=target.toHttpUrl()
                                fun same(root:String)=root.web() && root.toHttpUrl().let { it.host==u.host && it.port==u.port && it.scheme==u.scheme }
                                log("shape $id.$position root=${same(repo.origin)} base=${same(repo.base)} jar=${same(site.jar.substringBefore(';'))} " +
                                    "secure=${u.isHttps} high=${u.port>1023} defaultSafe=${Net.publicTarget(u.newBuilder().port(okhttp3.HttpUrl.defaultPort(u.scheme)).build())}")
                            }
                        }
                        continue
                    }
                    if (args.getString("describeScripts") == "1") {
                        for ((position,site) in repo.sites.withIndex()) {
                            if (site.script && origins.add(site.api)) describe("$id.$position-api",site.api,site)
                            if (site.script || site.api.lowercase() in setOf("csp_hbpqcat","csp_hbcms10cat")) {
                                val text = site.ext as? String ?: continue
                                if (origins.add(text)) describe("$id.$position-ext",text,site)
                            }
                        }
                        continue
                    }
                    if (allowCode) for (group in groups) {
                        try {
                            if (group.first.script) {
                                if (args.getString("scripts") != "1") continue
                            } else check(DirectoryPackage.parse(group.first.jar).digest.isNotEmpty())
                            val hash = source.review(group.first)
                            source.trust(group.first,hash)
                            check(group.sites.all(source::authorized))
                            log("input=$id verified=${group.count}")
                        } catch (e: Exception) { log("input=$id check=${cause(e)} size=${group.count}") }
                    }
                    val rows = repo.sites.withIndex().filter {
                        when (args.getString("scope")) {
                            "scripts" -> it.value.script
                            "bili" -> it.value.bili
                            "builtIn" -> it.value.builtIn
                            "dynamic" -> it.value.requiresDirectory
                            "list" -> it.value.curated
                            else -> true
                        }
                    }.drop(offset).take(limit)
                    log("input=$id candidates=${rows.size}")
                    for ((position,site) in rows) {
                        val cat = when { site.curated -> "list"; site.bili -> "bili"; site.script -> "script"; site.builtIn -> "native"
                            site.isSpider -> "component"; else -> "other" }
                        if (site.bili && args.getString("probeWeb") == "1") probeBili(site)
                        val label = "$id.$position $cat"
                        if (!source.authorized(site)) { log("row=$label not-ready"); continue }
                        suspend fun read(q:CatalogRequest):CatalogPage = withTimeout(23000) { source.query(site,q,linked=true) }
                        val report = StringBuilder("row=$label")
                        var sample: Film? = null
                        try {
                            val home = read(CatalogRequest("home"))
                            report.append(" home=${home.films.size} categories=${home.categories.size}")
                            sample = home.films.firstOrNull()
                            if (site.script && sample!=null) {
                                val value=sample.id
                                report.append(" idType=${when { value.mediaUrl()->"media"; value.web()->"web"; value.startsWith('{')->"object"; value.startsWith('/') -> "path";value.all(Char::isDigit)->"numeric";else->"other" }}")
                                report.append(" length=${value.length} markers=${listOf('$','#','@','|','?','&').filter { it in value }.joinToString("")}")
                            }
                            if (deep && home.categories.isNotEmpty()) {
                                val page = read(CatalogRequest("category",home.categories.first().id))
                                report.append(" list=${page.films.size}")
                                if (sample == null) sample = page.films.firstOrNull()
                            }
                        } catch (e: Exception) { report.append(" loadError=${cause(e)}") }
                        if (deep && site.searchable && !site.curated) try {
                            val result = read(CatalogRequest("search","三体"))
                            report.append(" search=${result.films.size}")
                            if (sample == null) sample = result.films.firstOrNull()
                        } catch (e: Exception) { report.append(" searchError=${cause(e)}") }
                        if (deep && sample != null) try {
                            val detail = read(CatalogRequest("detail",sample.id))
                            report.append(" detail=${detail.films.size} episodes=${detail.films.sumOf { f->f.lines.sumOf { it.episodes.size } }}")
                            if (args.getString("publicPlay") == "1" && site.bili && detail.films.first().lines.isNotEmpty()) {
                                try {
                                    val stream = source.preparePlayback(Playback(detail.films.first()))
                                    report.append(" resolved=${stream.stream.isNotEmpty() && stream.publicOnly}")
                                    if (args.getString("decode") == "1") report.append(decode(stream))
                                } catch (e: Exception) { report.append(" resolveError=${cause(e)}") }
                            }
                        } catch (e: Exception) { report.append(" detailError=${cause(e)}") }
                        log(report.toString())
                        delay(350)
                    }
                }
                vault.flush()
                val reader = Catalog(context,Vault(context))
                reader.load()
                check(reader.sites().map { it.hash } == source.sites().map { it.hash })
                check(reader.sites().count(reader::authorized) == source.sites().count(source::authorized))
                log("restored=${reader.sites().size} enabled=${reader.sites().count(reader::authorized)}")
            }
        } finally {
            Net.lookup.configure(dns)
            if (args.getString("keepCache") != "1") scratch.deleteRecursively()
        }
    }
}
