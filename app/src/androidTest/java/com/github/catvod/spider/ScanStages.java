package com.github.catvod.spider;

import com.github.catvod.crawler.Spider;
import org.json.JSONObject;

/** Local protocol fixture for the real site UI. No network, accounts or storage. */
public final class ScanStages extends Spider {
    private static JSONObject status(String action) throws Exception {
        return new JSONObject().put("action", action).put("interval", 3000);
    }

    @Override public String action(String command) throws Exception {
        return switch (command) {
            case "first-status" -> new JSONObject().put("status", "scanned")
                .put("msg", "已识别第一张测试图").put("poll", status("second-stage")).toString();
            case "second-stage" -> new JSONObject().put("status", "success")
                .put("next", new JSONObject().put("title", "百度网盘测试图").put("step", 2)
                    .put("type", "qrcode").put("qrcode", "local_inert_second")
                    .put("poll", status("second-status"))).toString();
            case "second-status" -> new JSONObject().put("status", "expired")
                .put("msg", "第二张测试图已过期").put("poll", "forbidden").toString();
            default -> throw new IllegalArgumentException("unexpected scan action");
        };
    }
}
