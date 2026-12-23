package cn.liuguang.cinema.data

import java.util.Locale

/** The same catalog row may appear on the home shelf, inside folders or in
 * search. It keeps its own site's behavior, independent of the active tab. */
internal enum class CatalogTarget(val label: String) {
    Video("播放"), Title("查看详情"), Folder("打开目录"), Action("打开选项"), Wallpaper("预览壁纸");

    val tool get() = this == Folder || this == Action || this == Wallpaper
}

internal fun Film.target(site: Site?): CatalogTarget {
    val origin = site?.takeIf { it.hash == this.site }
    return when {
        isCatalogFolder -> CatalogTarget.Folder
        origin?.wallpaperDirectory == true -> CatalogTarget.Wallpaper
        isCatalogAction || origin?.protocol == DirectoryProtocol.Settings ||
            origin?.protocol == DirectoryProtocol.Library && directoryIcon != null && lines.isEmpty() -> CatalogTarget.Action
        localShelfTitle || origin?.recommendationShelf == true && lines.isEmpty() -> CatalogTarget.Title
        else -> CatalogTarget.Video
    }
}

internal fun Site?.toolPage(cards: List<Film>) = this != null &&
    (wallpaperDirectory || protocol == DirectoryProtocol.Settings || cards.isNotEmpty() && cards.all { it.target(this).tool })

/** Only a local drive with a single settings site in its own repository
 * can offer this shortcut. The provider owns the entire configuration flow. */
internal fun Site.driveSettings(sites: List<Site>): Site? {
    if (fromPeer || protocol != DirectoryProtocol.RemoteDrive || sites.none { it === this }) return null
    return sites.singleOrNull { !it.fromPeer && it.source == source && it.protocol == DirectoryProtocol.Settings }
}

/** A family describes a site's schema. It never authorizes code, files or a login.
 * Only recognize whole CSP identifiers, not display names, substrings or script URLs. */
internal enum class DirectoryProtocol(val provider: Provider? = null) {
    Standard, Shelf, Push, Cloud, Files, Library, Settings, Wallpaper, CloudPlayback, RemoteDrive,
    Ali(Provider.ALI), Quark(Provider.QUARK), Uc(Provider.UC), Baidu(Provider.BAIDU),
    Dav(Provider.DAV), Emby(Provider.EMBY), Jellyfin(Provider.JELLY);

    val interactive get() = this == Settings || this == Library || this == Wallpaper

    companion object {
        private val variants = listOf("guard","amns","cat")
        fun classify(type: Int, api: String): DirectoryProtocol {
            if (type != 3 || !api.startsWith("csp_",ignoreCase=true)) return Standard
            val name = api.substring(4).lowercase(Locale.ROOT)
            // MyAllAmns, unlike MyAll, has its own directory and remote folders.
            if (name == "myall") return Cloud
            val suffix = variants.firstOrNull { name.endsWith(it) }
            val family = if (suffix == null) name else name.dropLast(suffix.length)
            return when (family) {
                "doudou","douban","douban2","newdouban","piandan" -> Shelf
                "push","pushagent" -> Push
                "mydrive","mycloud","mypan","yundrive","clouddrive" -> Cloud
                // These implement a file directory in the provider's own component.
                // Do not map them to an unrelated local account or copy its secrets.
                "panxunlei","panguangya","pantianyi","pan123" -> RemoteDrive
                "panali" -> Ali
                "panquark" -> Quark
                "panuc" -> Uc
                "panbaidu" -> Baidu
                "webdav","webdavdiy","alist","alistdiy" -> Dav
                "emby","embydiy" -> Emby
                "jellyfin","jellyfindiy" -> Jellyfin
                "local","localfile" -> Files
                "config","configcenter","setting","settings","panconfig","aaconfig","fishconfig" -> Settings
                "fishdrive" -> Library
                "wallpaper","wpbzm" -> Wallpaper
                "wogg","newwogg","ainewwogg","mogg","fishcloud","pomo","seedhub","ypanso","bpanso","kkss","uuss","s_zps","fishps","aliso","yunpan" -> CloudPlayback
                else -> Standard
            }
        }
    }
}
