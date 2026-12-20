package com.github.catvod.spider;

import android.content.Context;
import com.github.catvod.crawler.Spider;
import java.util.List;
import okhttp3.MediaType;
import okhttp3.Request;
import okhttp3.RequestBody;
import okhttp3.Response;
import org.json.JSONArray;
import org.json.JSONObject;

/**
 * Test-APK-only CatVod component. Only an opaque LINKED reference is accepted.
 * There is no credential receipt, configurable network address or write API.
 */
public final class ProviderPlayback extends Spider {
    @Override public String playerContent(String flag, String id, List<String> vipFlags) throws Exception {
        String reference = context.getSharedPreferences(flag, Context.MODE_PRIVATE).getString("cookie", "");
        if (reference == null || !reference.matches("lg_site=[a-f0-9]{32}"))
            throw new IllegalStateException("missing reference");
        Request.Builder req = new Request.Builder().header("Cookie",reference);
        if (flag.equals("bili")) {
            if (!id.matches("(BV[a-zA-Z0-9]{10}|av[1-9][0-9]{0,18})")) throw new IllegalArgumentException();
            req.url("https://api.bilibili.com/x/web-interface/nav");
        } else {
            JSONObject row = new JSONObject(id);
            if (!row.getString("provider").equals(flag)) throw new IllegalArgumentException();
            if (flag.equals("baidu")) {
                String fid = row.getString("fs_id");
                if (!fid.matches("[1-9][0-9]{0,23}")) throw new IllegalArgumentException();
                req.url("https://pan.baidu.com/api/filemetas?fsids=%5B"+fid+"%5D");
            } else if (flag.equals("quark") || flag.equals("uc")) {
                String fid = row.getString("fid");
                if (!fid.matches("[a-zA-Z0-9_-]{1,160}")) throw new IllegalArgumentException();
                req.url(flag.equals("quark") ? "https://drive-pc.quark.cn/1/clouddrive/file/download"
                    : "https://pc-api.uc.cn/1/clouddrive/file/download");
                req.post(RequestBody.create(new JSONObject().put("fids",new JSONArray().put(fid)).toString(),
                    MediaType.get("application/json")));
            } else throw new IllegalArgumentException();
        }
        try (Response response = client().newCall(req.build()).execute()) {
            if (!response.isSuccessful() || response.body() == null) throw new IllegalStateException("provider");
            String reply = response.body().string();
            if (!flag.equals("bili")) return reply;
            JSONObject nav = new JSONObject(reply);
            if (nav.getInt("code") != 0 || !nav.getJSONObject("data").getBoolean("isLogin"))
                throw new IllegalStateException("guest");
            return new JSONObject().put("parse",0).put("url","https://www.bilibili.com/video/"+id+"/").toString();
        }
    }
}
