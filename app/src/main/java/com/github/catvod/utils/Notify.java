package com.github.catvod.utils;

import android.content.Context;

/** Bounded notification sink for spider calls; captures the latest short status message. */
public final class Notify {
    private static final ThreadLocal<String> LAST = new ThreadLocal<>();
    private Notify() {}
    public static void show(String message) {
        if (message != null && !message.trim().isEmpty()) {
            LAST.set(message.trim().substring(0, Math.min(240, message.trim().length())));
        }
    }
    public static void show(Context context, String message) { show(message); }
    public static String consumeLast() {
        String value = LAST.get();
        LAST.remove();
        return value == null ? "" : value;
    }
    public static void clear() { LAST.remove(); }
    public static void log(String message) {}
    public static void log(Throwable error) {}
}
