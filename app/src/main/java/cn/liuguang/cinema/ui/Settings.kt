package cn.liuguang.cinema.ui

import android.content.Context
import android.content.Intent
import androidx.core.net.toUri
import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.grid.*
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.Article
import androidx.compose.material.icons.automirrored.outlined.OpenInNew
import androidx.compose.material.icons.outlined.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.*
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import cn.liuguang.cinema.*
import cn.liuguang.cinema.BuildConfig
import cn.liuguang.cinema.data.*
import cn.liuguang.cinema.link.LinkService
import kotlinx.coroutines.*

internal data class Preference(val page: Screen, val icon: ImageVector, val note: String)
@Composable fun Mine(model: CinemaModel) {
    val layout = LocalLayout.current
    val status by LinkService.status.collectAsState()
    val repos by model.catalog.entries.collectAsState()
    val items = listOf(
        Preference(Screen.Sources, Icons.Outlined.Layers, "${repos.size} 个仓库 · ${repos.sumOf { it.sites.size }} 个站点"),
        Preference(Screen.Link, Icons.Outlined.Devices, status.ifBlank { "连接 Windows 电脑" }),
        Preference(Screen.Widgets, Icons.Outlined.Widgets, "精选、脚本和订阅"),
        Preference(Screen.Cast, Icons.Outlined.Cast, "发送、接收与配对"),
        Preference(Screen.Downloads, Icons.Outlined.Download, "下载队列与离线播放"),
        Preference(Screen.PlayerSettings, Icons.Outlined.Tune, "EXO 与 IJK、解码、渲染与缓冲"),
        Preference(Screen.Settings, Icons.Outlined.Palette, "主题、字号、片头片尾和隐私"),
        Preference(Screen.Caption, Icons.Outlined.ClosedCaption, "字号、透明度与屏蔽"),
        Preference(Screen.Ai, Icons.Outlined.Translate, "语音转写、翻译与双语字幕"),
        Preference(Screen.Server, Icons.Outlined.Dns, "WebDAV、Jellyfin 和 Emby"),
        Preference(Screen.Cloud, Icons.Outlined.Cloud, "连接个人网盘"),
        Preference(Screen.Bili, Icons.Outlined.SmartDisplay, "收藏、追番与追剧"),
        Preference(Screen.Data, Icons.Outlined.Storage, "缓存、加密备份、恢复与播放诊断"),
        Preference(Screen.SystemAdapt, Icons.Outlined.AdminPanelSettings, "澎湃OS 超级岛、权限与小部件"),
        Preference(Screen.About, Icons.Outlined.Info, "版本 ${BuildConfig.VERSION_NAME} · 许可与帮助")
    )
    when {
        !layout.rail -> PhoneMine(model,items)
        layout.tv -> TvRoom(model,items)
        else -> TabletRoom(model,items)
    }
}

@Composable internal fun SavedToggle(model: CinemaModel, key: String, label: String, text: String = "", initial: Boolean = false) {
    val enabled by produceState(model.store.flag(key, initial), model, key) {
        model.store.revision.collect { value = model.store.flag(key, initial) }
    }
    Toggle(label, text, enabled) {
        if (key=="private") model.privacy(it) else model.store.put(key, it)
    }
}

@Composable internal fun SavedChoice(model: CinemaModel, key: String, title: String, choices: List<String>,
                                    values: List<String> = choices, initial: String = values.first()) {
    val value by produceState(model.store.string(key, initial), model, key) {
        model.store.revision.collect { value = model.store.string(key, initial) }
    }
    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
        Text(title, style = typography.titleMedium)
        Tags(choices, values.indexOf(value)) { model.store.put(key, values[it]) }
    }
}

@Composable internal fun PublicDnsPreference(model: CinemaModel) {
    Section("公网 DNS 解析")
    val keys = PublicLookup.providers.map { it.first }
    val labels = PublicLookup.providers.map { it.second }
    var value by remember { mutableStateOf(Net.lookup.provider) }
    Tags(labels,keys.indexOf(value).coerceAtLeast(0)) { i ->
        value = keys[i]
        Net.lookup.configure(value)
        model.store.put(PublicLookup.KEY,value)
    }
    Text("系统无法解析公开域名时，可将域名发给所选服务查询。支持系统默认、阿里 DoH、腾讯 DoH、114 DNS、360 DNS、百度 DNS；不改变局域网、投屏或联动地址。", style = typography.bodySmall)
}

@Composable internal fun CloudAccelerationSettings(model: CinemaModel, heading: Boolean = true) {
    val store = model.store
    val revision by store.revision.collectAsState()
    if (heading) Section("网盘安全播放加速")
    var threads by remember(revision) { mutableStateOf(CloudSettings.read(store).threads.toString()) }
    var chunk by remember(revision) { mutableStateOf(CloudSettings.read(store).chunkMb.toString()) }
    Panel {
        SavedToggle(model, CloudSettings.ACCEL, "启用预读加速",
            "为网盘直链增加缓冲并按并发上限读取；限流或弱网时自动退回普通播放", CloudSettings.DEFAULT_ACCEL)
        Column(Modifier.fillMaxWidth().padding(horizontal = 10.dp, vertical = 6.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            Field("并发连接数（1-6）", threads, number = true, limit = 1) {
                threads = it
                it.toIntOrNull()?.takeIf { value -> value in 1..6 }?.let { value -> store.put(CloudSettings.THREADS, value.toString()) }
            }
            if (threads.toIntOrNull() !in 1..6) Text("请输入 1 到 6",color=palette.error,style=typography.bodySmall)
            Field("预读分块（1-8 MB）", chunk, number = true, limit = 1) {
                chunk = it
                it.toIntOrNull()?.takeIf { value -> value in 1..8 }?.let { value -> store.put(CloudSettings.CHUNK, value.toString()) }
            }
            if (chunk.toIntOrNull() !in 1..8) Text("请输入 1 到 8",color=palette.error,style=typography.bodySmall)
            Text("默认值：启用预读加速、并发 3、分块 2 MB。设置仅保存在本机。",style=typography.bodySmall,color=palette.onSurfaceVariant)
            TextButton({
                CloudSettings.reset(store)
                threads = CloudSettings.DEFAULT_THREADS.toString()
                chunk = CloudSettings.DEFAULT_CHUNK.toString()
                model.alert("已恢复默认网盘加速设置")
            }) { Text("恢复默认") }
        }
    }
}

@Composable private fun SearchConcurrencyPreference(model: CinemaModel) {
    val store = model.store
    val revision by store.revision.collectAsState()
    var value by remember(revision) { mutableStateOf(SearchSettings.read(store).toString()) }
    Panel {
        Column(Modifier.fillMaxWidth().padding(horizontal = 10.dp, vertical = 8.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Field("跨站搜索并发（1-36）", value, number = true, limit = 2) {
                value = it
                it.toIntOrNull()?.takeIf { number -> number in 1..36 }?.let { number ->
                    store.put(SearchSettings.KEY, number.toString())
                }
            }
            if (value.toIntOrNull() !in 1..36) Text("请输入 1 到 36",color=palette.error,style=typography.bodySmall)
            Text("默认 8。仅影响聚合搜索与查找换源的站点并发请求数。",style=typography.bodySmall,color=palette.onSurfaceVariant)
        }
    }
}

@Composable fun Preferences(model: CinemaModel) {
    val store = model.store
    fun percent(value: Float) = "%.2f".format(java.util.Locale.ROOT,value*100).trimEnd('0').trimEnd('.')
    val linked by store.syncedPreferences.collectAsState()
    var scale by remember(linked) { mutableStateOf(percent(model.textScale)) }
    var start by remember { mutableStateOf(store.string("intro", "0")) }
    var end by remember { mutableStateOf(store.string("outro", "0")) }
    var term by rememberSaveable { mutableStateOf("") }
    fun match(section: String) = section.contains(term, true)
    FormPage(model, Screen.Settings.title) {
        Field("搜索设置", term, limit = 50) { term = it }
        if (match("外观 主题 经典深浅色 夏夜 晴夏 跟随系统 动画 玻璃 光效 字号 大小 字体 卡片 海报 电视 遥控器 键盘 方向键 屏幕 布局 平板 手机 小屏 自动")) {
            ThemeGallery(model.appearance) { name ->
                model.appearance = name
                store.put("theme",name)
            }
            Panel { LayoutPicker(model) }
            Panel {
                Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text("流光影院", style = typography.headlineMedium)
                    Text("预览字号和对比度，跟随设备的无障碍设置。", style = typography.bodyMedium)
                    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(16.dp)) {
                        Slider(model.textScale * 100f, {
                            model.textScale = kotlin.math.round(it*100)/10000f
                            scale = percent(model.textScale)
                        }, Modifier.weight(1f), valueRange = 90f..125f,
                            onValueChangeFinished = { store.put("scale", model.textScale) })
                        Box(Modifier.width(112.dp)) {
                            Field("字号 %", scale, decimal = true, limit = 6) { raw ->
                                scale = raw
                                raw.toFloatOrNull()?.takeIf { it in 90f..125f }?.let {
                                    model.textScale = it / 100f; store.put("scale", model.textScale)
                                }
                            }
                        }
                    }
                    if ((scale.toFloatOrNull() ?: 0f) !in 90f..125f) Text("请输入 90 到 125", color = palette.error)
                    Text("玻璃材质与光效", style = typography.titleMedium)
                    val optics = listOf("auto", "rest", "off")
                    Tags(listOf("自动", "静态玻璃", "关闭"), optics.indexOf(model.optics)) {
                        model.optics = optics[it]
                        store.put("optics", model.optics)
                    }
                    Text("自动模式跟随触点和遥控器焦点。省电、低内存或减少动画时保留静态玻璃，高对比度下使用实色。",
                        style = typography.bodySmall, color = palette.onSurfaceVariant)
                    if (!LocalLayout.current.tv && model.optics == "auto")
                        Toggle("倾斜时移动高光","浏览时跟随手机角度，播放和后台不采样。",model.tilt) {
                            model.tilt = it
                            store.put("tilt",it)
                        }
                    Text("海报大小", style = typography.titleMedium)
                    val sizes = listOf("小","中","大")
                    Tags(sizes, sizes.indexOf(model.zoom)) { model.zoom = sizes[it]; store.put("size", model.zoom) }
                }

                FontChooser(model)
                Toggle("减少动画", "保留焦点、选中和错误提示", model.reduced) { model.reduced = it; store.put("motion", it) }
            }
        }
        if (match("播放 解码 自动 硬解 软解 音视频 倍速 手势 快进 后退 片头 片尾 连播 字幕 预览 后台 画中画 防息屏")) {
            Section("播放")
            SavedChoice(model, "decoder", "解码优先级", listOf("自动", "偏好硬解", "偏好软解"), listOf("auto", "hardware", "soft"), "hardware")
            Text("按设备可用解码器依次尝试，下次创建播放器时生效。", style = typography.bodySmall, color = palette.onSurfaceVariant)
            SavedToggle(model,"gestureBoost","长按临时加速","松开后恢复原倍速",true)
            SavedToggle(model,"gestureLight","竖滑调亮度和音量","左侧调当前窗口，右侧调播放器音量",true)
            SavedChoice(model, "seek", "双击快进与后退", listOf("5 秒","10 秒","15 秒","30 秒"), listOf("5","10","15","30"))
            SavedChoice(model, "speed", "默认倍速", listOf("0.5","0.75","1.0","1.25","1.5","1.75","2.0","2.5","3.0"), initial = "1.0")
            Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                Box(Modifier.weight(1f)) {
                    Field("跳过片头（秒）", start, number = true, limit = 3) {
                        start = it; store.put("intro", it.toIntOrNull()?.coerceAtMost(600) ?: 0)
                    }
                }
                Box(Modifier.weight(1f)) {
                    Field("跳过片尾（秒）", end, number = true, limit = 3) {
                        end = it; store.put("outro", it.toIntOrNull()?.coerceAtMost(600) ?: 0)
                    }
                }
            }
            Text("可设置 0 至 600 秒。续看优先使用断点，片尾跳转需要开启自动连播。", style = typography.bodySmall)
            Panel {
                SavedToggle(model, "resume", "断点续播", "播放时从上次观看的位置继续", true)
                SavedToggle(model, "next", "自动连播", "播完后切换下一集", true)
                SavedToggle(model, "awake", "防止息屏", "打开播放器时保持屏幕唤醒", true)
                Entry("播放设置", "核心、解码方式、画中画与缓冲策略", Icons.Outlined.Tune) { model.go(Screen.PlayerSettings) }
                SavedToggle(model, "netPreview", "在线文件拖动预览", "兼容的直链可能消耗额外流量。离线和需要认证的链接不发起预览请求")
                Entry("字幕与弹幕", "样式、屏蔽和智能字幕", Icons.Outlined.ClosedCaption) { model.go(Screen.Caption) }
            }
        }
        if (match("网络 局域网 权限 联动 电视 投屏"))
            localAccess("需要访问家庭服务器、投屏或连接电脑时，可以在此授权。")
        if (match("网络 备用解析 DNS DoH 阿里 腾讯 114 360 百度 并发 跨站 搜索并发 网盘 加速 预读 分块")) {
            PublicDnsPreference(model)
            Section("跨站搜索并发")
            SearchConcurrencyPreference(model)
            CloudAccelerationSettings(model)
        }
        if (match("搜索 片名 建议 影片 豆瓣 热门 电影 推荐")) {
            Section("搜索发现")
            Panel {
                SavedToggle(model,FilmDiscovery.POPULAR,"豆瓣热门电影","在搜索页读取公开片单，本地匹配片名。无痕时暂停")
                SavedToggle(model,FilmDiscovery.SUGGEST,"在线片名建议","输入时把关键词发给豆瓣，结果只在当前页显示。无痕时暂停")
                SavedToggle(model,"douban.enabled","豆瓣封面与评分","为目录和详情补全豆瓣封面与评分，无痕时暂停",true)
            }
            SavedChoice(model,"vod.recommendations","推荐来源",listOf("站点推荐","豆瓣推荐"),listOf("0","1"),"0")
        }
        if (match("更新 自动检查更新 启动 版本")) {
            Section("更新")
            Panel {
                SavedToggle(model,"updates.autoCheck","启动时自动检查更新","默认开启；无痕或离线时跳过，冷启动静默检查一次",true)
            }
        }
        if (match("系统 权限 澎湃 小米 超级岛 焦点通知 电池 通知 相机 蓝牙 局域网 悬浮窗 小部件 适配")) {
            Section("系统权限与设备适配")
            Panel {
                Entry("系统权限与设备适配", "澎湃OS 超级岛、通知、电池白名单、权限直达与桌面小部件",
                    Icons.Outlined.AdminPanelSettings) { model.go(Screen.SystemAdapt) }
            }
        }
        if (match("隐私 无痕 历史 搜索记录 图片缓存 清理 备份 恢复 诊断")) {
            Section("隐私与数据")
            Panel {
                SavedToggle(model, "private", "无痕浏览", "暂停记录新的播放进度、观看和搜索历史")
                Entry("清除搜索记录", "不影响播放进度和收藏", Icons.Outlined.SearchOff) { store.put("searches", null); model.alert("已清除搜索记录") }
                Entry("数据管理", "缓存、备份、恢复与诊断", Icons.Outlined.Storage) { model.go(Screen.Data) }
            }
        }
        if (term.isNotEmpty()) TextButton({ term = "" }) { Text("显示全部设置") }
    }

}

private const val repository = "https://github.com/binchen6/Liuguang-Cinema-Android"
fun launchBrowser(context: Context, model: CinemaModel, link: String) {
    if (!link.web()) { model.alert("链接格式不正确"); return }
    runCatching { context.startActivity(Intent(Intent.ACTION_VIEW, link.toUri()).addCategory(Intent.CATEGORY_BROWSABLE)) }
        .onFailure { model.alert("系统没有可用浏览器") }
}

@Composable fun About(model: CinemaModel) {
    val context = LocalContext.current
    var document by remember { mutableStateOf("") }
    var downloadCode by remember { mutableStateOf(false) }
    val tv = LocalLayout.current.tv
    val initial = remember { FocusRequester() }
    val releases = @Composable { UpdatePanel(model,initial) { downloadCode=true } }
    val documents = @Composable {
        Panel {
            Entry("MiSans 字体授权", "本应用使用 MiSans VF 4.009，查看小米官方许可", Icons.Outlined.FontDownload) {
                launchBrowser(context, model, "https://hyperos.mi.com/font-download/MiSans%E5%AD%97%E4%BD%93%E7%9F%A5%E8%AF%86%E4%BA%A7%E6%9D%83%E8%AE%B8%E5%8F%AF%E5%8D%8F%E8%AE%AE.pdf")
            }
            listOf("用户协议","免责声明","开源许可","第三方组件","第三方许可原文").forEach { file ->
                Entry(file, "离线阅读", Icons.AutoMirrored.Outlined.Article) { document = file }
            }
        }
    }
    if (tv) LaunchedEffect(initial, LocalLayout.current.rail) {
        withFrameNanos { }
        if (model.screen == Screen.About) initial.requestFocus()
    }
    if (tv && LocalLayout.current.rail) TvAbout(model,releases,documents) {
        launchBrowser(context,model,repository)
    } else FormPage(model, Screen.About.title) {
        Hero(Film("about", "app", "流光影院", remark = "Android ${BuildConfig.VERSION_NAME}"), action = "查看源码") {
            launchBrowser(context, model, repository)
        }
        Section("版本 ${BuildConfig.VERSION_NAME} · ${BuildConfig.VERSION_CODE}")
        Text("默认不提供片源。只导入你有权访问的媒体与信任的组件。账号和配对信息保存在本机，不与电脑同步。")
        releases()
        Section("快捷操作")
        if (LocalLayout.current.tv) {
            Text("点播时按下键选集。按菜单键，或在播放键上长按确定，调清晰度、倍速、解码和渲染。左右预览，确定跳转，返回取消。")
            Text("数字键输入集数或频道号，左键退格，确认才切换。直播收起播放控件后，上下键换台。")
            Text("片架上左右选片，上下换分类，菜单键浏览片架。仓库按钮按下键切换站点，长按确定刷新。")
        } else Text("双击画面两侧快退或快进。空格播放与暂停，P 选集，A 切换比例，D 切换弹幕，M 静音，I 查看媒体信息。")
        documents()
    }
    if (document.isNotBlank()) LegalReader(document) { document = "" }
    if (downloadCode) ReleaseCode("$repository/releases/latest",{ downloadCode=false }) {
        launchBrowser(context,model,"$repository/releases/latest")
    }
}
