package cn.liuguang.cinema

import cn.liuguang.cinema.ui.scannerUsesWindow
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ScannerMotionTest {
    @Test fun sharedViewBoundsUseTheSystemCoordinateContract() {
        for (value in listOf(null,"","rect","rect|View bounds...","rect|SCREEN|window description","rect| screen |WINDOW")) {
            assertFalse(value,scannerUsesWindow(value))
        }
        for (value in listOf("rect|WINDOW|View bounds","rect| window |View bounds","rect|legacy window coordinates")) {
            assertTrue(value,scannerUsesWindow(value))
        }
    }
}
