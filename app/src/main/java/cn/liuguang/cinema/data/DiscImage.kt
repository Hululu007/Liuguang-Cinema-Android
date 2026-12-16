package cn.liuguang.cinema.data

import java.io.IOException
import java.io.InterruptedIOException

internal class DiscProblem(message:String): IOException(message)

/** Byte ranges inside the user's image. No mounting, path extraction or external file references. */
internal data class DiscExtent(val offset:Long,val length:Long)
internal data class DiscFeature(val format:String,val path:String,val ranges:List<DiscExtent>) {
    val length=ranges.sumOf(DiscExtent::length)

    fun portion(start:Long,count:Long):List<DiscExtent> {
        if (start<0 || count<0 || start>length-count) throw DiscProblem("镜像内的播放位置无效")
        val result=ArrayList<DiscExtent>()
        var skip=start
        var left=count
        for (part in ranges) {
            if (left==0L) break
            if (skip>=part.length) { skip-=part.length; continue }
            val bytes=minOf(left,part.length-skip)
            result+=DiscExtent(part.offset+skip,bytes)
            left-=bytes
            skip=0
        }
        if (left!=0L) throw DiscProblem("镜像数据不完整")
        return result
    }
}

/** Read-only ISO 9660 and UDF directory traversal. Budgets apply to metadata, not video bytes. */
internal class DiscImage(private val size:Long,private val read:(Long,Int)->ByteArray) {
    private class Invalid : Exception()
    private fun ensure(ok:Boolean) { if(!ok) throw Invalid() }
    private val sector=2048L
    private val files=ArrayList<DiscFeature>()
    private val extensions=setOf("mp4","mkv","webm","m2ts","ts","mts","avi","mov","mpg","mpeg","vob","m4v","flv")
    private val dvd=Regex("""(?:^|.*/)VIDEO_TS/(VTS_[0-9]{2})_([1-9])\.VOB""")
    private var bytesLeft=24*1024*1024
    private var nodes=0
    private var blocks=0
    private var pieces=0

    private fun ByteArray.u8(at:Int):Int {
        ensure(at in indices)
        return this[at].toInt() and 255
    }
    private fun ByteArray.u16(at:Int) = u8(at) or (u8(at+1) shl 8)
    private fun ByteArray.u32(at:Int) = u16(at).toLong() or (u16(at+2).toLong() shl 16)
    private fun ByteArray.u64(at:Int) = u32(at) or (u32(at+4) shl 32)
    private fun countPieces(count:Int) {
        // Metadata partition descriptors can refer to many physical extents
        // and be shared by many file entries. Bound the expanded tree too.
        if (count>32_768-pieces) throw DiscProblem("光盘目录分段过多，请选择单独的视频文件")
        pieces+=count
    }
    private fun span(offset:Long,count:Long):DiscExtent {
        ensure(offset>=0 && count>0 && offset<=size-count)
        countPieces(1)
        return DiscExtent(offset,count)
    }
    private fun bytes(offset:Long,count:Int):ByteArray {
        if (Thread.currentThread().isInterrupted) throw InterruptedIOException()
        ensure(offset>=0 && count in 1..bytesLeft && offset<=size-count && ++blocks<=4096)
        bytesLeft-=count
        return read(offset,count).also { ensure(it.size==count) }
    }
    private fun page(number:Long) = bytes(number*sector,sector.toInt())
    private fun visible(path:String) = path.substringAfterLast('.',"").lowercase() in extensions
    private fun child(parent:String,name:String):String? {
        if (name.isBlank() || name=="." || name==".." || name.any { it=='/' || it=='\\' || it.isISOControl() }) return null
        if (++nodes>8192 || parent.length+name.length>768) throw Invalid()
        return if (parent.isEmpty()) name else "$parent/$name"
    }

    fun mainFeature():DiscFeature {
        if (size<17*sector) throw DiscProblem("镜像过小或不完整")
        for (preferUdf in listOf(true,false)) {
            files.clear()
            try {
                if(preferUdf) udf() else iso()
                select()?.let { return it }
            } catch (_:Invalid) {
                // Hybrid discs may have a separate, usable ISO 9660 directory.
            }
        }
        throw DiscProblem("未在镜像内找到可播放的正片，请选择完整、未加密的 ISO")
    }

    private fun select():DiscFeature? {
        val videos=files.filter { it.length in 1..size }
        videos.filter { ("/"+it.path).contains("/BDMV/STREAM/",true) && it.path.endsWith(".m2ts",true) }
            .maxByOrNull { it.length }?.let { return it.copy(format="Blu-ray") }
        val titles=videos.mapNotNull { file ->
            val name=file.path.uppercase()
            val match=dvd.matchEntire(name) ?: return@mapNotNull null
            name.substringBeforeLast('_') to file
        }.groupBy({it.first},{it.second}).values
        titles.mapNotNull { parts ->
            val ordered=parts.sortedBy { it.path.uppercase() }
            if (ordered.size>9 || ordered.withIndex().any { (i,f) ->
                    f.path.substringAfterLast('_').substringBefore('.').toIntOrNull()!=i+1 }) return@mapNotNull null
            DiscFeature("DVD",ordered.first().path,ordered.flatMap { it.ranges }).takeIf { it.length<=size }
        }.maxByOrNull { it.length }?.let { return it }
        return videos.filterNot { ("/"+it.path).contains("/VIDEO_TS/",true) && it.path.endsWith(".vob",true) }
            .maxByOrNull { it.length }
    }

    private data class Folder(val name:String,val address:Long,val length:Long,val depth:Int)

    private fun iso() {
        var primary:ByteArray?=null
        for (at in 16L..minOf(79,size/sector-1)) {
            val p=page(at)
            if (String(p,1,5,Charsets.US_ASCII)!="CD001") break
            if (p.u8(0)==255) break
            if (p.u8(0)==1 && p.u8(6)==1) { primary=p; break }
        }
        val root=primary ?: return
        ensure(root.u16(128)==sector.toInt() && root.u8(156)>=34)
        val queued=ArrayDeque<Folder>()
        queued+=Folder("",root.u32(158)+root.u8(157),root.u32(166),0)
        val visited=HashSet<Long>()
        while(queued.isNotEmpty()) {
            val dir=queued.removeFirst()
            if(dir.depth>12 || !visited.add(dir.address)) continue
            ensure(visited.size<=384 && dir.length in 1..2_097_152L)
            val rows=bytes(dir.address*sector,dir.length.toInt())
            var pos=0
            var previous=""
            var parts=ArrayList<DiscExtent>()
            while(pos<rows.size) {
                val len=rows.u8(pos)
                if(len==0) { pos=(pos/2048+1)*2048; continue }
                ensure(len>=34 && pos+len<=rows.size)
                val flags=rows.u8(pos+25)
                val count=rows.u8(pos+32)
                val start=rows.u32(pos+2)+rows.u8(pos+1)
                val size=rows.u32(pos+10)
                ensure(count in 1..len-33)
                val name=String(rows,pos+33,count,Charsets.US_ASCII).substringBefore(';').trimEnd('.')
                val interleaved=rows.u8(pos+26)!=0 || rows.u8(pos+27)!=0
                pos+=len
                if(interleaved || size==0L) continue
                val path=child(dir.name,name) ?: continue
                if (flags and 2!=0) {
                    queued+=Folder(path,start,size,dir.depth+1)
                } else if (visible(path)) {
                    if(previous!=path) parts=ArrayList()
                    parts+=span(start*sector,size)
                    previous=path
                    if(flags and 128==0) {
                        files+=DiscFeature("ISO",path,parts)
                        parts=ArrayList()
                        previous=""
                    }
                }
            }
        }
    }

    private data class Address(val number:Long,val part:Int)
    private data class Partition(val first:Long,val length:Long)
    private data class UdfDirectory(val path:String,val address:Address,val depth:Int)

    private fun ByteArray.ad(at:Int)=Address(u32(at+4),u16(at+8))

    // ECMA-167 logical blocks and UDF metadata partition maps. Unsupported
    // sparing/virtual partitions never fall through to the physical partition.
    private inner class Volume {
        val data=HashMap<Int,Partition>()
        val metadata=HashMap<Int,DiscFeature>()
        fun ranges(address:Address,count:Long):List<DiscExtent> {
            val start=address.number*sector
            val physical=data[address.part]
            if(physical!=null) {
                ensure(start<=physical.length-count)
                return listOf(span(physical.first+start,count))
            }
            val directory=metadata[address.part] ?: throw Invalid()
            ensure(start<=directory.length-count)
            return directory.portion(start,count).also { countPieces(it.size) }
        }
        fun block(address:Address):ByteArray=join(ranges(address,sector))
        fun join(list:List<DiscExtent>):ByteArray {
            val total=list.sumOf { it.length }
            ensure(total in 1..minOf(2_097_152,bytesLeft).toLong())
            if (list.size==1) return bytes(list.first().offset,total.toInt())
            val buffer=ByteArray(total.toInt())
            var at=0
            for (entry in list) {
                val part=bytes(entry.offset,entry.length.toInt())
                part.copyInto(buffer,at)
                at+=part.size
            }
            return buffer
        }
        fun file(address:Address,embedded:Boolean=false):Pair<List<DiscExtent>,ByteArray?> {
            val fe=block(address)
            val header=when(fe.u16(0)) { 261->176; 266->216; else->throw Invalid() }
            val kind=fe.u16(34) and 7
            val length=fe.u64(56)
            ensure(length in 1..size)
            val attr=fe.u32(header-8)
            val len=fe.u32(header-4)
            ensure(header+attr+len<=sector && len>0)
            val start=header+attr.toInt()
            if (kind==3) {
                ensure(embedded && length<=len)
                return emptyList<DiscExtent>() to fe.copyOfRange(start,start+length.toInt())
            }
            val stride=when(kind) { 0->8; 1->16; 2->20; else->throw Invalid() }
            val result=ArrayList<DiscExtent>()
            var remaining=length
            fun add(row:ByteArray,begin:Int,bytes:Int,depth:Int) {
                ensure(depth<=12 && bytes in 1..row.size-begin && bytes%stride==0)
                for (p in begin until begin+bytes step stride) {
                    if(remaining==0L) break
                    val encoded=row.u32(p)
                    val type=(encoded ushr 30).toInt()
                    val lengthField=encoded and 0x3fff_ffff
                    val loc=when(kind) {
                        0->Address(row.u32(p+4),address.part)
                        1->row.ad(p)
                        else->row.ad(p+8)
                    }
                    if (type==3) {
                        val next=block(loc)
                        ensure(next.u16(0)==258 && next.u32(20)<=sector-24)
                        add(next,24,next.u32(20).toInt(),depth+1)
                        break
                    }
                    ensure(type==0 && lengthField>0)
                    val recorded=if (kind==2) row.u32(p+8) else lengthField
                    if (kind==2) ensure(recorded in 1..lengthField && recorded<=row.u32(p+4))
                    val take=minOf(recorded,remaining)
                    result.addAll(ranges(loc,take))
                    ensure(result.size<=4096)
                    remaining-=take
                }
            }
            add(fe,start,len.toInt(),0)
            ensure(remaining==0L)
            return result to null
        }
    }

    private fun udf() {
        val last=size/sector-1
        if(last<256) return
        val anchor=listOf(256L,last-256,last).distinct().filter { it>=256 }.asSequence()
            .map { page(it) }.firstOrNull { it.u16(0)==2 } ?: return
        val blocks=minOf(64L,anchor.u32(16)/sector)
        val first=anchor.u32(20)
        ensure(first>0 && blocks>0 && first<=last+1-blocks)
        val partitions=HashMap<Int,Partition>()
        var logical:ByteArray?=null
        for (n in 0 until blocks) {
            val p=page(first+n)
            when(p.u16(0)) {
                8->break
                5->{
                    val offset=p.u32(188)*sector
                    val count=p.u32(192)*sector
                    ensure(count>0 && offset<=size-count)
                    partitions[p.u16(22)]=Partition(offset,count)
                }
                6->logical=p
            }
        }
        val lvd=logical ?: return
        ensure(lvd.u32(212)==sector)
        val volume=Volume()
        val metadata=HashMap<Int,Pair<Int,Long>>()
        val mapEnd=440L+lvd.u32(264)
        val maps=lvd.u32(268)
        ensure(mapEnd<=sector && maps in 1..16L)
        var p=440
        repeat(maps.toInt()) { index ->
            val length=lvd.u8(p+1)
            ensure(length>=2 && p+length<=mapEnd)
            when(lvd.u8(p)) {
                1->{
                    ensure(length>=6)
                    volume.data[index]=partitions[lvd.u16(p+4)] ?: throw Invalid()
                }
                2->if(length>=64 && String(lvd,p+5,23,Charsets.US_ASCII).trimEnd('\u0000')=="*UDF Metadata Partition")
                    metadata[index]=lvd.u16(p+38) to lvd.u32(p+40)
            }
            p+=length
        }
        for ((index,pair) in metadata) {
            val part=partitions[pair.first] ?: throw Invalid()
            val physical=volume.data.entries.firstOrNull { it.value==part }?.key ?: throw Invalid()
            val ranges=volume.file(Address(pair.second,physical)).first
            volume.metadata[index]=DiscFeature("UDF","",ranges)
        }
        val descriptor=volume.block(lvd.ad(248))
        ensure(descriptor.u16(0)==256)
        val queue=ArrayDeque<UdfDirectory>()
        queue+=UdfDirectory("",descriptor.ad(400),0)
        val visited=HashSet<Address>()
        while (queue.isNotEmpty()) {
            val dir=queue.removeFirst()
            if(dir.depth>12 || !visited.add(dir.address)) continue
            ensure(visited.size<=384)
            val rows=try {
                val (ranges,inline)=volume.file(dir.address,true)
                inline ?: volume.join(ranges)
            } catch (_:Invalid) { continue }
            var pos=0
            while (pos+38<=rows.size) {
                if (rows.u16(pos)!=257) break
                val flags=rows.u8(pos+18)
                val length=rows.u8(pos+19)
                val location=rows.ad(pos+20)
                val at=pos+38+rows.u16(pos+36)
                val end=at+length
                ensure(end<=rows.size)
                pos=(end+3) and -4
                if (flags and 12!=0 || length<=1) continue
                val charset=when(rows.u8(at)) {
                    8->Charsets.ISO_8859_1
                    16->Charsets.UTF_16BE
                    else->continue
                }
                val name=String(rows,at+1,length-1,charset).trimEnd('\u0000')
                val path=child(dir.path,name) ?: continue
                if (flags and 2!=0) queue+=UdfDirectory(path,location,dir.depth+1)
                else if (visible(name)) {
                    val ranges=try { volume.file(location).first } catch (_:Invalid) { continue }
                    files+=DiscFeature("UDF",path,ranges)
                }
            }
        }
    }
}
