package cn.liuguang.cinema

import cn.liuguang.cinema.platform.LegalTexts
import cn.liuguang.cinema.platform.Reading
import org.junit.Assert.*
import org.junit.Test

class LegalAccessTest {
    private val texts = LegalTexts("disclaimer","agreement")
    private val read = texts.decide("",Reading.Notice,true)
    private val accepted = texts.decide(read,Reading.Agreement,true)
    private val declined = texts.decide(read,Reading.Agreement,false)

    @Test fun separateChoicesAreBoundToTheBundledContent() {
        assertEquals(Reading.Notice,texts.stage(""))
        assertEquals(Reading.Agreement,texts.stage(read))
        assertEquals(Reading.Ready,texts.stage(accepted))
        assertEquals(Reading.Offline,texts.stage(declined))
        assertEquals(accepted,texts.decide(declined,Reading.Agreement,true))
        assertThrows(IllegalStateException::class.java) { texts.decide("",Reading.Agreement,true) }
        val notice = texts.copy(notice="new")
        assertEquals(Reading.Notice,notice.stage(accepted))
        assertEquals(Reading.Ready,notice.stage(notice.decide(accepted,Reading.Notice,true)))
        assertEquals(Reading.Offline,notice.stage(notice.decide(declined,Reading.Notice,true)))
        val agreement = texts.copy(agreement="new")
        assertEquals(Reading.Agreement,agreement.stage(accepted))
        assertEquals(Reading.Agreement,agreement.stage(declined))
        val both = notice.copy(agreement="new")
        assertEquals(Reading.Agreement,both.stage(both.decide(accepted,Reading.Notice,true)))
    }

    @Test fun partialOrUnknownDecisionsNeverAllowOnlineStartup() {
        for (record in listOf("true","accept",read+"accept",accepted+"x",accepted+"|",accepted.dropLast(1),
            accepted.replace("accept","ACCEPT"),accepted.replaceFirst("|","-"),declined)) {
            assertNotEquals(Reading.Ready,texts.stage(record))
        }
        for (invalid in listOf("", "damaged", "x".repeat(64), texts.noticeId.drop(1))) {
            val corrupt = accepted.replace(texts.noticeId,invalid)
            assertEquals(Reading.Notice,texts.stage(corrupt))
            assertEquals(Reading.Agreement,texts.stage(texts.decide(corrupt,Reading.Notice,true)))
        }
    }

    @Test fun eachConfirmationNeedsFiveFullVisibleSeconds() {
        assertEquals(5,LegalTexts.seconds(-1000))
        assertEquals(5,LegalTexts.seconds(0))
        assertEquals(5,LegalTexts.seconds(999))
        assertEquals(4,LegalTexts.seconds(1000))
        assertEquals(1,LegalTexts.seconds(4999))
        assertEquals(0,LegalTexts.seconds(5000))
        assertEquals(0,LegalTexts.seconds(Long.MAX_VALUE))
    }
}
