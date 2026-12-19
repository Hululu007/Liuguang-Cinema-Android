package cn.liuguang.cinema.data

import android.app.ActivityManager
import android.content.Context
import android.net.ConnectivityManager
import android.os.Build
import cn.liuguang.cinema.BuildConfig
import cn.liuguang.cinema.player.PlaybackHealth
import cn.liuguang.cinema.player.WarmCache
import coil3.SingletonImageLoader
import org.json.JSONObject
import java.io.File

internal data class StorageUsage(val posters: Long, val preload: Long, val downloads: Long, val comments: Long = 0L) {
    companion object {
        fun read(context: Context): StorageUsage {
            val folder = File(context.noBackupFilesDir,"media")
            val offline = folder.walkTopDown().maxDepth(3).onEnter { !java.nio.file.Files.isSymbolicLink(it.toPath()) }
                .filter { it.isFile && it.extension == "exo" }.sumOf { it.length() }
            return StorageUsage(SingletonImageLoader.get(context).diskCache?.size ?: 0,WarmCache.bytes(context),offline)
        }
    }
}

/** A closed set of typed fields. Never attach a log, a settings dump, or the contents of the private directory. */
internal fun deviceReport(context: Context,catalog: Catalog): JSONObject {
    val resources = context.resources
    val connection = context.getSystemService(ConnectivityManager::class.java)
    val memory = context.getSystemService(ActivityManager::class.java)
    val repos = catalog.entries.value
    val usage = StorageUsage.read(context)
    return JSONObject()
        .put("application","Liuguang Cinema Android")
        .put("version",BuildConfig.VERSION_NAME)
        .put("androidApi",Build.VERSION.SDK_INT)
        .put("lowRam",memory.isLowRamDevice)
        .put("memoryClassMiB",memory.memoryClass)
        .put("availableMiB",context.noBackupFilesDir.usableSpace / (1024*1024))
        .put("densityDpi",resources.displayMetrics.densityDpi)
        .put("widthDp",resources.configuration.screenWidthDp)
        .put("heightDp",resources.configuration.screenHeightDp)
        .put("fontScale",resources.configuration.fontScale.toDouble())
        .put("networkPresent",connection.activeNetwork != null)
        .put("networkMetered",connection.isActiveNetworkMetered)
        .put("repositories",repos.size)
        .put("failedRefreshes",repos.count { it.attempted > it.updated })
        .put("sites",repos.sumOf { it.sites.size })
        .put("posterCacheBytes",usage.posters)
        .put("preloadBytes",usage.preload)
        .put("playback",PlaybackHealth.json())
}
