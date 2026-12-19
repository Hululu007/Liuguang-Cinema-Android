package com.github.catvod.utils;

import android.content.Context;
import android.content.SharedPreferences;
import com.github.catvod.Init;

/** Standard CatVod preference facade. Keep any fallback scoped to its owning directory. */
public final class Prefers {
    private Prefers() {}
    private static SharedPreferences prefs() {
        Context context = Init.context();
        if (context == null) return null;
        try { return context.getSharedPreferences("catvod", Context.MODE_PRIVATE); }
        catch (Throwable ignored) { return null; }
    }
    public static String get(String key) { return get(key, ""); }
    public static String get(String key, String fallback) {
        if (key == null || key.length() > 256) return fallback;
        SharedPreferences prefs = prefs();
        if (prefs != null) {
            try { return prefs.getString(key, fallback); } catch (Throwable ignored) { /* fall through */ }
        }
        Local.Scope scope = Local.current();
        synchronized (scope) { return scope.fallback.getOrDefault(key, fallback); }
    }
    public static void put(String key, String value) {
        if (key == null || key.length() > 256) return;
        String next = value == null ? "" : value.length() > 32768 ? value.substring(0, 32768) : value;
        SharedPreferences prefs = prefs();
        if (prefs != null) {
            try { prefs.edit().putString(key, next).apply(); return; } catch (Throwable ignored) { /* fall through */ }
        }
        Local.Scope scope = Local.current();
        synchronized (scope) {
            if (scope.fallback.size() >= 256 && !scope.fallback.containsKey(key)) return;
            scope.fallback.put(key, next);
        }
    }
    public static int getInt(String key, int fallback) {
        try { return Integer.parseInt(get(key, String.valueOf(fallback))); } catch (Exception ignored) { return fallback; }
    }
    public static void putInt(String key, int value) { put(key, String.valueOf(value)); }
    public static long getLong(String key, long fallback) {
        try { return Long.parseLong(get(key, String.valueOf(fallback))); } catch (Exception ignored) { return fallback; }
    }
    public static void putLong(String key, long value) { put(key, String.valueOf(value)); }
    public static boolean getBoolean(String key, boolean fallback) {
        return Boolean.parseBoolean(get(key, String.valueOf(fallback)));
    }
    public static void putBoolean(String key, boolean value) { put(key, String.valueOf(value)); }
    public static float getFloat(String key, float fallback) {
        try { return Float.parseFloat(get(key, String.valueOf(fallback))); } catch (Exception ignored) { return fallback; }
    }
    public static void putFloat(String key, float value) { put(key, String.valueOf(value)); }
    public static String getString(String key) { return get(key); }
    public static String getString(String key, String fallback) { return get(key, fallback); }
    public static void putString(String key, String value) { put(key, value); }
    public static void remove(String key) { put(key, ""); }
    public static void clearFallback() {
        Local.Scope scope = Local.current();
        synchronized (scope) { scope.fallback.clear(); }
    }
    public static void clear() {
        SharedPreferences prefs = prefs();
        if (prefs != null) {
            try { prefs.edit().clear().apply(); } catch (Throwable ignored) { /* ignore */ }
        }
        clearFallback();
    }
}
