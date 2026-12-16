package cn.liuguang.cinema

import cn.liuguang.cinema.data.LayoutMode
import cn.liuguang.cinema.data.LocalNetwork
import org.junit.Assert.*
import org.junit.Test

class AdaptiveWindowTest {
    @Test fun chooseFromUsableWindow() {
        val cases = listOf(
            Triple(280,600,LayoutMode.Small), Triple(320,720,LayoutMode.Small),
            Triple(360,640,LayoutMode.Small), Triple(360,780,LayoutMode.Phone),
            Triple(393,852,LayoutMode.Phone), Triple(412,915,LayoutMode.Phone),
            Triple(480,960,LayoutMode.Phone), Triple(600,932,LayoutMode.Tablet),
            Triple(700,800,LayoutMode.Tablet), Triple(1000,800,LayoutMode.Tablet)
        )
        for((width,height,mode) in cases) {
            for((w,h) in listOf(width to height,height to width)) {
                assertEquals("$w × $h",mode,LayoutMode.Auto.resolve(w.toFloat(),h.toFloat(),false))
                assertEquals(LayoutMode.Tv,LayoutMode.Auto.resolve(w.toFloat(),h.toFloat(),true))
            }
        }
        assertEquals(LayoutMode.Small,LayoutMode.Auto.resolve(380f,800f,false,1.35f))
        assertEquals(LayoutMode.Tablet,LayoutMode.Auto.resolve(880f,520f,false))
        assertEquals(LayoutMode.Phone,LayoutMode.Auto.resolve(840f,415f,false))
    }
    @Test fun storedModeIsExplicitEvenWhenResized() {
        assertEquals(LayoutMode.Auto,LayoutMode.read("legacy"))
        for(mode in LayoutMode.entries.filterNot { it == LayoutMode.Auto }) {
            assertEquals(mode,LayoutMode.read(mode.name))
            assertEquals(mode,mode.resolve(1440f,1080f,true))
            assertEquals(mode,mode.resolve(280f,530f,false,1.9f))
        }
    }
    @Test fun localNetworkHintCanBeShownBeforeAnyIo() {
        for(host in listOf("192.168.1.1","10.8.0.2","172.16.0.2","169.254.6.9","239.3.1.2","movie.lan",
            "media.local.","tv.home.arpa","localbox","[fd20::123]","[fe80::12]","[ff02::1]")) {
            assertTrue(host,LocalNetwork.address("https://$host:2026/path"))
            assertTrue(host,LocalNetwork.address("rtsp://$host/cam"))
        }
        for(host in listOf("127.0.0.1","localhost","api.localhost","[::1]","172.32.0.1","192.0.2.22","8.8.8.8",
            "cdn.example.org","local.test","[2001:db8::2]")) {
            assertFalse(host,LocalNetwork.address("https://$host/a?url=192.168.0.1"))
        }
        assertFalse(LocalNetwork.address("file:///sdcard/local"))
        assertFalse(LocalNetwork.address("https://192.168.0.1@example.org"))
        assertFalse(LocalNetwork.address("   "))
    }
}
