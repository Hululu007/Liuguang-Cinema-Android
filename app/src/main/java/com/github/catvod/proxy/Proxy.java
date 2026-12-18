package com.github.catvod.proxy;

import java.util.Map;

/** Lightweight compatibility facade for spiders that ask the host proxy endpoint. */
public final class Proxy {
    private Proxy() {}
    public static int getPort() { return 0; }
    public static String getUrl() { return "proxy://"; }
    public static String getUrl(boolean local) { return "proxy://"; }
    public static String getHost() { return "127.0.0.1"; }
    public static void adjustPort() {}
    public static boolean isRunning() { return false; }
    public static Object[] proxy(Map<String,String> params) { return null; }
    public static void registerExternalProxy(Class<?> type) {}
}
