package com.github.catvod.spider;

import com.github.catvod.crawler.Spider;
import com.github.catvod.utils.Notify;
import java.util.List;

/** A local-only test fixture for real Binder transport and legacy two-argument search. */
public final class EmptyReplyProbe extends Spider {
    @Override public String searchContent(String keyword, boolean quick) {
        if (keyword.equals("notice")) Notify.show("请先登录");
        return keyword.equals("empty-list") ? "{\"list\":[]}" : "";
    }
    @Override public String playerContent(String flag, String id, List<String> vipFlags) throws Exception {
        if (flag.equals("stream")) return new org.json.JSONObject().put("parse",0).put("url",id).toString();
        if (flag.equals("notice")) Notify.show("请先登录");
        return "";
    }
}
