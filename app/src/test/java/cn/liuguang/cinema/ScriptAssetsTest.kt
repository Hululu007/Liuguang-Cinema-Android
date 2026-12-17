package cn.liuguang.cinema

import java.io.File
import java.util.concurrent.TimeUnit
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test

/** Executes the directory JS/Python asset bundle in Node when the test host provides it. */
class ScriptAssetsTest {
    private fun assetRoot(): File = listOf(
        File("src/main/assets"), File("app/src/main/assets"), File("../app/src/main/assets")
    ).firstOrNull { it.isDirectory } ?: error("assets directory not found")

    private fun harness(): File = listOf(
        File("src/test/resources/tvbox-script-harness.js"),
        File("app/src/test/resources/tvbox-script-harness.js"),
        File("../app/src/test/resources/tvbox-script-harness.js")
    ).firstOrNull { it.isFile } ?: error("script harness not found")

    private fun nodeAvailable(): Boolean = runCatching {
        val process = ProcessBuilder("node", "--version").redirectErrorStream(true).start()
        process.waitFor(5, TimeUnit.SECONDS) && process.exitValue() == 0
    }.getOrDefault(false)

    @Test fun directoryJavascriptAndPythonAssetsPassBehavioralChecks() {
        assumeTrue("Node.js is required for script asset verification", nodeAvailable())
        val process = ProcessBuilder("node", harness().absolutePath, assetRoot().absolutePath)
            .redirectErrorStream(true).start()
        val output = process.inputStream.bufferedReader().use { it.readText() }
        val finished = process.waitFor(60, TimeUnit.SECONDS)
        if (!finished) process.destroyForcibly()
        assertTrue("script harness timed out: $output", finished)
        assertEquals("script harness failed:\n$output", 0, process.exitValue())
        assertTrue(output.contains("SCRIPT_ASSETS_OK"))
    }
}
