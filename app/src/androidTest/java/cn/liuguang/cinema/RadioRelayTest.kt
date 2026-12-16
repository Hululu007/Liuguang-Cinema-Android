package cn.liuguang.cinema

import android.annotation.SuppressLint
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothManager
import android.os.Build
import androidx.test.platform.app.InstrumentationRegistry
import java.io.File
import java.net.Socket
import java.util.UUID
import kotlinx.coroutines.*
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Test

/** Disposable second emulator. Forwards *encrypted records only* to the isolated Windows test server. */
class RadioRelayTest {
    @SuppressLint("MissingPermission")
    @Test fun requestTestBond() {
        val args = InstrumentationRegistry.getArguments()
        assumeTrue(args.getString("testBond") == "1")
        val app = InstrumentationRegistry.getInstrumentation().targetContext
        check(BuildConfig.DEBUG && app.packageName.endsWith(".debug") && Build.HARDWARE == "ranchu")
        val address = args.getString("other").orEmpty()
        require(address.matches(Regex("[0-9A-F]{2}:00:00:BB:BB:BB")))
        val device = app.getSystemService(BluetoothManager::class.java).adapter.getRemoteDevice(address)
        if (device.bondState != BluetoothDevice.BOND_BONDED) {
            check(device.createBond())
            runBlocking {
                withTimeout(50_000) {
                    while (device.bondState != BluetoothDevice.BOND_BONDED) delay(100)
                }
            }
        }
    }

    @SuppressLint("MissingPermission")
    @Test fun forwardTwoConnections() {
        val args = InstrumentationRegistry.getArguments()
        assumeTrue(args.getString("relay") == "1")
        val app = InstrumentationRegistry.getInstrumentation().targetContext
        check(BuildConfig.DEBUG && app.packageName.endsWith(".debug") && Build.HARDWARE in setOf("ranchu", "goldfish"))
        val from = args.getString("from").orEmpty()
        require(from.matches(Regex("[0-9A-F]{2}:00:00:BB:BB:BB")))
        val adapter = app.getSystemService(BluetoothManager::class.java).adapter
        val device = adapter.bondedDevices.single { it.address == from }
        val ready = File(app.filesDir, "radio.ready")
        val uuid = UUID.fromString("bc625d42-cef4-4bd3-911f-b2355e6eca96")
        adapter.listenUsingRfcommWithServiceRecord("Cinema QA", uuid).use { server ->
            try {
                ready.writeText("ready")
                repeat(2) {
                    server.accept(60_000).use { bt ->
                        assertEquals(device, bt.remoteDevice)
                        assertEquals(BluetoothDevice.BOND_BONDED, device.bondState)
                        Socket("10.0.2.2", 41765).use { pc ->
                            pc.tcpNoDelay = true
                            pc.soTimeout = 65_000
                            runBlocking(Dispatchers.IO) {
                                val outward = launch {
                                    try { bt.inputStream.copyTo(pc.getOutputStream()) }
                                    catch (_: java.io.IOException) { }
                                    finally { runCatching { pc.close() } }
                                }
                                try {
                                    val bytes = ByteArray(16384)
                                    var total = 0L
                                    while (true) {
                                        val count = pc.getInputStream().read(bytes)
                                        if (count < 0) break
                                        bt.outputStream.write(bytes, 0, count)
                                        total += count
                                    }
                                    assertTrue(total > 500)
                                } finally {
                                    runCatching { bt.close() }
                                    outward.join()
                                }
                            }
                        }
                    }
                }
            } finally { ready.delete() }
        }
    }
}
