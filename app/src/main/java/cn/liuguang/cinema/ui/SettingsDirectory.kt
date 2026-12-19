package cn.liuguang.cinema.ui

import cn.liuguang.cinema.CinemaModel
import cn.liuguang.cinema.Screen

/** One index for all modes. A search hit also carries the section to reveal. */
internal class SettingsTopic(val id: String, val label: String, val title: String, val hint: String, keywords: String, private val touch: String = "") {
    private val words = listOf(label,title,hint,keywords).joinToString(" ")
    fun matches(text: String, tv: Boolean = false): Boolean {
        val term = text.trim()
        return words.contains(term,ignoreCase=true) || !tv && touch.contains(term,ignoreCase=true)
    }
}

internal object SettingsDirectory {
    val shortcuts = listOf(Screen.History,Screen.Favorites,Screen.Downloads,Screen.Widgets)
    val groups = listOf(
        "观影设置" to listOf(Screen.PlayerSettings,Screen.Settings,Screen.Caption),
        "我的内容" to shortcuts,
        "片源与账号" to listOf(Screen.Sources,Screen.Cloud,Screen.Bili,Screen.Server),
        "设备与服务" to listOf(Screen.Link,Screen.Cast,Screen.Ai),
        "系统与数据" to listOf(Screen.SystemAdapt,Screen.Data,Screen.About)
    )
    private val topics = mapOf(
        Screen.PlayerSettings to listOf(
            SettingsTopic("common","常用","常用播放设置","解码、画质与后台","自动画质 应用内小窗 迷你窗口 边看边逛 后台播放 核心 播放器 EXO IJK 软解 硬解 解码方式 自动解码 弱网优化 卡顿 自适应码率 画中画 锁屏 保留声音"),
            SettingsTopic("picture","画面","画面与显示","画幅、渲染与色彩","缩放比例 拉伸 裁切 渲染方式 画面比例 Surface Texture HDR 输出 杜比视界 SDR 色彩还原 清晰度增强 隧道模式"),
            SettingsTopic("sound","音轨","声音与字幕","音轨偏好、弹幕与字幕","音频 同时播放 AAC 优先 弹幕加载 字幕样式 歌词 多应用 混音"),
            SettingsTopic("network","网络","线路与缓冲","换源、净化与缓冲","线路播放 选集 重连 下载 卡顿 缓冲时间 预存与回拖 预加载 UA User-Agent 请求头 预取 M3U8 HLS 广告净化 插播 重复片段"),
            SettingsTopic("control","操作","续播与操作","片头片尾与倍速","默认倍速 跳过片头 跳过片尾 自动连播 防止息屏 断点续播 拖动预览",touch="手势 翻面暂停 长按临时加速 亮度 音量 双击快进 后退")
        ),
        Screen.Settings to listOf(
            SettingsTopic("daily","主题","主题与字号","浅色、深色和文字大小","常用偏好 深色 浅色 跟随系统 经典 晴夏 夏夜 字体大小 界面字号"),
            SettingsTopic("display","界面","布局与动效","设备模式、海报与玻璃","外观 字体样式 选择字体 字形 玻璃材质与光效 倾斜 海报大小 卡片 减少动画 电视 平板 手机 小屏 布局模式 遥控器 键盘 方向键 屏幕"),
            SettingsTopic("discovery","搜索","搜索与推荐","搜索并发、预测与推荐","搜索线程 线程数 并发搜索 跨站搜索并发 聚合 换源 请求 上限 搜索发现 片名建议 在线建议 豆瓣 热门电影 影片 站点搜索预测 评分 推荐来源"),
            SettingsTopic("network","网络","网络与网盘","DNS 与网盘加速","预读参数 分块 大小 局域网 网络权限 投屏 设备联动 公网备用解析 DoH 阿里 腾讯 114 360 百度 网盘安全播放加速 预读 分块 多线程"),
            SettingsTopic("privacy","隐私","隐私与系统","无痕浏览、数据与更新","清理 清除搜索记录 数据管理 自动检查更新 启动 版本 系统权限与设备适配")
        ),
        Screen.Caption to listOf(
            SettingsTopic("comments","弹幕","弹幕样式","字号、透明度与屏蔽","默认显示弹幕 速度 大小 范围 密度 轨道 过滤 位置 延迟 时间 同步 颜色 描边"),
            SettingsTopic("subtitles","字幕","字幕显示","自动加载、样式与智能字幕","外部字幕 随片字幕 字幕字号 字幕颜色 字幕位置 底色 字体大小 实时转写 双语 翻译 SRT 校时 在线匹配"),
            SettingsTopic("account","账号","在线弹幕","弹弹play 账号与连接","接口 中继 测试 连接 认证")
        ),
        Screen.Data to listOf(
            SettingsTopic("storage","空间","存储空间","海报、缓存与下载","清理 预存 目录 搜索记录 图片缓存 离线"),
            SettingsTopic("transfer","迁移","备份与迁移","加密备份、恢复与同步","创建备份 恢复数据 Windows 电脑联动 导入 导出"),
            SettingsTopic("report","诊断","播放诊断","播放性能与诊断记录","错误 日志 预览并导出 导出诊断 卡顿 丢帧"),
            SettingsTopic("reset","重置","恢复默认","重置本机偏好","恢复默认设置 重置设置 还原偏好")
        ),
        Screen.SystemAdapt to listOf(
            SettingsTopic("permissions","权限","应用权限","媒体存储、系统授权","权限管理 相机 识别 蓝牙 通知 下载目录 局域网 文件夹 访问"),
            SettingsTopic("island","提醒","通知与实时状态","超级岛、通知与电池","澎湃 小米 焦点通知 后台 实时活动 自启动 悬浮通知"),
            SettingsTopic("widgets","桌面","桌面小部件","继续观看与快捷入口","小组件 桌面快捷方式 小部件"),
            SettingsTopic("device","设备","设备与系统","设备信息与系统设置","机型 版本 屏幕 安卓 设备适配 系统设置直达")
        ),
        Screen.Ai to listOf(
            SettingsTopic("setup","服务","服务与密钥","服务区域与 API Key","百炼 费用 地区 账号 连接"),
            SettingsTopic("language","语言","转写与翻译","语种与双语字幕","实时字幕翻译 源语言 目标语言 语音识别 音频语言 翻译模型 翻译目标 Qwen Paraformer"),
            SettingsTopic("export","导出","生成与导出","选择音视频、导出字幕","文件 SRT")
        )
    )

    fun topics(page: Screen): List<SettingsTopic> = topics.getValue(page)
    fun destination(page: Screen, query: String, tv: Boolean = false): SettingsTopic? {
        val term = query.trim()
        if (term.isEmpty()) return null
        val all = topics[page] ?: return null
        return all.firstOrNull { it.label == term || it.title == term } ?: all.firstOrNull { it.matches(term,tv) }
    }
    fun related(origin: Screen, query: String, tv: Boolean = false): List<Pair<Screen,SettingsTopic>> =
        topics.keys.filterNot { it == origin }.mapNotNull { page ->
            destination(page,query,tv)?.let { page to it }
        }
    fun result(item: Preference, query: String, tv: Boolean = false): Preference? {
        val text = query.trim()
        if (text.isEmpty()) return item
        val target = destination(item.page,text,tv)
        return when {
            target != null -> item.copy(note=target.title+" · "+target.hint, topic=target.id)
            item.page.title.contains(text,true) || item.note.contains(text,true) -> item
            else -> null
        }
    }
}

internal fun Preference.open(model: CinemaModel) {
    model.openSetting(page,topic)
}
