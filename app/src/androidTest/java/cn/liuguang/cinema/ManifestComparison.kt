package cn.liuguang.cinema

import android.content.Context
import android.os.Build
import cn.liuguang.cinema.data.Site
import cn.liuguang.cinema.data.SubscriptionBranches
import cn.liuguang.cinema.data.hex
import cn.liuguang.cinema.data.web
import java.io.DataInputStream
import java.io.File
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout

/** Standalone AVD inspection only. The one-time key and private receipts never
 * enter instrumentation arguments, application settings or test output. */
internal object ManifestComparison {
    private const val WIDTH = 9
    private const val LIMIT = 4096
    private val blank = Site("","","",0,"")

    private fun row(site: Site, mac: Mac): List<String> {
        // The production digest owns all string, object and number encoding.
        val parts = listOf(site,blank.copy(source=site.source),blank.copy(key=site.key),
            blank.copy(type=site.type),blank.copy(api=site.api),blank.copy(jar=site.jar,declaredJarAddress=site.declaredJarAddress),
            blank.copy(playUrl=site.playUrl),blank.copy(ext=site.ext),blank.copy(header=site.header))
        return parts.mapIndexed { i,value ->
            mac.doFinal("$i:${value.linkHash}".toByteArray()).copyOf(16).hex()
        }
    }

    fun inspect(app: Context, nonce: String, emit: (String) -> Unit) {
        check(BuildConfig.DEBUG && Build.HARDWARE == "ranchu" &&
            app.packageName == "cn.liuguang.cinema.sitelinkqa.debug" && inventoryGuest(app.packageName))
        check(nonce.matches(Regex("[0-9a-f]{32}")))
        val file = File(app.cacheDir,"qa-manifest-$nonce.bin")
        val secret = ByteArray(32)
        try {
            val (address,windows) = DataInputStream(file.inputStream().buffered()).use { input ->
                check(file.length() in 45L..1048576L && file.delete())
                check(input.readInt() == 0x4c474d31)
                input.readFully(secret)
                val length = input.readInt().also { check(it in 1..16384) }
                val origin = ByteArray(length).also { input.readFully(it) }.decodeToString(throwOnInvalidSequence=true)
                check(origin.length <= 4096 && origin.web())
                val count = input.readInt().also { check(it in 0..LIMIT) }
                val result = List(count) { List(WIDTH) { ByteArray(16).also { input.readFully(it) }.hex() } }
                check(input.read() == -1)
                origin to result
            }
            val batch = runBlocking {
                withTimeout(150_000L) { SubscriptionBranches.read(listOf(address),null,"",emptyMap()) }
            }
            val sites = batch.entries.flatMap { it.sites }
            check(sites.size <= LIMIT)
            val mac = Mac.getInstance("HmacSHA256").apply { init(SecretKeySpec(secret,algorithm)) }
            secret.fill(0)
            val android = sites.map { row(it,mac) }
            val pairs = compare(android,windows)
            emit("counts ${android.size} ${windows.size} ${batch.failed}")
            pairs.chunked(28).forEach { chunk ->
                emit("rows "+chunk.joinToString(";") { pair ->
                    val parts = pair.split(',')
                    val site = sites.getOrNull(parts[0].toInt())
                    val mask = parts[2].toInt()
                    val shape = when {
                        site == null -> 0
                        mask and 8 != 0 -> shape(cn.liuguang.cinema.data.linkAddress(site.api))
                        mask and 16 != 0 -> shape(site.linkJar)
                        else -> 0
                    }
                    "$pair,$shape"
                })
            }
            emit("complete ${pairs.size}")
        } finally {
            secret.fill(0)
            check(!file.exists() || file.delete())
        }
    }

    // Closed flags for a differing endpoint only. Nothing from the network,
    // including individual parameter names or byte lengths, is logged.
    internal fun shape(raw: String): Int {
        val value = raw.substringBefore(';')
        val uri = runCatching { java.net.URI(value) }.getOrNull()
        val authority = uri?.rawAuthority.orEmpty()
        var flags = if (raw.isBlank()) 1 else 0
        if (value.web()) flags = flags or 2
        if ("xn--" in authority) flags = flags or 4
        if (authority.any { it.code > 127 }) flags = flags or 8
        if (uri?.rawPath.isNullOrEmpty()) flags = flags or 16
        if ('%' in value) flags = flags or 32
        if ('?' in value) flags = flags or 64
        if (';' in raw) flags = flags or 128
        if (value.any(Char::isWhitespace)) flags = flags or 256
        if (uri?.rawPath.orEmpty().any { it.code > 127 }) flags = flags or 512
        if (value.startsWith('/') || value.startsWith('.')) flags = flags or 1024
        if (value.startsWith("csp_",true)) flags = flags or 2048
        if (unreserved.containsMatchIn(value)) flags = flags or 4096
        if (value != cn.liuguang.cinema.data.linkAddress(value)) flags = flags or 8192
        if ((uri?.port ?: -1) >= 0) flags = flags or 16384
        if ('{' in value || '}' in value) flags = flags or 32768
        return flags
    }
    private val unreserved = Regex("(?i)%(?:2[de]|3[0-9]|[46][1-f]|[57][0-9a]|5f|7e)")

    // First consume identical rows as a multiset. Pair the remainder by
    // unique stable fields only. Equal ordinals are a diagnostic fallback
    // and never grant an identity, capability or execution permission.
    internal fun compare(android: List<List<String>>, windows: List<List<String>>): List<String> {
        val left = android.indices.toMutableSet()
        val right = windows.indices.toMutableSet()
        val result = mutableListOf<String>()
        fun pair(a: Int, w: Int, method: Int) {
            check(left.remove(a) && right.remove(w))
            val mask = (1 until WIDTH).fold(0) { bits,i ->
                if (android[a][i] == windows[w][i]) bits else bits or (1 shl (i-1))
            }
            check((mask == 0) == (android[a][0] == windows[w][0]))
            result.add("$a,$w,$mask,$method")
        }
        val exact = windows.indices.groupBy { windows[it][0] }.mapValues { ArrayDeque(it.value) }
        for (a in android.indices) exact[android[a][0]]?.removeFirstOrNull()?.let { pair(a,it,0) }
        fun unique(method: Int, fields: (List<String>) -> String) {
            val aa = left.groupBy { fields(android[it]) }
            val ww = right.groupBy { fields(windows[it]) }
            for ((key,ids) in aa) {
                val a = ids.singleOrNull() ?: continue
                val w = ww[key]?.singleOrNull() ?: continue
                pair(a,w,method)
            }
        }
        unique(1) { it[1]+it[2] } // same source and key
        unique(2) { it[2]+it[4] } // same key and API
        unique(3) { it[1]+it[4] } // same source and API
        for (a in left.intersect(right)) pair(a,a,4)
        left.forEach { result.add("$it,-1,0,5") }
        right.forEach { result.add("-1,$it,0,5") }
        return result
    }
}
