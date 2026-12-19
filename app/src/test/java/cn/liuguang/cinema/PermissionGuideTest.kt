package cn.liuguang.cinema

import cn.liuguang.cinema.platform.SystemIntegration
import cn.liuguang.cinema.ui.PermissionGuide
import cn.liuguang.cinema.ui.PermissionUse
import org.junit.Assert.*
import org.junit.Test

class PermissionGuideTest {
    @Test fun explicitConsentIsSingleUseAndDismissalDoesNotRequest() {
        val gate = PermissionGuide()
        var calls = 0
        var skips = 0
        gate.explain(PermissionUse.Login,skip = { skips++ }) { calls++ }
        val first = requireNotNull(gate.current)
        assertEquals(0,calls)
        gate.explain(PermissionUse.Install,settings=true) { calls+=10 }
        assertSame(first,gate.current)
        gate.skip(first)
        gate.accept(first)
        assertEquals(0,calls)
        assertEquals(1,skips)
        gate.explain(PermissionUse.Camera) { calls++ }
        val second = requireNotNull(gate.current)
        gate.dismiss(second)
        gate.accept(second)
        assertEquals(0,calls)
        gate.explain(PermissionUse.Return,settings=true) { calls++ }
        val third = requireNotNull(gate.current)
        assertTrue(third.settings)
        gate.accept(third)
        gate.accept(third)
        assertEquals(1,calls)
        assertNull(gate.current)
    }

    @Test fun restrictedTvSettingsStopAtTheFirstAvailableScreen() {
        val tried=mutableListOf<String>()
        val choices=listOf("channel","application","apps","settings")
        assertTrue(SystemIntegration.firstAvailable(choices) {
            tried+=it
            when (it) {
                "channel" -> throw SecurityException("disabled by television")
                "application" -> false
                else -> true
            }
        })
        assertEquals(choices.take(3),tried)
        assertFalse(SystemIntegration.firstAvailable(choices) { throw IllegalStateException() })
        assertFalse(SystemIntegration.firstAvailable(choices) { false })
    }

    @Test fun eachPermissionExplainsItsOwnScopeAndAlternative() {
        for (use in PermissionUse.entries) {
            assertTrue(use.purpose.length > 8)
            assertTrue(use.alternative.length > 8)
        }
        assertEquals(PermissionUse.HeadsUp.title,"悬浮通知")
        assertEquals(PermissionUse.Overlay,PermissionUse.forKey(SystemIntegration.PERM_OVERLAY))
        assertEquals(PermissionUse.DownloadFolder,PermissionUse.forKey(SystemIntegration.PERM_FILES))
        assertEquals(PermissionUse.Lan,PermissionUse.forKey(SystemIntegration.PERM_LOCAL_NETWORK))
        assertEquals(PermissionUse.Nearby,PermissionUse.forKey(SystemIntegration.PERM_BLUETOOTH))
    }
}
