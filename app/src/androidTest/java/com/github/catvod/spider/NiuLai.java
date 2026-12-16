package com.github.catvod.spider;

import com.github.catvod.crawler.Spider;
import java.util.HashMap;
import java.util.List;
import org.json.JSONArray;
import org.json.JSONObject;

/** Instrumentation only. Loaded from a test dex in the isolated directory process. */
public final class NiuLai extends Spider {
    @Override public void init(android.content.Context context, String ext) {
        if (android.os.Process.myUid() % 100000 < 90000 || !"link-fixture".equals(siteKey) || !ext.startsWith("AQ"))
            throw new IllegalStateException("Expected isolated catalog");
    }
    private String page(String id, String title, boolean detail) throws Exception {
        JSONObject row = new JSONObject().put("vod_id",id).put("vod_name",title);
        if (detail) {
            row.put("vod_play_from","main$$$backup");
            row.put("vod_play_url","第1集$https://media.example.org/main/1.mp4#第2集$https://media.example.org/main/2.mp4" +
                "$$$第1集$https://media.example.org/backup/1.mp4#第2集$https://media.w3.org/2010/05/sintel/trailer.mp4");
        }
        return new JSONObject().put("class", new JSONArray().put(new JSONObject().put("type_id","cinema").put("type_name","电影")))
            .put("list",new JSONArray().put(row)).put("pagecount",2).toString();
    }
    @Override public String homeContent(boolean filters) throws Exception { return page("42","星光",false); }
    @Override public String categoryContent(String id,String pg,boolean filters,HashMap<String,String> options) throws Exception {
        return page(id+"-"+options.get("year")+"-"+pg,"星光",false);
    }
    @Override public String searchContent(String name,boolean quick) throws Exception { return page("42",name,false); }
    @Override public String detailContent(List<String> ids) throws Exception { return page(ids.get(0),"星光",true); }
}
