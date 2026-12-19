package com.github.catvod.spider;

/** Alias for older CatVod spiders that import the proxy facade from the spider package. */
public final class Proxy {
    private Proxy() {}
    public static int getPort() { return com.github.catvod.proxy.Proxy.getPort(); }
    public static String getUrl() { return com.github.catvod.proxy.Proxy.getUrl(); }
    public static String getUrl(boolean local) { return com.github.catvod.proxy.Proxy.getUrl(local); }
    public static String getProxyUrlDo(String route) {
        return com.github.catvod.proxy.Proxy.getProxyUrlDo(route);
    }
    public static String getHost() { return com.github.catvod.proxy.Proxy.getHost(); }
    public static void adjustPort() { com.github.catvod.proxy.Proxy.adjustPort(); }
    public static boolean isRunning() { return com.github.catvod.proxy.Proxy.isRunning(); }
    public static Object[] proxy(java.util.Map<String,String> params) {
        return com.github.catvod.proxy.Proxy.proxy(params);
    }
    public static void registerExternalProxy(Class<?> type) {
        com.github.catvod.proxy.Proxy.registerExternalProxy(type);
    }
}
