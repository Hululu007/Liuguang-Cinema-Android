package cn.liuguang.cinema

import androidx.compose.foundation.layout.*
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import cn.liuguang.cinema.ui.SettingSummary
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test

class SettingSummaryDeviceTest {
    @get:Rule val ui = createComposeRule()

    private fun measured(label: String): TextLayoutResult {
        val results = mutableListOf<TextLayoutResult>()
        ui.onNodeWithText(label).assertIsDisplayed()
            .performSemanticsAction(SemanticsActions.GetTextLayoutResult) { it(results) }
        return results.single().also { layout ->
            // A paragraph can retain the full flow width even when the composable wraps
            // its content. Check actual line extents, last offset and ellipses.
            assertFalse("Height exceeded for $label",layout.didOverflowHeight)
            assertEquals(label.length,layout.getLineEnd(layout.lineCount - 1,visibleEnd = true))
            repeat(layout.lineCount) { line ->
                assertFalse(layout.isLineEllipsized(line))
                assertTrue("$label left",layout.getLineLeft(line) >= -1f)
                assertTrue("$label right",layout.getLineRight(line) <= layout.size.width + 1f)
            }
        }
    }

    private fun verify(caption:String, note:String, width:Int, below:Boolean,
                       scale:Float=1f, stacked:Boolean=false) {
        ui.setContent {
            CompositionLocalProvider(LocalDensity provides Density(LocalDensity.current.density,scale)) {
                MaterialTheme {
                    SettingSummary(caption,note,stacked,Modifier.width(width.dp))
                }
            }
        }
        assertEquals(1,measured(caption).lineCount)
        val description = measured(note)
        if (stacked) assertTrue(description.lineCount > 2)
        val title = ui.onNodeWithText(caption).getUnclippedBoundsInRoot()
        val value = ui.onNodeWithText(note).getUnclippedBoundsInRoot()
        if (below) assertTrue("$title then $value",value.top >= title.bottom)
        else {
            assertTrue("Separate horizontal labels",value.left >= title.right)
            assertTrue("A single row",value.top < title.bottom && value.bottom > title.top)
        }
    }

    @Test fun repositoryTotalsAreReadableInNarrowPanes() =
        verify("片源管理","8 个仓库 · 643 个站点",158,true)

    @Test fun shortValuesStayBesideTheirCaption() =
        verify("播放设置","EXO · 硬解",270,false)

    @Test fun whenSpaceIsTightTheNoteMovesBeforeTheTitleWraps() =
        verify("关于流光影院","版本 3.0.1 · 许可与帮助",186,true)

    @Test fun narrowSummaryAvoidsASingleTrailingCharacter() {
        val totals = "1 个仓库 · 127 个站点"
        ui.setContent {
            MaterialTheme {
                SettingSummary("片源管理",totals,true,Modifier.width(106.dp))
            }
        }
        val layout = measured(totals)
        assertEquals(2,layout.lineCount)
        val lastLine = totals.substring(layout.getLineStart(1)).trim()
        assertTrue("Last line: $lastLine",lastLine.endsWith("站点"))
    }

    @Test fun enlargedConnectionDetailsCanUseMoreThanTwoLines() =
        verify("站点解析深度联动","已连接 放映室的电脑 Cinema-Upgrade-QA 影视资料库 4K 工作站 · 局域网 · 643 个站点",240,true,1.5f,true)
}
