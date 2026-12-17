package cn.liuguang.cinema.data

import java.io.File
import java.io.IOException
import java.io.RandomAccessFile
import java.security.MessageDigest
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.*
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

internal data class UpdateProgress(val route: String, val saved: Long, val total: Long, val bytesPerSecond: Long)

/** Committed blocks survive rotation, cancellation and process death. The bitmap is a resume
 * hint only. No part can enter the provider's directory until the entire file is verified. */
internal class UpdateTransfer(
    private val cache: File, private val http: UpdateHttp,
    private val verifyPackage: (File,UpdateOffer) -> Unit
) {
    private val work = File(cache,"release-work")
    private val ready = File(cache,"release-apk")

    suspend fun download(offer: UpdateOffer, directOnly: Boolean, connections: Int,
                         report: (UpdateProgress) -> Unit): File = withContext(Dispatchers.IO) {
        lock.withLock {
            require(offer.sha256.isNotBlank())
            val output = File(ready,offer.fileName)
            val stage = File(work,offer.sha256+".apk")
            val map = File(work,offer.sha256+".map")
            val single = File(work,offer.sha256+".full.apk")
            work.mkdirs()
            ready.mkdirs()
            work.listFiles()?.filter { it.name.matches(workFile) && it != stage && it != map }?.forEach { it.delete() }
            ready.listFiles()?.filter { it != output && it.name.matches(readyFile) }?.forEach { it.delete() }
            val meter = Meter(report)
            if (output.isFile && matches(output,offer)) {
                verifyPackage(output,offer)
                return@withLock output
            }
            output.delete()
            if (!stage.isFile && offer.size > 0 && work.usableSpace < offer.size + 4 * MIB)
                throw UserProblem("空间不足，请腾出空间再下载")
            meter.reset(if (directOnly) "连接 GitHub" else "正在优选下载线路",offer.size)
            val routes = UpdateRoutes(http).rank(offer,directOnly)
            val exact = offer.size.takeIf { it>0 } ?: routes.firstOrNull { it.rangeSize>0 }?.rangeSize ?: 0L
            val ranged = routes.filter { it.rangeSize == exact && exact>0 }
            var fallback = false
            if (ranged.isNotEmpty() && exact >= BLOCK) {
                val complete = try {
                    segments(stage,map,exact,ranged,connections.coerceIn(1,3),meter)
                    true
                } catch (_: IOException) { ensureActive(); false }
                if (complete) {
                    meter.reset("核对安装包",exact,exact)
                    if (matches(stage,offer)) {
                        val file = publish(stage,output,offer)
                        map.delete()
                        return@withLock file
                    }
                    // Do not combine a failed mirror payload with a later trusted response.
                    stage.delete(); map.delete()
                    fallback = true
                }
            }

            // A server may ignore Range, or stop serving it mid-download. Keep the block map
            // separate from a sequential attempt; interrupted sequential bytes are never resumed.
            try {
                if (!fallback) for (route in routes) {
                    ensureActive()
                    val ok = try {
                        full(single,offer,route,meter)
                        meter.reset("核对安装包",single.length(),single.length())
                        matches(single,offer)
                    } catch (_: IOException) { ensureActive(); continue }
                    catch (_: UserProblem) { continue }
                    if (!ok) {
                        if (!route.mirror) throw UserProblem("官方安装包校验失败，已停止安装")
                        fallback = true
                        break
                    }
                    val file = publish(single,output,offer)
                    stage.delete(); map.delete()
                    return@withLock file
                }
                if (fallback) {
                    val direct = UpdateRoutes.direct(offer).copy(title="校验未通过，改用 GitHub 直连")
                    full(single,offer,direct,meter)
                    meter.reset("核对安装包",single.length(),single.length())
                    if (!matches(single,offer)) throw UserProblem("官方安装包校验失败，已停止安装")
                    val file = publish(single,output,offer)
                    stage.delete(); map.delete()
                    return@withLock file
                }
                throw UserProblem("下载线路暂时不可用，已完成的分段会保留")
            } finally { single.delete() }
        }
    }

    private fun publish(file: File, output: File, offer: UpdateOffer): File {
        try { verifyPackage(file,offer) }
        catch (e: Exception) { file.delete(); throw e }
        if (!file.renameTo(output)) throw UserProblem("无法保存更新，请检查剩余空间")
        return output
    }

    private suspend fun segments(file: File, map: File, size: Long, routes: List<UpdateRoute>,
                                 workers: Int, meter: Meter) {
        val count = ((size+BLOCK-1)/BLOCK).toInt()
        val active = routes.take(3).toMutableList()
        routes.firstOrNull { !it.mirror && it !in active }?.let { active.add(it) }
        RandomAccessFile(file,"rw").use { bytes ->
            RandomAccessFile(map,"rw").use { marks ->
                if (bytes.length()!=size || marks.length()!=count.toLong()) {
                    marks.setLength(0)
                    bytes.setLength(size)
                    marks.setLength(count.toLong())
                }
                val states = ByteArray(count)
                marks.readFully(states)
                val pending = states.indices.filter { states[it] != 1.toByte() }
                val remaining = pending.sumOf { minOf(BLOCK,size-it*BLOCK) }
                meter.reset(if (remaining < size) "继续下载" else active.first().title,size,size-remaining)
                val next = AtomicInteger()
                coroutineScope {
                    repeat(minOf(workers,pending.size)) { worker ->
                        launch(Dispatchers.IO) {
                            while (isActive) {
                                val index = pending.getOrNull(next.getAndIncrement()) ?: break
                                val start = index*BLOCK
                                val range = start until minOf(start+BLOCK,size)
                                val length = range.last-start+1
                                var done = false
                                for (attempt in 0 until active.size*2) {
                                    ensureActive()
                                    val route = active[(worker % minOf(2,active.size)+attempt) % active.size]
                                    val block = try {
                                        http.get(route.url,range) { response ->
                                            UpdateRoutes.range(response,range,size)
                                            val source = response.body!!.source()
                                            val data = source.readByteArray(length)
                                            if (!source.exhausted()) throw IOException("Long range response")
                                            data
                                        }
                                    } catch (_: IOException) { continue }
                                    catch (_: UserProblem) { continue }
                                    ensureActive()
                                    synchronized(bytes) {
                                        bytes.seek(start)
                                        bytes.write(block)
                                        marks.seek(index.toLong())
                                        marks.write(1)
                                        meter.add(route.title,length)
                                    }
                                    done = true
                                    break
                                }
                                if (!done) throw IOException("No available range route")
                            }
                        }
                    }
                }
            }
        }
    }

    private suspend fun full(file: File, offer: UpdateOffer, route: UpdateRoute, meter: Meter) {
        val job = currentCoroutineContext().job
        http.get(route.url) { response ->
            val length = UpdateRoutes.checkFull(response,offer.size)
            meter.reset(route.title,length)
            val buffer = ByteArray(128*1024)
            val input = response.body!!.byteStream()
            var total = 0L
            file.outputStream().use { out ->
                while (true) {
                    job.ensureActive()
                    val read = input.read(buffer)
                    if (read<0) break
                    total += read
                    if (total>ReleaseSource.MAX || length>0 && total>length) throw IOException("Oversize APK")
                    out.write(buffer,0,read)
                    meter.add(route.title,read.toLong())
                }
            }
            if (length>0 && total!=length) throw IOException("Short APK")
        }
    }

    private class Meter(private val report: (UpdateProgress) -> Unit) {
        private var start = 0L
        private var last = 0L
        private var initial = 0L
        private var saved = 0L
        private var total = 0L
        fun reset(label: String, size: Long, offset: Long = 0L) {
            start=System.nanoTime()
            last=start
            initial=offset
            saved=offset
            total=size
            report(UpdateProgress(label,saved,total,0))
        }
        fun add(label: String, n: Long) {
            saved += n
            val now = System.nanoTime()
            if (now-last>200_000_000L || saved==total) {
                report(UpdateProgress(label,saved,total,(saved-initial)*1_000_000_000L/(now-start).coerceAtLeast(1L)))
                last=now
            }
        }
    }

    companion object {
        private const val MIB = 1024L*1024
        private const val BLOCK = 2*MIB
        private val lock = Mutex()
        private val workFile = Regex("""[0-9a-f]{64}\.(?:map|apk|full\.apk)""")
        private val readyFile = Regex("""Liuguang-Cinema-Android-[0-9.]+\.apk""")

        /** Installation may kill the process before the installer returns. On the next start,
         * remove only our own installed packages and abandoned work, under the download lock. */
        suspend fun prune(cache: File, installed: Int, now: Long=System.currentTimeMillis()) = withContext(Dispatchers.IO) {
            lock.withLock {
                val ready=File(cache,"release-apk")
                ready.listFiles().orEmpty().filter { it.isFile && it.name.matches(readyFile) }.forEach { file ->
                    val tag=file.name.removePrefix("Liuguang-Cinema-Android-").removeSuffix(".apk")
                    val code=try { AndroidRelease.fromStableTag(tag).code } catch (_: UserProblem) { return@forEach }
                    if (code<=installed) file.delete()
                }
                val abandoned=now-7L*24*60*60*1000
                val work=File(cache,"release-work")
                work.listFiles().orEmpty().filter { it.isFile && it.name.matches(workFile) }
                    .groupBy { it.name.substringBefore('.') }.values.forEach { files ->
                        val stale=files.all { it.lastModified() in 1L..abandoned }
                        files.filter { stale || it.name.endsWith(".full.apk") }.forEach { it.delete() }
                    }
            }
        }

        suspend fun matches(file: File, offer: UpdateOffer): Boolean = withContext(Dispatchers.IO) {
            if (!file.isFile || file.length() !in 1..ReleaseSource.MAX || offer.size>0 && file.length()!=offer.size)
                return@withContext false
            val digest = MessageDigest.getInstance("SHA-256")
            val bytes = ByteArray(128*1024)
            file.inputStream().use { input ->
                while (true) {
                    ensureActive()
                    val n = input.read(bytes)
                    if (n<0) break
                    digest.update(bytes,0,n)
                }
            }
            digest.digest().hex() == offer.sha256
        }
    }
}
