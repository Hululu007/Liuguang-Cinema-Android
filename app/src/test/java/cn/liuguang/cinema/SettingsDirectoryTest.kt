package cn.liuguang.cinema

import cn.liuguang.cinema.ui.SettingsDirectory
import cn.liuguang.cinema.ui.playbackGroups
import org.junit.Assert.*
import org.junit.Test

class SettingsDirectoryTest {
    @Test fun commonTasksOpenTheirOwningSection() {
        val targets = listOf(
            Triple(Screen.PlayerSettings,"common","弱网优化 自动画质 解码方式 画中画 应用内小窗 迷你窗口"),
            Triple(Screen.PlayerSettings,"control","续播 片头 片尾 临时加速 倍速"),
            Triple(Screen.PlayerSettings,"picture","HDR 画面比例 清晰度增强 色彩还原"),
            Triple(Screen.PlayerSettings,"network","线路 UA 预存 缓冲 净化 M3U8 广告 插播"),
            Triple(Screen.PlayerSettings,"sound","音轨 同时播放"),
            Triple(Screen.Settings,"display","小屏 布局 海报 玻璃"),
            Triple(Screen.Settings,"network","网络 网盘加速 DNS DoH"),
            Triple(Screen.Settings,"discovery","预测 推荐来源 片名 并发 线程"),
            Triple(Screen.Settings,"privacy","无痕 更新"),
            Triple(Screen.Settings,"daily","字号 主题"),
            Triple(Screen.Caption,"subtitles","字幕 双语"),
            Triple(Screen.SystemAdapt,"island","超级岛 悬浮通知"),
            Triple(Screen.Ai,"language","翻译目标 语音识别"),
            Triple(Screen.Data,"report","诊断 预览并导出"),
            Triple(Screen.Data,"transfer","备份 恢复数据"),
            Triple(Screen.Data,"reset","重置")
        )
        for ((page,id,terms) in targets) for (term in terms.split(" "))
            assertEquals(term,id,SettingsDirectory.destination(page,"  ${term.lowercase()}  ")?.id)
        assertNull(SettingsDirectory.destination(Screen.PlayerSettings,""))
        assertNull(SettingsDirectory.destination(Screen.Home,"缓存"))
        assertEquals(Screen.PlayerSettings,SettingsDirectory.related(Screen.Settings,"片头").single().first)
    }

    @Test fun tvSearchOnlyReturnsAvailablePlaybackControls() {
        for (word in listOf("手势","翻面","临时加速","双击快进")) {
            assertEquals("control",SettingsDirectory.destination(Screen.PlayerSettings,word)?.id)
            assertNull(SettingsDirectory.destination(Screen.PlayerSettings,word,tv=true))
            assertTrue(SettingsDirectory.related(Screen.Settings,word,tv=true).isEmpty())
        }
        assertEquals("control",SettingsDirectory.destination(Screen.PlayerSettings,"连播",tv=true)?.id)
    }

    @Test fun exactlyOneHomePerActionAndOneGroupPerPlaybackChoice() {
        val pages = SettingsDirectory.groups.flatMap { it.second }
        assertEquals(pages.distinct(),pages)
        assertTrue(pages.containsAll(listOf(Screen.History,Screen.Favorites,Screen.SystemAdapt)))
        assertEquals(playbackGroups.keys.toList(),SettingsDirectory.topics(Screen.PlayerSettings).map { it.id })
        val keys = playbackGroups.values.flatten()
        assertEquals(keys.distinct(),keys)
        assertEquals(22,keys.size)
        assertEquals(1,keys.count { it=="playback.cleanHls" })
        assertEquals(1,keys.count { it=="player.inline" })
        assertTrue(SettingsDirectory.related(Screen.Settings," ").isEmpty())
    }
}
