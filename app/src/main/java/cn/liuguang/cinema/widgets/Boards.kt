package cn.liuguang.cinema.widgets

import cn.liuguang.cinema.data.*
import org.json.*
import java.util.UUID

data class Shelf(val title: String, val module: String, val widget: String = "", val digest: String = "",
                 val style: Int = 0, val size: Int = 1, val subtitle: Boolean = true, val numbered: Boolean = false,
                 val params: Map<String,String> = emptyMap(), val id: String = UUID.randomUUID().toString()) {
    fun json() = JSONObject().put("title",title).put("module",module).put("widget",widget).put("digest",digest)
        .put("style",style).put("size",size).put("subtitle",subtitle).put("numbered",numbered).put("params",JSONObject(params)).put("id",id)
    companion object {
        val styles = listOf("横向剧照","竖版海报","图文并排","方形画廊","紧凑榜单","轮播 · 全景","轮播 · 杂志","轮播 · 海报墙")
        val local = mapOf("history" to "继续观看","favorites" to "我的收藏","spotlight" to "今日放映","pair" to "双片联映","cities" to "银幕漫游")
        private fun movie(art:Int,name: String, note: String, creator: String) =
            WidgetRow(Film("widget",name,name,picture="cinema:$art",remark=note,description=creator))
        fun offline(source: String, store: Vault) = when (source) {
            "history","favorites" -> store.bookmarked(source).take(30).map { WidgetRow(it) }
            "spotlight" -> listOf(movie(0,"大鱼","2003 · 奇幻 剧情","蒂姆·伯顿"), movie(7,"星际穿越","2014 · 科幻 冒险","克里斯托弗·诺兰"),
                movie(8,"楚门的世界","1998 · 剧情 喜剧","彼得·威尔"))
            "pair" -> listOf(movie(1,"步履不停","2008 · 家庭","是枝裕和"),movie(2,"爱在黎明破晓前","1995 · 爱情","理查德·林克莱特"))
            "cities" -> listOf(movie(3,"爱情神话","上海","邵艺辉"),movie(4,"重庆森林","香港","王家卫"),
                movie(5,"迷失东京","东京","索菲亚·科波拉"),movie(6,"午夜巴黎","巴黎","伍迪·艾伦"))
            else -> emptyList()
        }
        fun read(row: JSONObject): Shelf {
            val p = row.optJSONObject("params") ?: JSONObject()
            return Shelf(row.text("title"),row.text("module"),row.text("widget"),row.text("digest"),
                row.optInt("style").coerceIn(0,7),row.optInt("size",1).coerceIn(0,2),row.optBoolean("subtitle",true),
                row.optBoolean("numbered"),p.keys().asSequence().take(32).associateWith { p.text(it) },row.getString("id"))
        }
    }
}
data class Board(val title: String, val shelves: List<Shelf>, val id: String = UUID.randomUUID().toString()) {
    fun json() = JSONObject().put("title",title).put("shelves",JSONArray(shelves.map { it.json() })).put("id",id)
    companion object {
        fun cinema(title: String = "流光放映室") = Board(title,listOf(
            Shelf("今日放映","spotlight",style = 5,size = 2),
            Shelf("双片联映","pair",style = 7), Shelf("银幕漫游","cities")))
        fun load(store: Vault): List<Board> {
            if (store.string("boards").isEmpty()) {
                val first = listOf(cinema())
                save(store,first)
                return first
            }
            return store.array("boards").objects().take(24).map {
                Board(it.text("title"),it.objects("shelves").take(24).map(Shelf::read),it.getString("id"))
            }
        }
        fun save(store: Vault, data: List<Board>) {
            require(data.size <= 24 && data.all { it.shelves.size <= 24 })
            store.put("boards",JSONArray(data.map { it.json() }))
        }
    }
}
