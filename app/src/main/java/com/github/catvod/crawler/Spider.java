package com.github.catvod.crawler;

import android.content.Context;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import okhttp3.Dns;
import okhttp3.OkHttpClient;

/** Binary directory contract. The host never dispatches player or proxy operations. */
public abstract class Spider implements AutoCloseable {
    public String siteKey;
    public com.github.catvod.utils.Local local;
    public com.github.catvod.net.Net net = new com.github.catvod.net.Net();
    public android.app.Activity getActivity() { return null; }
    private static volatile OkHttpClient transport;

    public static void installDirectoryTransport(OkHttpClient value) { transport = value; }
    public static OkHttpClient client() {
        if (transport == null) throw new IllegalStateException("No active directory request");
        return transport;
    }
    public static Dns safeDns() { return Dns.SYSTEM; }
    public void init(Context context) throws Exception {}
    public void init(Context context, String extend) throws Exception { init(context); }
    public String homeContent(boolean filters) throws Exception { return ""; }
    public String homeVideoContent() throws Exception { return ""; }
    public String categoryContent(String id, String page, boolean filter, HashMap<String,String> options) throws Exception { return ""; }
    public String searchContent(String keyword, boolean quick) throws Exception { return ""; }
    public String searchContent(String keyword, boolean quick, String page) throws Exception {
        if (!"1".equals(page)) return "{\"list\":[]}";
        return searchContent(keyword, quick);
    }
    public String detailContent(List<String> ids) throws Exception { return ""; }
    // Signatures referenced by older and newer spiders. DirectoryService only
    // exposes home, category, search and detail to the caller.
    public String playerContent(String flag, String id, List<String> vipFlags) throws Exception { return ""; }
    public String liveContent(String url) throws Exception { return ""; }
    public boolean manualVideoCheck() throws Exception { return false; }
    public boolean isVideoFormat(String url) throws Exception { return false; }
    public Object[] proxyLocal(Map<String,String> params) throws Exception { return null; }
    public Object[] proxy(Map<String,String> params) throws Exception { return proxyLocal(params); }
    public String action(String action) throws Exception { return ""; }
    public void cancelByTag() {}
    public void destroy() {}
    @Override public void close() { destroy(); }
}
