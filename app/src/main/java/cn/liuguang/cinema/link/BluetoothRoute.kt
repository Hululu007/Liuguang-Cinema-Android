package cn.liuguang.cinema.link

import android.Manifest
import android.annotation.SuppressLint
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothManager
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.os.Build
import androidx.core.content.ContextCompat
import cn.liuguang.cinema.data.UserProblem
import java.io.IOException
import java.net.Socket
import java.util.UUID
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.coroutines.resume
import kotlinx.coroutines.*
import kotlinx.coroutines.suspendCancellableCoroutine

internal data class BondedComputer(val name: String, val address: String)

internal object BluetoothRoute {
    private val service = UUID.fromString("bc625d42-cef4-4bd3-911f-b2355e6eca96")
    internal const val SDP_WAIT_MS = 4_500L
    internal const val CONNECT_TIMEOUT_MS = 16_000L

    // Device type constants kept as plain integers so the inclusion policy is testable off-device:
    // classic=1, LE=2, dual=3, unknown=0; BluetoothClass.Device.Major.COMPUTER = 0x0100 (256).
    internal const val MAJOR_COMPUTER = 0x0100

    internal fun includeBondedDevice(type: Int, majorClass: Int?): Boolean =
        type != 2 || majorClass == MAJOR_COMPUTER

    internal fun deviceRank(type: Int, majorClass: Int?): Int = when {
        majorClass == MAJOR_COMPUTER -> 0
        type == 3 || type == 1 -> 1
        type == 0 -> 2
        else -> 3
    }

    fun permitted(context: Context) = Build.VERSION.SDK_INT < 31 ||
        runCatching { context.checkSelfPermission(Manifest.permission.BLUETOOTH_CONNECT)==PackageManager.PERMISSION_GRANTED }.getOrDefault(false)

    @SuppressLint("MissingPermission")
    private fun paired(context: Context): List<BluetoothDevice> {
        if (!permitted(context)) throw UserProblem("请允许连接已配对的蓝牙设备")
        val adapter = context.getSystemService(BluetoothManager::class.java)?.adapter ?: throw UserProblem("本机不支持蓝牙")
        if (!adapter.isEnabled) throw UserProblem("请先打开手机蓝牙")
        return adapter.bondedDevices.orEmpty().filter {
            it.bondState == BluetoothDevice.BOND_BONDED &&
                includeBondedDevice(it.type, runCatching { it.bluetoothClass?.majorDeviceClass }.getOrNull())
        }
    }

    @SuppressLint("MissingPermission")
    fun choices(context: Context): List<BondedComputer> = paired(context).map {
        val major = runCatching { it.bluetoothClass?.majorDeviceClass }.getOrNull()
        Triple(BondedComputer(it.name?.filterNot(Char::isISOControl)?.take(60)?.ifBlank { null } ?: "蓝牙设备", it.address),
            deviceRank(it.type, major), it.name.orEmpty().lowercase())
    }.sortedWith(compareBy<Triple<BondedComputer, Int, String>> { it.second }.thenBy { it.third })
        .map { it.first }

    @SuppressLint("MissingPermission")
    private suspend fun waitForSdpRefresh(context: Context, device: BluetoothDevice, timeoutMs: Long = SDP_WAIT_MS): Boolean {
        val app = context.applicationContext ?: context
        return withTimeoutOrNull(timeoutMs) {
            suspendCancellableCoroutine { continuation ->
                val finished = AtomicBoolean(false)
                lateinit var receiver: BroadcastReceiver
                fun finish(value: Boolean) {
                    if (!finished.compareAndSet(false, true)) return
                    runCatching { app.unregisterReceiver(receiver) }
                    if (continuation.isActive) continuation.resume(value)
                }
                receiver = object : BroadcastReceiver() {
                    override fun onReceive(source: Context?, intent: Intent?) {
                        if (intent?.action != BluetoothDevice.ACTION_UUID) return
                        val target = runCatching {
                            if (Build.VERSION.SDK_INT >= 33)
                                intent.getParcelableExtra(BluetoothDevice.EXTRA_DEVICE, BluetoothDevice::class.java)
                            else @Suppress("DEPRECATION")
                                intent.getParcelableExtra(BluetoothDevice.EXTRA_DEVICE)
                        }.getOrNull()
                        if (target?.address == device.address) finish(true)
                    }
                }
                try {
                    ContextCompat.registerReceiver(app, receiver,
                        IntentFilter(BluetoothDevice.ACTION_UUID), ContextCompat.RECEIVER_EXPORTED)
                } catch (_: Exception) {
                    finish(false)
                    return@suspendCancellableCoroutine
                }
                continuation.invokeOnCancellation {
                    if (finished.compareAndSet(false, true)) runCatching { app.unregisterReceiver(receiver) }
                }
                try { if (!device.fetchUuidsWithSdp()) finish(false) }
                catch (_: SecurityException) { finish(false) }
                catch (_: Exception) { /* Wait the bounded window for the system SDP broadcast. */ }
            }
        } ?: false
    }

    // The close callback runs at cancellation time, not as a queued coroutine on the
    // thread currently blocked in connect(). It must release the native blocking call.
    internal suspend fun connectBlocking(connect: () -> Unit, close: () -> Unit, timeoutMs: Long = CONNECT_TIMEOUT_MS) {
        val completed = withTimeoutOrNull(timeoutMs) {
            coroutineScope {
                suspendCancellableCoroutine<Unit> { continuation ->
                    continuation.invokeOnCancellation { runCatching(close) }
                    launch(Dispatchers.IO) {
                        try {
                            connect()
                            if (continuation.isActive) continuation.resume(Unit)
                        } catch (ex: Exception) {
                            if (continuation.isActive) continuation.resumeWith(Result.failure(ex))
                        }
                    }
                }
            }
            true
        }
        if (completed != true) throw IOException("蓝牙连接超时")
    }

    private suspend fun connectOnce(channel: android.bluetooth.BluetoothSocket) =
        connectBlocking({ channel.connect() }, { channel.close() })

    @SuppressLint("MissingPermission")
    suspend fun connect(context: Context, address: String, socket: Socket, exchange: suspend () -> Unit) =
        withContext(Dispatchers.IO) {
            val device = paired(context).firstOrNull { it.address == address }
                ?: throw UserProblem("请先在系统蓝牙设置中配对这台电脑")
            val activeChannel = java.util.concurrent.atomic.AtomicReference(device.createRfcommSocketToServiceRecord(service))
            val guard = launch(start = CoroutineStart.UNDISPATCHED) {
                try { awaitCancellation() } finally { runCatching { activeChannel.getAndSet(null)?.close() } }
            }
            try {
                val first = activeChannel.get() ?: throw CancellationException()
                try {
                    connectOnce(first)
                } catch (firstError: IOException) {
                    ensureActive()
                    runCatching { activeChannel.getAndSet(null)?.close() }
                    // A system bond may predate the desktop RFCOMM service. Register for
                    // ACTION_UUID before requesting SDP, wait at most 4.5s, then retry in place once.
                    waitForSdpRefresh(context, device, SDP_WAIT_MS)
                    ensureActive()
                    val retry = device.createRfcommSocketToServiceRecord(service)
                    activeChannel.set(retry)
                    ensureActive()
                    try {
                        connectOnce(retry)
                    } catch (second: IOException) {
                        ensureActive()
                        throw UserProblem("无法连接已配对的电脑。请确认电脑端蓝牙联动已就绪，并在系统蓝牙中重新配对后重试")
                    }
                }
                ensureActive()
                val channel = activeChannel.get() ?: throw CancellationException()
                TlsTunnel.over(socket, channel.inputStream, channel.outputStream, channel, exchange)
            } finally {
                guard.cancel()
                runCatching { activeChannel.getAndSet(null)?.close() }
            }
        }
}
