package com.github.catvod.spider;

import com.github.catvod.crawler.Spider;
import java.util.HashMap;
import java.util.List;
import org.json.JSONArray;
import org.json.JSONObject;

/** Instrumentation only. Different extension bytes require distinct isolation levels. */
public final class NiuLai extends Spider {
    @Override public void init(android.content.Context context, String ext) {
        boolean isolated = android.os.Process.myUid() % 100000 >= 90000;
        if (!"link-fixture".equals(siteKey) || !ext.startsWith(isolated ? "AQ" : "Ag"))
            throw new IllegalStateException("Directory used the wrong trust level");
    }
    // Available only when the isolated AVD test explicitly packages this
    // generated sample in the reviewed archive. No filesystem or network I/O.
    private boolean relay() {
        return getClass().getClassLoader().getResource("fixture/relay.mp4") != null;
    }

    @Override public Object[] proxyLocal(java.util.Map<String,String> params) throws Exception {
        if (!"fixture".equals(params.get("do")) || !relay()) return null;
        String range = params.get("range");
        if (range == null || !range.matches("bytes=[0-9]{1,9}-[0-9]{1,9}")) return null;
        String[] bounds = range.substring(6).split("-");
        int start = Integer.parseInt(bounds[0]);
        try (java.io.InputStream input = getClass().getClassLoader().getResourceAsStream("fixture/relay.mp4")) {
            int total = input.available(), last = Math.min(total-1,Integer.parseInt(bounds[1]));
            int count = last - start + 1;
            if (count <= 0 || count > 512 * 1024 || input.skip(start) != start) return null;
            byte[] body = new byte[count];
            new java.io.DataInputStream(input).readFully(body);
            HashMap<String,String> headers = new HashMap<>();
            headers.put("Content-Range","bytes " + start + "-" + last + "/" + total);
            headers.put("ETag","\"relay-qa-v1\"");
            return new Object[] {206, "video/mp4", headers, body};
        }
    }

    private String page(String id, String title, boolean detail) throws Exception {
        JSONObject row = new JSONObject().put("vod_id",id).put("vod_name",title);
        if (detail) {
            row.put("vod_play_from","main$$$backup");
            String first = relay() ? "proxy://do=fixture" : "https://media.example.org/main/1.mp4";
            row.put("vod_play_url","第1集$" + first + "#第2集$https://media.example.org/main/2.mp4" +
                "$$$第1集$https://media.example.org/backup/1.mp4#第2集$https://media.w3.org/2010/05/sintel/trailer.mp4");
        }
        return new JSONObject().put("class", new JSONArray().put(new JSONObject().put("type_id","cinema").put("type_name","电影")))
            .put("list",new JSONArray().put(row)).put("pagecount",2).toString();
    }
    @Override public String homeContent(boolean filters) throws Exception {
        JSONObject data = new JSONObject(page("42","星光",false));
        if (android.os.Process.myUid() % 100000 < 90000) {
            JSONObject form = new JSONObject().put("type","input").put("title","缓冲设置")
                .put("actionId","commit").put("fields",new JSONArray().put(new JSONObject()
                    .put("id","mode").put("name","缓冲").put("selectData","标准:=normal,加倍:=double")
                    .put("value",context.getSharedPreferences("buffer",0).getString("rate","normal"))));
            data.getJSONArray("list").put(new JSONObject().put("vod_name","仓库设置").put("vod_tag","action")
                .put("vod_id","settings").put("action",form));
            // Only the disposable physical USB guest packages this marker.
            // action() intentionally rejects this request if ever dispatched.
            if (getClass().getClassLoader().getResource("fixture/usb-entry") != null) {
                JSONObject entry = new JSONObject().put("actionId","qa-usb-native-entry")
                    .put("type","msg").put("msg","请在应用内操作").put("marker",7193);
                data.getJSONArray("list").put(new JSONObject().put("vod_name","受控手机接力")
                    .put("vod_tag","action").put("vod_id","phone-entry").put("action",entry));
            }
        }
        return data.toString();
    }

    @Override public String action(String command) throws Exception {
        JSONObject json = new JSONObject(command);
        if (!"commit".equals(json.optString("actionId")) || !"double".equals(json.optString("mode")))
            throw new IllegalArgumentException("Invalid form");
        context.getSharedPreferences("buffer",0).edit().putString("rate","double").apply();
        return new JSONObject().put("status","success").put("type","msg").put("msg","已保存").toString();
    }
    @Override public String categoryContent(String id,String pg,boolean filters,HashMap<String,String> options) throws Exception {
        return page(id+"-"+options.get("year")+"-"+pg,"星光",false);
    }
    @Override public String searchContent(String name,boolean quick) throws Exception { return page("42",name,false); }
    @Override public String detailContent(List<String> ids) throws Exception { return page(ids.get(0),"星光",true); }
}
