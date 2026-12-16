package cn.liuguang.cinema

import cn.liuguang.cinema.data.*
import org.junit.Assert.*
import org.junit.Test

class LinkedEpisodeTest {
    private val site = Site("https://example.org/config.json","site","站点",4,"https://example.org/api")
    private fun film(vararg ids: String) = Film("site", "42", "电影", lines =
        listOf(Line("蓝光", ids.mapIndexed { i, id -> Episode("第${i+1}集",id) })))
    private fun row(film: Film, source: Site? = site, search: Boolean = false) =
        CatalogPage(films = listOf(film)).wire(!search, source,search).getJSONArray("list").getJSONObject(0)

    @Test fun onlySupportedIdentifiersOrPublicMedia() {
        val f = film("a.1","b=2","file:///tmp/a.mp4","https://example.org/c.mp4","http://127.0.0.1/d.mp4",
            "a&play=q","../x","//path","a?b","https://u:p@example.org/b.mp4","https://example.org/c.mp4#注入","x".repeat(513))
        val direct = "第4集\$https://example.org/c.mp4"
        val encoded = "第1集\$lgc-id:a.1#第2集\$lgc-id:b=2#" + direct
        assertEquals(encoded, row(f).getString("vod_play_url"))
        assertEquals(direct, row(f,site.copy(type=1)).getString("vod_play_url"))
        assertEquals(encoded, row(f,site.copy(type=1,playUrl="json:/play?id=")).getString("vod_play_url"))
        assertFalse(row(f,search=true).has("vod_play_url"))
        assertFalse(f.bookmark().has("vod_play_url"))
    }

    @Test fun inlineOnlyCompleteAndBounded() {
        assertFalse(row(film("trailer"),search=true).has("vod_play_url"))
        assertTrue(row(film("a","b"),search=true).has("vod_play_url"))
        assertFalse(row(film(*Array(513) { it.toString() }),search=true).has("vod_play_url"))
        val large = film(*Array(512) { "a".repeat(512) })
        assertFalse(row(large,search=true).has("vod_play_url"))
        assertTrue(row(large).has("vod_play_url"))
        assertFalse(CatalogPage(films=listOf(film("a","b"))).wire(false,site).toString().contains("lgc-id:"))
    }
}
