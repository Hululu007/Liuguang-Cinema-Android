package com.github.catvod.spider;

import android.content.Context;
import android.os.Process;
import com.github.catvod.crawler.Spider;
import java.util.HashMap;
import org.json.JSONArray;
import org.json.JSONObject;

public final class Stateful extends Spider {
    private int calls;
    @Override public void init(Context context, String ext) {
        if (Init.count != 1 || local.get("site") != null || !siteKey.equals(ext)) throw new IllegalStateException();
        android.content.SharedPreferences prefs = context.getApplicationContext().getSharedPreferences("h",0);
        if (!(context instanceof android.app.Application) || prefs.contains(siteKey)) throw new IllegalStateException();
        prefs.edit().putString(siteKey,ext).apply();
        local.set("site",prefs.getString(siteKey,""));
    }
    @Override public String homeContent(boolean filters) throws Exception {
        String id = Process.myPid() + "-" + local.get("site") + "-" + (++calls);
        JSONObject row = new JSONObject().put("vod_id",id).put("vod_name","目录");
        return new JSONObject().put("list",new JSONArray().put(row)).toString();
    }
    @Override public String categoryContent(String id,String page,boolean filter,HashMap<String,String> opts) throws Exception {
        if ("hang".equals(id)) Thread.sleep(18000);
        return homeContent(filter);
    }
}
