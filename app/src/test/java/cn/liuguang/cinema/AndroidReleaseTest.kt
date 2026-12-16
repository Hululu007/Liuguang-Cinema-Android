package cn.liuguang.cinema

import cn.liuguang.cinema.data.AndroidRelease
import cn.liuguang.cinema.data.UserProblem
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class AndroidReleaseTest {
    private fun response(tag: String) = JSONObject().put("tag_name",tag).put("prerelease",false).put("draft",false)
    @Test fun compareFullNumericComponents() {
        assertEquals(AndroidRelease("3.0",30000),AndroidRelease.read(response("v3.0")))
        assertEquals(31012,AndroidRelease.read(response("3.10.12")).code)
        assertEquals(30009,AndroidRelease.read(response("v3.0.9")).code)
    }
    @Test fun rejectMalformedOrUnpublished() {
        for (tag in listOf("v3..2","v3.1-rc.1","v3.0.0.1","v3.02","v3.100","v3.0.100","v999999.0", "3.0/redirect","v3.0+test")) {
            assertThrows(UserProblem::class.java) { AndroidRelease.read(response(tag)) }
        }
        for (flag in listOf("draft","prerelease")) {
            assertThrows(UserProblem::class.java) { AndroidRelease.read(response("v3.1").put(flag,true)) }
            assertThrows(UserProblem::class.java) { AndroidRelease.read(response("v3.1").apply { remove(flag) }) }
        }
    }
}
