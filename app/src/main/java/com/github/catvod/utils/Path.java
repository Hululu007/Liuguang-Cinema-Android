package com.github.catvod.utils;

import android.content.Context;
import com.github.catvod.Init;
import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;

/** Bounded file helpers rooted in the isolated process's private directories. */
public final class Path {
    private static final long MAX = 8L * 1024 * 1024;
    private static final java.util.Map<String, String> VIRTUAL = new java.util.concurrent.ConcurrentHashMap<>();
    private Path() {}

    /** Seeds bounded in-memory virtual files for local-only spider credential reuse. */
    public static void seedVirtual(java.util.Map<String, String> files) {
        VIRTUAL.clear();
        if (files == null) return;
        for (java.util.Map.Entry<String, String> entry : files.entrySet()) {
            String key = entry.getKey();
            String value = entry.getValue();
            if (key != null && !key.isEmpty() && value != null && value.length() <= 32768 && VIRTUAL.size() < 64) {
                VIRTUAL.put(key.replace('\\', '/').toLowerCase(java.util.Locale.ROOT), value);
            }
        }
    }

    public static void clearVirtual() { VIRTUAL.clear(); }

    private static String matchVirtual(String path) {
        if (path == null || path.isEmpty() || VIRTUAL.isEmpty()) return null;
        String norm = path.replace('\\', '/').toLowerCase(java.util.Locale.ROOT);
        String direct = VIRTUAL.get(norm);
        if (direct != null) return direct;
        String name = norm.substring(norm.lastIndexOf('/') + 1);
        return VIRTUAL.get(name);
    }
    private static File base(String kind) {
        Context context = Init.context();
        File root = null;
        if (context != null) {
            try {
                root = "cache".equals(kind) ? context.getCacheDir() : context.getFilesDir();
            } catch (Throwable ignored) { /* Isolated process may not expose app dirs. */ }
        }
        if (root == null) root = new File(System.getProperty("java.io.tmpdir", "/tmp"), "catvod-" + kind);
        if (!root.exists()) root.mkdirs();
        return root;
    }
    public static File root() { return base("files"); }
    public static File files() { return base("files"); }
    public static File cache() { return base("cache"); }
    public static File tv() { return files(); }
    public static File sd() { return files(); }
    public static File d() { return files(); }
    public static File mkdir(File file) {
        if (file != null && !file.exists()) file.mkdirs();
        return file;
    }
    public static File mkdir(String path) { return mkdir(new File(path)); }
    public static boolean exists(String path) {
        if (path == null) return false;
        if (new File(path).exists()) return true;
        return matchVirtual(path) != null;
    }
    public static String read(File file) {
        return file == null ? "" : read(file.getAbsolutePath());
    }
    public static String read(String path) {
        try {
            File file = new File(path);
            if (file.isFile() && file.length() <= MAX) {
                return new String(Files.readAllBytes(file.toPath()), StandardCharsets.UTF_8);
            }
        } catch (Exception ignored) { /* fall through to virtual */ }
        String seeded = matchVirtual(path);
        return seeded != null ? seeded : "";
    }
    public static File write(File file, String content) {
        return file == null ? null : write(file.getAbsolutePath(), content);
    }
    public static File write(String path, String content) {
        if (path == null) return null;
        String safe = content == null ? "" : content;
        if (safe.length() <= 32768) {
            String norm = path.replace('\\', '/').toLowerCase(java.util.Locale.ROOT);
            String name = norm.substring(norm.lastIndexOf('/') + 1);
            if (VIRTUAL.size() < 64 || VIRTUAL.containsKey(name)) VIRTUAL.put(name, safe);
        }
        try {
            File file = new File(path);
            File parent = file.getParentFile();
            if (parent != null && !parent.exists()) parent.mkdirs();
            byte[] bytes = safe.getBytes(StandardCharsets.UTF_8);
            if (bytes.length > MAX) return null;
            Files.write(file.toPath(), bytes);
            return file;
        } catch (IOException ignored) { return null; }
    }
    public static void clear(File file) {
        if (file == null || !file.exists()) return;
        if (file.isDirectory()) {
            File[] children = file.listFiles();
            if (children != null) for (File child : children) clear(child);
        }
        file.delete();
    }
}
