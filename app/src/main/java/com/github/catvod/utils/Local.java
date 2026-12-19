package com.github.catvod.utils;

import com.github.catvod.Init;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.WeakHashMap;

/** The native helper process hosts multiple live directory runtimes. Equal site
 * keys may share state only inside the same runtime. Never store the owner in
 * the value of the weak map, or an evicted directory will retain its loader. */
public final class Local {
    private static final int SITES = 64;
    private static final int KEYS = 64;
    private static final int VALUE = 32768;
    private static final Map<Object,Scope> SCOPES = new WeakHashMap<>();
    static final class Scope {
        final Map<String,String> fallback = new LinkedHashMap<>();
        final Map<String,Map<String,String>> sites =
            new LinkedHashMap<String,Map<String,String>>(16, 0.75f, true) {
                @Override protected boolean removeEldestEntry(Map.Entry<String,Map<String,String>> eldest) {
                    return size() > SITES;
                }
            };
    }
    static Scope current() {
        Object owner = Init.context();
        if (owner == null) owner = Thread.currentThread().getContextClassLoader();
        if (owner == null) owner = Thread.currentThread();
        synchronized (SCOPES) { return SCOPES.computeIfAbsent(owner, ignored -> new Scope()); }
    }
    public static void release(Object owner) {
        if (owner == null) return;
        Scope retired;
        synchronized (SCOPES) { retired = SCOPES.remove(owner); }
        if (retired != null) synchronized (retired) {
            retired.sites.clear();
            retired.fallback.clear();
        }
    }

    private final Scope scope;
    private final String site;
    public Local(String siteKey) {
        if (siteKey == null || siteKey.isEmpty() || siteKey.length() > 512) throw new IllegalArgumentException();
        scope = current();
        site = siteKey;
    }
    public String get(String key) {
        synchronized (scope) {
            Map<String,String> values = scope.sites.get(site);
            return values == null ? null : values.get(key);
        }
    }
    public void set(String key, String value) {
        if (key == null || key.length() > 256 || value == null || value.length() > VALUE)
            throw new IllegalArgumentException();
        synchronized (scope) {
            Map<String,String> values = scope.sites.computeIfAbsent(site, ignored -> new LinkedHashMap<>());
            if (values.size() >= KEYS && !values.containsKey(key)) throw new IllegalArgumentException();
            values.put(key, value);
        }
    }
    public void delete(String key) {
        synchronized (scope) {
            Map<String,String> values = scope.sites.get(site);
            if (values != null) values.remove(key);
        }
    }
    public void clear() { synchronized (scope) { scope.sites.remove(site); } }
    public static void clearAll() {
        Scope current = current();
        synchronized (current) { current.sites.clear(); }
    }
}
