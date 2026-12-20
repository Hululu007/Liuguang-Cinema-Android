package cn.liuguang.cinema

import org.junit.Assert.assertEquals
import org.junit.Test

/** Pure comparison fixtures. No account, server, repository or device state. */
class ManifestComparisonTest {
    private fun vector(vararg changed: Int): List<String> {
        val fields = List(8) { i -> if (i+1 in changed) "b" else "a" }
        return listOf(fields.joinToString("")) + fields
    }

    @Test fun exactRowsRetainMultiplicityAndOrder() {
        val a = vector()
        val b = vector(3)
        assertEquals(listOf("0,1,0,0","1,0,0,0","2,2,0,0","-1,3,0,5"),
            ManifestComparison.compare(listOf(a,b,a),listOf(b,a,a,a)))
        assertEquals(listOf("0,-1,0,5"),ManifestComparison.compare(listOf(a),emptyList()))
        assertEquals(emptyList<String>(),ManifestComparison.compare(emptyList(),emptyList()))
    }

    @Test fun everyFieldUsesItsDeclaredBitAndOnlyUniqueAnchorsPair() {
        for (field in 1..8) {
            val method = when (field) { 1 -> 2; 2 -> 3; else -> 1 }
            assertEquals(listOf("0,0,${1 shl (field-1)},$method"),
                ManifestComparison.compare(listOf(vector(field)),listOf(vector())))
        }
        // The same source, key and API recur twice. Do not pair those rows
        // as unique, even though one changed only ext and the other a header.
        assertEquals(listOf("0,0,64,4","1,1,128,4"),ManifestComparison.compare(
            listOf(vector(7),vector(8)),listOf(vector(),vector())))
        assertEquals(listOf("0,0,255,4"),ManifestComparison.compare(
            listOf(vector(1,2,3,4,5,6,7,8)),listOf(vector())))
    }

    @Test(expected=IllegalStateException::class) fun inconsistentFullIdentityIsRejected() {
        val wrong = vector().toMutableList().apply { this[0] = "different" }
        ManifestComparison.compare(listOf(vector()),listOf(wrong))
    }
}
