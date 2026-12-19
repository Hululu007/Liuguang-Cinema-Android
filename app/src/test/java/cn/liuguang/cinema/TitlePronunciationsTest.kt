package cn.liuguang.cinema

import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test

class TitlePronunciationsTest {
    private val collection = TitlePronunciations(sequenceOf(
        "流浪地球 2","流浪地球","长安三万里","重启","重庆森林","音乐之声","快乐星球","行星地球",
        "银行家","海的尽头是灯塔","A 计划","女儿国","吕布","长江七号","三体","三体","https://example.org/三体"
    ))

    @Test fun fullInitialsAndMixedSyllablesFindTheExactTitle() = runBlocking {
        for (query in listOf("LLDQ","ＬＬＤＱ","ｌｉｕＬｄｉＱ","liulangdiqiu","LiuLDiQ","liulDqiu","Liu lang-D.Q","liú làng dì qiú","流L地q")) {
            val hits = collection.predict(query)
            assertEquals(query,"流浪地球",hits.first().title)
            assertTrue(query,hits.first().exact)
            assertEquals("流浪地球",tvSearchTerm(query,hits))
        }
        assertEquals("流浪地球 2",collection.predict("LLDQ2").first().title)
        assertEquals("A 计划",collection.predict("ajh").first().title)
        assertEquals("三体",collection.predict("sanT").single().title)
        assertTrue(collection.predict("lldx").isEmpty())
        assertTrue(collection.predict("lq").none { it.title == "流浪地球" })
    }

    @Test fun handlesCommonAlternateReadingsUmlautAndPunctuation() = runBlocking {
        for ((q,title) in listOf("caswl" to "长安三万里","changanswl" to "长安三万里",
            "cqsl" to "重庆森林","chongq" to "重启","yinyuezs" to "音乐之声",
            "klxq" to "快乐星球","xXdQ" to "行星地球","yinHangJ" to "银行家",
            "nüerguo" to "女儿国","NVERG" to "女儿国","lvbu" to "吕布","lu:bu" to "吕布")) {
            assertEquals(q,title,collection.predict(q).first().title)
        }
        assertEquals("海的尽头是灯塔",collection.predict("dengta").first().title)
        assertFalse(collection.predict("liuLangDiqi").first().exact)
    }

    @Test fun neverSilentlyChoosesAnAmbiguousInitialOrAPlainEnglishTitle() = runBlocking {
        val index = TitlePronunciations(sequenceOf("三体","神探","大海","IT","IT 2","爱丽丝","爱丽丝"))
        assertEquals("st",tvSearchTerm("st",index.predict("st")))
        assertEquals("iT",tvSearchTerm("iT",index.predict("iT")))
        assertEquals("al",tvSearchTerm("al",index.predict("al")))
        assertEquals("d",tvSearchTerm("d",index.predict("d")))
        assertEquals(1,index.predict("als").size)
        assertTrue(index.predict(" —— ").isEmpty())
        assertTrue(index.predict("example").isEmpty())
    }

    @Test fun longPolyphonicInputHasBoundedResultsAndNoCartesianExpansion() = runBlocking {
        val index = TitlePronunciations(sequenceOf("重".repeat(128),"长".repeat(128)))
        assertEquals(2,index.predict("C".repeat(128)).count { it.exact })
        assertEquals(1,index.predict("c".repeat(128),1).size)
    }
}
