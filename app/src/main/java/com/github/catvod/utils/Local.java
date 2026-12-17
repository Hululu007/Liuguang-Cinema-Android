package com.github.catvod.utils;

import java.util.LinkedHashMap;
import java.util.Map;

/** Directory-local state persisted per siteKey for the lifetime of the isolated process.
 * No SharedPreferences, application storage or cross-site keys. */
public final class Local {
    private static final int SITES = 64;
    private static final int KEYS = 64;
    private static final int VALUE = 32768;
    private static final LinkedHashMap<String, Map<String,String>> STORE =
        new LinkedHashMap<String, Map<String,String>>(16, 0.75f, true) {
            @Override protected boolean removeEldestEntry(Map.Entry<String, Map<String,String>> eldest) {
                return size() > SITES;
            }
        };
    private final Map<String, String> values;
    public Local(String siteKey) {
        if (siteKey == null || siteKey.isEmpty() || siteKey.length() > 512) throw new IllegalArgumentException();
        synchronized (STORE) {
            values = STORE.computeIfAbsent(siteKey, ignored -> new LinkedHashMap<>());
        }
    }
    public synchronized String get(String key) {
        synchronized (STORE) { return values.get(key); }
    }
    public synchronized void set(String key, String value) {
        if (key == null || key.length() > 256 || value == null || value.length() > VALUE ||
                (values.size() >= KEYS && !values.containsKey(key))) throw new IllegalArgumentException();
        synchronized (STORE) { values.put(key, value); }
    }
    public synchronized void delete(String key) { synchronized (STORE) { values.remove(key); } }
    public synchronized void clear() { synchronized (STORE) { values.clear(); } }
    public static void clearAll() { synchronized (STORE) { STORE.clear(); } }
}
