@file:androidx.annotation.OptIn(markerClass = [androidx.media3.common.util.UnstableApi::class])

package cn.liuguang.cinema

import android.content.Intent
import android.net.Uri
import androidx.media3.common.StreamKey
import androidx.media3.exoplayer.dash.manifest.DashManifest
import androidx.media3.exoplayer.dash.manifest.DashManifestParser
import androidx.media3.exoplayer.offline.FilteringManifestParser
import cn.liuguang.cinema.player.Offline
import cn.liuguang.cinema.ui.offlineDocument
import cn.liuguang.cinema.ui.offlineFilePicker
import org.junit.Assert.*
import org.junit.Test

/** Android URI and MPD parsers only. No grants, provider I/O, download index or network. */
class OfflineMediaDeviceTest {
    @Test fun requestDeviceFilesWithoutAssumingAProviderList() {
        val picker = offlineFilePicker()
        assertEquals(Intent.ACTION_OPEN_DOCUMENT,picker.action)
        assertTrue(picker.hasCategory(Intent.CATEGORY_OPENABLE))
        assertTrue(picker.getBooleanExtra(Intent.EXTRA_LOCAL_ONLY,false))
        assertEquals(setOf("video/*","audio/*"),picker.getStringArrayExtra(Intent.EXTRA_MIME_TYPES)?.toSet())
        assertEquals(Intent.FLAG_GRANT_READ_URI_PERMISSION,picker.flags)
        assertNull(offlineDocument(null))
        for (address in listOf("http://media.invalid/example.mp4","file:///example.mp4","content:///example")) {
            assertNull(offlineDocument(Uri.parse(address)))
        }
        val other = Uri.parse("content://org.example.documents/media/1")
        assertEquals(other,offlineDocument(other))
    }

    private val address = Uri.parse("https://media.invalid/film.mpd")
    private fun mpd(kind: String, timing: String = "") = """
        <MPD xmlns="urn:mpeg:dash:schema:mpd:2011" type="$kind" mediaPresentationDuration="PT8S" minBufferTime="PT1S">
          $timing
          <Period id="main" start="PT0S" duration="PT8S">
            <AdaptationSet id="0" mimeType="video/mp4" codecs="avc1.4d401e">
              <Representation id="low" bandwidth="300000"><BaseURL>low.mp4</BaseURL></Representation>
              <Representation id="high" bandwidth="700000"><BaseURL>high.mp4</BaseURL></Representation>
            </AdaptationSet>
          </Period>
        </MPD>
    """.trimIndent().byteInputStream()

    @Test fun staticDashRetainsOnlyTheSelectedRepresentation() {
        val parser = FilteringManifestParser<DashManifest>(Offline.StaticDashParser,listOf(StreamKey(0,0,1)))
        val filtered = mpd("static").use { parser.parse(address,it) }
        assertFalse(filtered.dynamic)
        assertEquals(8000L,filtered.durationMs)
        assertEquals("high",filtered.getPeriod(0).adaptationSets.single().representations.single().format.id)
    }

    @Test fun rejectDynamicManifestsBeforeThePlayerCanScheduleClockSync() {
        for (timing in listOf("","""<UTCTiming schemeIdUri="urn:mpeg:dash:utc:ntp:2014" value="time.invalid"/>""")) {
            val original = mpd("dynamic",timing).use { DashManifestParser().parse(address,it) }
            assertTrue(original.dynamic)
            assertThrows(Offline.DynamicManifest::class.java) {
                mpd("dynamic",timing).use { Offline.StaticDashParser.parse(address,it) }
            }
        }
    }
}
