package cn.liuguang.cinema.data

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import java.net.InetAddress

object LocalNetwork {
    fun allowed(context: Context): Boolean = Build.VERSION.SDK_INT < 37 ||
        runCatching { context.checkSelfPermission(Manifest.permission.ACCESS_LOCAL_NETWORK) == PackageManager.PERMISSION_GRANTED }.getOrDefault(false)

    /** Permission hint only. The OS enforces access even when a public name resolves locally. */
    fun address(value: String): Boolean {
        if (value.length !in 7..8192) return false
        val url = value.trim().let { if (it.startsWith("rtsp://",true)) "http://"+it.drop(7) else it }
        val host = url.toHttpUrlOrNull()?.host?.trimEnd('.') ?: return false
        if (host == "localhost" || host.endsWith(".localhost")) return false
        if (host.endsWith(".local") || host.endsWith(".lan") || host.endsWith(".home.arpa")) return true
        if (':' !in host && host.any { it != '.' && it !in '0'..'9' }) return '.' !in host
        // Never perform DNS or transmit an address while the user is typing.
        val ip = runCatching { InetAddress.getByName(host) }.getOrNull() ?: return false
        return !ip.isLoopbackAddress && (ip.isSiteLocalAddress || ip.isLinkLocalAddress ||
            ip.isMulticastAddress || (ip.address.size == 16 && ip.address[0].toInt() and 0xfe == 0xfc))
    }
}
