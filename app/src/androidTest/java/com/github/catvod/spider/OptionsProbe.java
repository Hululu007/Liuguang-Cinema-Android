package com.github.catvod.spider;

import android.content.Context;
import android.content.SharedPreferences;
import com.github.catvod.crawler.Spider;
import org.json.JSONArray;
import org.json.JSONObject;

/** A fixture without any host-defined option names or network traffic. */
public final class OptionsProbe extends Spider {
    private SharedPreferences preferences() {
        return context.getSharedPreferences("unlisted-options", Context.MODE_PRIVATE);
    }

    @Override public String action(String command) throws Exception {
        if (command.equals("reset")) preferences().edit().clear().apply();
        else {
            preferences().edit()
                .putInt("lanes", command.equals("save") ? 7 : 11)
                .putString("title", "偏好")
                .putString("sample_cookie", "qa-only")
                .putBoolean("opt-in", true).apply();
            if (command.equals("fail")) throw new IllegalStateException("failed options probe");
            if (command.equals("cancel")) Thread.sleep(18000);
        }
        return new JSONObject().put("type","msg").put("msg","已处理").toString();
    }

    @Override public String homeContent(boolean filters) throws Exception {
        SharedPreferences values = preferences();
        String id = values.getInt("lanes",1) + "-" + values.getString("title","default")
            + "-" + values.getBoolean("opt-in",false) + "-" + values.contains("sample_cookie");
        JSONObject row = new JSONObject().put("vod_id",id).put("vod_name","仓库选项");
        return new JSONObject().put("list",new JSONArray().put(row)).toString();
    }
}
