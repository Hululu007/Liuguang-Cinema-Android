@file:androidx.annotation.OptIn(markerClass = [androidx.media3.common.util.UnstableApi::class])

package cn.liuguang.cinema.player

import android.content.Context
import android.net.Uri
import androidx.core.net.toUri
import androidx.media3.common.C
import androidx.media3.datasource.*
import cn.liuguang.cinema.data.*
import java.io.EOFException
import java.io.IOException
import java.io.InterruptedIOException
import okhttp3.Interceptor
import okhttp3.Response

/** Reject range-less origins before an HTTP source can emulate seeks by discarding gigabytes. */
internal class DiscRanges: Interceptor {
    private val pattern=Regex("""bytes (\d+)-(\d+)/(\d+)""",RegexOption.IGNORE_CASE)
    private var version:String?=null
    @Volatile var size=0L
        private set

    @Synchronized internal fun verify(status:Int,requested:String?,received:String?,etag:String?) {
        val match=received?.let(pattern::matchEntire)
        val first=match?.groupValues?.get(1)?.toLongOrNull()
        val last=match?.groupValues?.get(2)?.toLongOrNull()
        val length=match?.groupValues?.get(3)?.toLongOrNull()
        if(status!=206 || first==null || last==null || length==null || first>last || last>=length ||
            requested!="bytes=$first-$last") throw DiscProblem("此服务器不支持按区段读取镜像，请先保存到本机")
        if(size!=0L && (length!=size || version!=etag)) throw DiscProblem("镜像已发生变化，请重新打开")
        size=length
        version=etag
    }

    override fun intercept(chain:Interceptor.Chain):Response {
        val result=chain.proceed(chain.request())
        if (result.isSuccessful) try {
            verify(result.code,chain.request().header("Range"),result.header("Content-Range"),result.header("ETag"))
        } catch (error:IOException) { result.close(); throw error }
        return result
    }
}

/** Per-open index shared by EXO seek operations and IJK random-access reads. */
internal class DiscSource(
    private val image:Uri,
    private val raw:DataSource.Factory,
    private val http:DiscRanges?=null
): DataSource.Factory {
    companion object {
        fun forPlayback(context:Context,item:Playback,agent:String):DiscSource {
            val uri=item.episode.url.toUri()
            val guard=if(item.episode.url.web()) DiscRanges() else null
            val raw=if(guard!=null) MediaNetwork.source(item,agent,guard) else DefaultDataSource.Factory(context)
            return DiscSource(uri,raw,guard)
        }
    }
    @Volatile private var selected:DiscFeature?=null
    private fun spec(at:Long,count:Long)=DataSpec.Builder().setUri(image).setPosition(at).setLength(count).build()

    @Synchronized private fun index():DiscFeature {
        selected?.let { return it }
        val probe=raw.createDataSource()
        val size=try {
            val count=probe.open(spec(0,if(http==null) C.LENGTH_UNSET.toLong() else 1L))
            http?.size ?: count
        } finally { probe.close() }
        if(size<17*2048L) throw DiscProblem("无法读取镜像长度，请选择可随机读取的完整文件")
        // The directory usually fits a few adjacent pages. Bound the network and
        // memory overhead even for malformed images with thousands of tiny files.
        val pages=object: LinkedHashMap<Long,ByteArray>(16,.75f,true) {
            override fun removeEldestEntry(eldest:MutableMap.MutableEntry<Long,ByteArray>) = this.size>12
        }
        var fetched=0
        val pageBytes=64*1024
        fun fetch(start:Long):ByteArray {
            if(Thread.currentThread().isInterrupted) throw InterruptedIOException()
            if(++fetched>if(http==null) 448 else 96) throw DiscProblem("镜像目录过大或过于分散，请选择单独的视频文件")
            val out=ByteArray(minOf(pageBytes.toLong(),size-start).toInt())
            val source=raw.createDataSource()
            try {
                source.open(spec(start,out.size.toLong()))
                var offset=0
                while(offset<out.size) {
                    val count=source.read(out,offset,out.size-offset)
                    if(count<=0) throw EOFException("镜像目录读取不完整")
                    offset+=count
                }
                return out
            } finally { source.close() }
        }
        val feature=DiscImage(size) { pos,count ->
            val buffer=ByteArray(count)
            var copied=0
            while(copied<count) {
                val start=(pos+copied)/pageBytes*pageBytes
                val page=pages.getOrPut(start){ fetch(start) }
                val from=(pos+copied-start).toInt()
                val bytes=minOf(count-copied,page.size-from)
                if(bytes<=0) throw EOFException("镜像目录越界")
                page.copyInto(buffer,copied,from,from+bytes)
                copied+=bytes
            }
            buffer
        }.mainFeature()
        selected=feature
        return feature
    }
    override fun createDataSource():DataSource=Reader()

    private inner class Reader:BaseDataSource(http!=null) {
        private var active:DataSource?=null
        private var parts=emptyList<DiscExtent>()
        private var next=0
        private var left=0L
        private var opened=false
        override fun getUri():Uri?=if(opened) image else null
        override fun open(dataSpec:DataSpec):Long {
            if(dataSpec.uri!=image || opened) throw DiscProblem("镜像读取请求无效")
            transferInitializing(dataSpec)
            val movie=index()
            val from=dataSpec.position
            if(from>movie.length) throw DataSourceException(androidx.media3.common.PlaybackException.ERROR_CODE_IO_READ_POSITION_OUT_OF_RANGE)
            val amount=if(dataSpec.length==C.LENGTH_UNSET.toLong()) movie.length-from else dataSpec.length
            parts=movie.portion(from,minOf(amount,movie.length-from))
            next=0
            opened=true
            transferStarted(dataSpec)
            return amount
        }
        override fun read(buffer:ByteArray,offset:Int,length:Int):Int {
            if(length==0) return 0
            if(!opened) throw IOException("镜像读取已结束")
            if(left==0L) {
                finishPart()
                if(next==parts.size) return C.RESULT_END_OF_INPUT
                val part=parts[next++]
                val source=raw.createDataSource()
                active=source
                source.open(spec(part.offset,part.length))
                left=part.length
            }
            val got=checkNotNull(active).read(buffer,offset,minOf(left,length.toLong()).toInt())
            if(got<=0) throw EOFException("镜像内的视频不完整")
            left-=got
            bytesTransferred(got)
            return got
        }
        private fun finishPart() {
            val source=active
            active=null
            left=0
            source?.close()
        }
        override fun close() {
            try { finishPart() } finally {
                parts=emptyList()
                if(opened) { opened=false; transferEnded() }
            }
        }
    }
}
