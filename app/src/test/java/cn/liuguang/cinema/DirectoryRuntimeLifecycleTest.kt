package cn.liuguang.cinema

import cn.liuguang.cinema.catalog.DirectoryBootstrapWatch
import cn.liuguang.cinema.catalog.DirectoryFault
import cn.liuguang.cinema.catalog.DirectoryInitPolicy
import cn.liuguang.cinema.catalog.DirectoryLibraries
import cn.liuguang.cinema.catalog.DirectoryReadProblem
import cn.liuguang.cinema.catalog.RuntimeLru
import com.github.catvod.spider.DirectoryEntryProbe
import java.io.File
import java.nio.ByteBuffer
import java.nio.file.Files
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import org.junit.Assert.*
import org.junit.Test

class DirectoryRuntimeLifecycleTest {
    private open class SharedInit {
        companion object {
            @JvmStatic fun init(context: android.content.Context): Unit = error("probe invoked: " + context.javaClass.name)
        }
    }
    private class InheritedInit : SharedInit()
    private object ApplicationInit {
        @JvmStatic fun init(application: android.app.Application): Unit = error("probe invoked: " + application.javaClass.name)
    }
    private object BothInitializers {
        @JvmStatic fun init(context: android.content.Context): Unit = error("probe invoked: " + context.javaClass.name)
        @JvmStatic fun init(application: android.app.Application): Unit = error("probe invoked: " + application.javaClass.name)
    }
    private class InstanceOnly {
        fun init(context: android.content.Context): Unit = error("probe invoked: " + context.javaClass.name)
    }

    @Test fun publicStaticInitializerIsDiscoveredWithoutInvokingOverloads() {
        assertEquals(android.app.Application::class.java,
            DirectoryInitPolicy.initializer(ApplicationInit::class.java)?.parameterTypes?.single())
        assertEquals(android.content.Context::class.java,
            DirectoryInitPolicy.initializer(BothInitializers::class.java)?.parameterTypes?.single())
        assertNull(DirectoryInitPolicy.initializer(InstanceOnly::class.java))
    }

    @Test fun inheritedBootstrapRunsOnceAndPreservesTheSpiderProxyAlias() {
        val parent = SharedInit::class.java
        val child = InheritedInit::class.java
        val other = BothInitializers::class.java
        val calls = DirectoryInitPolicy.calls(listOf(parent,child,other)) { true }
        assertEquals(listOf(child,other),calls.map { it.first })
        assertEquals(listOf(parent,other),calls.map { it.second.declaringClass })
        assertTrue(DirectoryInitPolicy.calls(listOf(child)) { it == child }.isEmpty())
        assertEquals(listOf(parent),DirectoryInitPolicy.calls(listOf(parent,child)) { it == parent }.map { it.first })
    }

    @Test fun unicodeAndObfuscatedNamesStayInTheArchiveWithoutRunningUnownedInitializers() {
        val name = DirectoryInitPolicy.className("csp_DirectoryEntryProbe\$目录_2")
        assertEquals("com.github.catvod.spider.DirectoryEntryProbe\$目录_2",name)
        assertTrue(DirectoryInitPolicy.className("csp_1a.子类\$1").endsWith(".1a.子类\$1"))
        assertTrue(DirectoryInitPolicy.className("csp_A\u0301").endsWith(".A\u0301"))
        for (bad in listOf("csp_","csp_.abc","csp_abc.","csp_a..b","csp_a/b","csp_\\wrong","csp_\u0301a",
            "csp_a\u202Eb","csp_a;b","csp_[Labc;","csp_a b","csp_"+"a".repeat(161)))
            assertThrows(IllegalArgumentException::class.java) { DirectoryInitPolicy.className(bad) }
        val loader = requireNotNull(DirectoryEntryProbe::class.java.classLoader)
        assertEquals(0,DirectoryEntryProbe.loaded)
        assertThrows(IllegalArgumentException::class.java) { DirectoryInitPolicy.provider(name,loader) { false } }
        assertThrows(ClassCastException::class.java) {
            DirectoryInitPolicy.provider(DirectoryInitPolicy.className("csp_DirectoryEntryProbe\$Other"),loader) { true }
        }
        val type = DirectoryInitPolicy.provider(name,loader) { it.classLoader === loader }
        assertEquals(0,DirectoryEntryProbe.loaded)
        Class.forName(type.name,true,loader)
        assertEquals(1,DirectoryEntryProbe.loaded)
    }

    private fun elf(revision: Int, machine: Int = 183, wide: Boolean = true) = ByteArray(80).apply {
        this[0] = 127; this[1] = 69; this[2] = 76; this[3] = 70
        this[4] = if (wide) 2 else 1; this[5] = 1; this[16] = 3
        this[18] = machine.toByte(); this[64] = revision.toByte()
    }

    @Test fun preferAbiDirectoryAndRejectAmbiguousVersionsIndependentlyOfZipOrder() {
        val entries = linkedMapOf(
            "archive/old/libbase.so" to elf(1), "archive/new/libbase.so" to elf(2),
            "lib/arm64-v8a/libbase.so" to elf(3), "jni/arm64-v8a/libbase.so" to elf(4),
            "custom/一/libcodec.so.1" to elf(5), "custom/二/libcodec.so.1" to elf(6),
            "lib/armeabi-v7a/libother.so" to elf(7,40,false),
            "lib/armeabi-v7a/libbase.so" to elf(8,40,false),
            "sampleA/libvideo.so.2" to elf(9), "sampleB/libvideo.so.2" to elf(9))
        for (source in listOf(entries, entries.entries.reversed().associate { it.toPair() })) {
            val selected = DirectoryLibraries.select(source,"arm64-v8a",true)
            assertEquals(setOf("libbase.so","libvideo.so.2"),selected.files.keys)
            assertArrayEquals(elf(3),selected.files["libbase.so"])
            assertEquals(setOf("libcodec.so.1"),selected.conflicts)
            assertEquals(setOf("libother.so"),selected.foreign)
            fun failure(lib: String) = DirectoryLibraries.failure(
                UnsatisfiedLinkError("dlopen failed: library \"$lib\" not found"),selected.conflicts,selected.foreign)
            assertEquals(DirectoryFault.NATIVE_VERSION,failure("libcodec.so.1"))
            assertEquals(DirectoryFault.NATIVE_ABI,failure("libother.so"))
            assertEquals(DirectoryFault.NATIVE_MISSING,failure("libother.so.2"))
            assertEquals(DirectoryFault.NATIVE_MISSING,failure("libmissing.so"))
        }
        assertTrue(DirectoryLibraries.select(entries,"unknown",true).files.isEmpty())
        assertTrue(DirectoryLibraries.select(entries,"arm64-v8a",false).files.isEmpty())
        val riscv = mapOf("lib/riscv64/libbase.so" to elf(4,243))
        assertEquals(setOf("libbase.so"),DirectoryLibraries.select(riscv,"riscv64",true).files.keys)
    }

    @Test fun anInterruptedBootstrapOnlyAffectsItsOwnInFlightRequest() {
        val old = DirectoryBootstrapWatch()
        val new = DirectoryBootstrapWatch()
        assertEquals(DirectoryFault.PIPE_EMPTY, old.interrupted(DirectoryFault.PIPE_EMPTY))
        old.active = true
        assertEquals(DirectoryFault.INIT_INTERRUPTED, old.interrupted(DirectoryFault.PIPE_EMPTY))
        assertEquals(DirectoryFault.INIT_INTERRUPTED, old.interrupted(DirectoryFault.PROCESS))
        assertEquals(DirectoryFault.PROCESS, new.interrupted(DirectoryFault.PROCESS))
        new.active = true
        old.active = false
        assertEquals(DirectoryFault.INIT_INTERRUPTED, new.interrupted(DirectoryFault.PIPE_EMPTY))
        assertEquals(DirectoryFault.PIPE_EMPTY, old.interrupted(DirectoryFault.PIPE_EMPTY))
    }

    @Test fun pipeFailuresDoNotClaimThatAnArchitectureOrDependencyIsMissing() {
        for (fault in listOf(DirectoryFault.PIPE_EMPTY, DirectoryFault.PROCESS, DirectoryFault.INIT_INTERRUPTED)) {
            val error = DirectoryReadProblem(fault,"EOF")
            assertSame(fault,error.fault)
            assertEquals("${fault.text}（EOF）",error.message)
            assertFalse(fault.text.contains(Regex("ABI|架构|依赖|原生库")))
        }
        val abi = DirectoryReadProblem(DirectoryFault.NATIVE_ABI)
        assertEquals(DirectoryFault.NATIVE_ABI.text,abi.message)
        assertTrue(abi.message.orEmpty().contains("ABI"))
    }

    @Test fun badNativeAssetsAreClassifiedOnlyIfTheLoaderRequestsThatExactName() {
        val entries = mapOf("jniLibs/arm64-v8a/libfirst.so" to elf(1),
            "assets/legacy copy/libfirst.so" to byteArrayOf(0),
            "组件 2/arm64-v8a/自定义.so.4" to elf(2),
            "raw/libpacked.so" to byteArrayOf(1,2,3),
            "../libbad.so" to elf(2), "a/../libbad.so" to elf(2), "/libbad.so" to elf(2),
            "a/".repeat(1024)+"libdeep.so" to elf(2))
        val selected = DirectoryLibraries.select(entries,"arm64-v8a",true)
        assertEquals(setOf("libfirst.so","自定义.so.4"),selected.files.keys)
        assertEquals(setOf("libfirst.so"),DirectoryLibraries.select(entries,"arm64-v8a",true,true).files.keys)
        assertEquals(setOf("libpacked.so"),selected.malformed)
        fun classify(name: String) = DirectoryLibraries.failure(UnsatisfiedLinkError("library \"$name\" not found"),
            malformed=selected.malformed)
        assertEquals(DirectoryFault.NATIVE_FORMAT,classify("libpacked.so"))
        assertEquals(DirectoryFault.NATIVE_MISSING,classify("libpacked.so.4"))
    }

    private fun storage(block: (File) -> Unit) {
        val directory = Files.createTempDirectory("cinema-runtime-").toFile()
        try { block(directory) }
        finally {
            directory.walkBottomUp().forEach { it.setWritable(true,true); it.delete() }
        }
    }

    @Test fun legacyDexAndJniImagesKeepTheirOwnFilesAndOriginalBuffers() = storage { base ->
        val files = mapOf("libbase.so" to elf(1),"libcodec.so.3" to elf(2))
        val content = ByteArray(200000) { it.toByte() }
        val dex = mapOf(1 to ByteBuffer.wrap(content), 2 to ByteBuffer.wrap(byteArrayOf(3,4)))
        val first = DirectoryLibraries.legacyImage(base,files,dex)
        val second = DirectoryLibraries.legacyImage(base,files,dex)
        assertNotEquals(first,second)
        assertEquals(0,dex.getValue(1).position())
        assertArrayEquals(content,first.resolve("classes.dex").readBytes())
        assertArrayEquals(byteArrayOf(3,4),first.resolve("classes2.dex").readBytes())
        assertArrayEquals(elf(2),second.resolve("libcodec.so.3").readBytes())
        DirectoryLibraries.disposeLegacy(first)
        assertFalse(first.exists())
        assertTrue(second.resolve("libbase.so").isFile)
        assertThrows(IllegalArgumentException::class.java) { DirectoryLibraries.legacyImage(base,files,mapOf(2 to ByteBuffer.wrap(content))) }
        assertThrows(IllegalArgumentException::class.java) { DirectoryLibraries.legacyImage(base,mapOf("../bad.so" to elf(1)),dex) }
    }

    @Test fun processStartupReclaimsOnlyOwnedImagesOnceAndRejectsChangedArchive() = storage { root ->
        val cache = requireNotNull(DirectoryLibraries.prepareFile(mapOf("libbase.so" to elf(1)),root,matched=true))
        val prior = DirectoryLibraries.forSession(cache,DirectoryLibraries.imageId())
        val unrelated = root.resolve("session-unrelated.zip").apply { writeText("keep") }
        DirectoryLibraries.openRoot(root)
        assertFalse(prior.exists())
        val active = DirectoryLibraries.forSession(cache,DirectoryLibraries.imageId())
        DirectoryLibraries.openRoot(root)
        assertTrue(unrelated.isFile)
        assertTrue(cache.isFile)
        assertTrue(active.isFile)
        val bytes = cache.readBytes()
        cache.setWritable(true,true)
        cache.writeBytes(bytes.apply { this[16384] = 0 })
        val kept = setOf(unrelated,cache,active)
        repeat(24) {
            assertThrows(IllegalStateException::class.java) { DirectoryLibraries.forSession(cache,DirectoryLibraries.imageId()) }
            assertEquals(kept,root.listFiles()!!.toSet())
        }
    }

    @Test fun activeEvictionRejoinsOneRuntimeAndClosingOneSessionNeverClosesItsNeighbour() {
        val closed = mutableListOf<String>()
        val lru = RuntimeLru<String>(1) { closed.add(it) }
        val reader = lru.acquire("A","proxy") { "original" }
        reader.releaseLane()
        val other = lru.acquire("B") { "other" }
        val rejoined = lru.acquire("A","search") { error("duplicate loader") }
        assertEquals("original",rejoined.value)
        lru.close("A")
        lru.close("A")
        rejoined.release()
        assertTrue(closed.isEmpty())
        reader.release()
        reader.release()
        assertEquals(listOf("original"),closed)
        val b = lru.acquire("B","next") { error("other runtime closed") }
        assertEquals("other",b.value)
        b.release()
        other.release()
        lru.closeAll()
        assertEquals(listOf("original","other"),closed)
    }

    @Test fun queuedRequestCannotResurrectAClosedSession() {
        val closed = mutableListOf<String>()
        val lru = RuntimeLru<String>(2) { closed.add(it) }
        val first = lru.acquire("A") { "owner" }
        val executor = Executors.newSingleThreadExecutor()
        val arrived = CountDownLatch(1)
        val waiting = executor.submit<Boolean> {
            arrived.countDown()
            try {
                lru.acquire("A") { error("recreated after close") }.release()
                false
            } catch (_: InterruptedException) { true }
        }
        try {
            assertTrue(arrived.await(3,TimeUnit.SECONDS))
            val until = System.nanoTime() + TimeUnit.SECONDS.toNanos(2)
            while (!first.entry.lock("").hasQueuedThreads() && System.nanoTime() < until) Thread.yield()
            assertTrue(first.entry.lock("").hasQueuedThreads())
            lru.close("A")
            first.release()
            assertTrue(waiting.get(2,TimeUnit.SECONDS))
            assertEquals(listOf("owner"),closed)
        } finally {
            first.release()
            executor.shutdownNow()
        }
    }

    @Test fun twoFailedGesturesCanOnlyDiscardTheirOwnRuntimeGeneration() {
        val closed = mutableListOf<String>()
        val cache = RuntimeLru<String>(2) { closed.add(it) }
        val first = cache.acquire("session","a") { "failed settings" }
        val second = cache.acquire("session","b") { error("duplicate loader") }
        first.discard()
        first.release()
        val replacement = cache.acquire("session","c") { "committed options" }
        second.discard()
        second.release()
        replacement.release()
        assertEquals(listOf("failed settings"),closed)
        val healthy = cache.acquire("session") { error("stale gesture evicted its replacement") }
        assertEquals("committed options",healthy.value)
        healthy.release()
        cache.closeAll()
        assertEquals(listOf("failed settings","committed options"),closed)
    }
}
