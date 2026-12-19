package com.github.catvod.crawler;

import android.content.Context;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import okhttp3.Dns;
import okhttp3.OkHttpClient;

/** Shared CatVod contract. A UI handle exists only during a foreground site interaction. */
public abstract class Spider implements AutoCloseable {
    public String siteKey;
    public String ext;
    public Context context;
    public com.github.catvod.utils.Local local;
    public com.github.catvod.net.Net net = new com.github.catvod.net.Net();
    public String getSiteKey() { return siteKey; }
    public void setSiteKey(String value) { siteKey = value; }
    public String getExt() { return ext; }
    public void setExt(String value) { ext = value; }
    public Context getContext() { return context; }
    public void setContext(Context value) { context = value; }
    public android.app.Activity getActivity() {
        return cn.liuguang.cinema.catalog.DirectoryWindow.currentActivity();
    }
    private static volatile OkHttpClient transport;
    private static final ThreadLocal<OkHttpClient> LOCAL = new ThreadLocal<>();

    public static void installDirectoryTransport(OkHttpClient value) {
        if (value == null) { LOCAL.remove(); return; }
        LOCAL.set(value);
        transport = value;
    }
    public static OkHttpClient client() {
        OkHttpClient local = LOCAL.get();
        if (local != null) return local;
        if (transport == null) throw new IllegalStateException("No active directory request");
        return transport;
    }
    public static Dns safeDns() {
        OkHttpClient current = LOCAL.get();
        if (current == null) current = transport;
        return current == null ? Dns.SYSTEM : current.dns();
    }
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
    // Signatures referenced by older and newer spiders.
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
