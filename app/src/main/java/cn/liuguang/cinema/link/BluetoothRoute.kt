package cn.liuguang.cinema.link

import android.Manifest
import android.annotation.SuppressLint
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothManager
import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import cn.liuguang.cinema.data.UserProblem
import java.net.Socket
import java.util.UUID
import kotlinx.coroutines.*

internal data class BondedComputer(val name: String, val address: String)

internal object BluetoothRoute {
    private val service = UUID.fromString("bc625d42-cef4-4bd3-911f-b2355e6eca96")

    fun permitted(context: Context) = Build.VERSION.SDK_INT < 31 ||
        context.checkSelfPermission(Manifest.permission.BLUETOOTH_CONNECT) == PackageManager.PERMISSION_GRANTED

    @SuppressLint("MissingPermission")
    private fun paired(context: Context): List<BluetoothDevice> {
        if (!permitted(context)) throw UserProblem("请允许连接已配对的蓝牙设备")
        val adapter = context.getSystemService(BluetoothManager::class.java)?.adapter ?: throw UserProblem("本机不支持蓝牙")
        if (!adapter.isEnabled) throw UserProblem("请先打开手机蓝牙")
        return adapter.bondedDevices.orEmpty().filter {
            it.bondState == BluetoothDevice.BOND_BONDED && it.type != BluetoothDevice.DEVICE_TYPE_LE
        }
    }

    @SuppressLint("MissingPermission")
    fun choices(context: Context): List<BondedComputer> = paired(context).map {
        BondedComputer(it.name?.filterNot(Char::isISOControl)?.take(60)?.ifBlank { null } ?: "蓝牙设备", it.address)
    }.sortedBy { it.name }

    @SuppressLint("MissingPermission")
    suspend fun connect(context: Context, address: String, socket: Socket, exchange: suspend () -> Unit) =
        withContext(Dispatchers.IO) {
            val device = paired(context).firstOrNull { it.address == address } ?: throw UserProblem("请先在系统蓝牙设置中配对这台电脑")
            val channel = device.createRfcommSocketToServiceRecord(service)
            val deadline = launch(start = CoroutineStart.UNDISPATCHED) {
                try { delay(12_000) } finally { if (isActive) runCatching { channel.close() } }
            }
            val guard = launch(start = CoroutineStart.UNDISPATCHED) {
                try { awaitCancellation() } finally { runCatching { channel.close() } }
            }
            try {
                channel.connect()
                deadline.cancel()
                ensureActive()
                TlsTunnel.over(socket, channel.inputStream, channel.outputStream, channel, exchange)
            } finally {
                deadline.cancel()
                guard.cancel()
                runCatching { channel.close() }
            }
        }
}
