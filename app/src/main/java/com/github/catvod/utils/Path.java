package com.github.catvod.utils;

import android.content.Context;
import com.github.catvod.Init;
import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.URL;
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

    public interface CredentialLookup {
        String read(String key);
    }

    private static final ThreadLocal<CredentialLookup> CREDENTIAL_BRIDGE = new ThreadLocal<>();

    public static void setCredentialBridge(CredentialLookup bridge) {
        if (bridge == null) CREDENTIAL_BRIDGE.remove();
        else CREDENTIAL_BRIDGE.set(bridge);
    }

    private static String credentialAlias(String fileName) {
        if (fileName == null || fileName.isEmpty()) return null;
        switch (fileName) {
            case "quark.txt":
            case "quark_cookie.txt":
            case "quarkcookie.txt":
            case "quark_ck.txt":
            case "quark_cookie":
            case "pan_quark.txt":
            case "quark_pan_cookie.txt":
            case "cookie_quark.txt":
                return "quark_cookie";
            case "uc.txt":
            case "uc_cookie.txt":
            case "uccookie.txt":
            case "uc_ck.txt":
            case "uc_cookie":
            case "pan_uc.txt":
            case "uc_token.txt":
            case "uc_pan_cookie.txt":
            case "cookie_uc.txt":
                return "uc_cookie";
            case "baidu.txt":
            case "baidu_cookie.txt":
            case "baiducookie.txt":
            case "baidu_ck.txt":
            case "baidu_cookie":
            case "bd_cookie.txt":
            case "cookie_baidu.txt":
                return "baidu_cookie";
            case "bduss.txt":
            case "baidu_bduss.txt":
                return "baidu_bduss";
            case "bili.txt":
            case "bili_cookie.txt":
            case "bili_ck.txt":
            case "bili_cookie":
            case "bilibili.txt":
            case "bilibili_cookie.txt":
            case "bilicookie.txt":
            case "cookie_bili.txt":
                return "bili_cookie";
            case "ali_access_token.txt":
            case "ali_token.txt":
            case "alipan_token.txt":
            case "aliyun_token.txt":
            case "ali.txt":
            case "alipan_access_token.txt":
            case "aliyun_access_token.txt":
                return "ali_access_token";
            default:
                return null;
        }
    }

    private static String matchBridge(String path) {
        if (path == null || path.isEmpty()) return null;
        CredentialLookup bridge = CREDENTIAL_BRIDGE.get();
        if (bridge == null) return null;
        String norm = path.replace('\\', '/').toLowerCase(java.util.Locale.ROOT);
        String name = norm.substring(norm.lastIndexOf('/') + 1);
        String alias = credentialAlias(name);
        if (alias == null) return null;
        try {
            String value = bridge.read(alias);
            return (value != null && !value.isEmpty()) ? value : null;
        } catch (Throwable ignored) {
            return null;
        }
    }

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
    public static File jar() { return mkdir(new File(cache(), "jar")); }
    public static File jar(String name) { return new File(jar(), Util.md5(name == null ? "" : name) + ".jar"); }
    public static File cache(String name) { return new File(cache(), name); }
    public static File files(String name) { return new File(files(), name); }
    public static File tv() { return files(); }
    public static File sd() { return files(); }
    public static File d() { return files(); }
    public static File mkdir(File file) {
        if (file != null && !file.exists()) file.mkdirs();
        return file;
    }
    public static File mkdir(String path) { return mkdir(new File(path)); }
    private static String localPath(String path) {
        if (path == null) return null;
        if (path.regionMatches(true, 0, "file://", 0, 7)) {
            try {
                java.net.URI uri = new java.net.URI(path);
                if ("file".equalsIgnoreCase(uri.getScheme()) &&
                    (uri.getRawAuthority() == null || uri.getRawAuthority().isEmpty() ||
                     "localhost".equalsIgnoreCase(uri.getRawAuthority()))) {
                    return new File(uri).getAbsolutePath();
                }
            } catch (Exception ignored) { /* keep original string */ }
        }
        return path;
    }
    public static boolean exists(String path) {
        if (path == null) return false;
        if (matchBridge(path) != null) return true;
        String resolved = localPath(path);
        if (resolved != null && new File(resolved).exists()) return true;
        return matchVirtual(path) != null;
    }
    public static String read(File file) {
        return file == null ? "" : read(file.getAbsolutePath());
    }
    public static String read(String path) {
        String bridged = matchBridge(path);
        if (bridged != null) return bridged;
        try {
            String resolved = localPath(path);
            File file = new File(resolved);
            if (file.isFile() && file.length() <= MAX) {
                String disk = new String(Files.readAllBytes(file.toPath()), StandardCharsets.UTF_8);
                if (!disk.trim().isEmpty()) return disk;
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
        String norm = path.replace('\\', '/').toLowerCase(java.util.Locale.ROOT);
        String name = norm.substring(norm.lastIndexOf('/') + 1);
        if (safe.isEmpty()) {
            VIRTUAL.remove(norm);
            VIRTUAL.remove(name);
            try {
                File file = new File(path);
                if (file.exists()) { file.setWritable(true, true); file.delete(); }
                return file;
            } catch (Exception ignored) { return null; }
        }
        if (safe.length() <= 32768) {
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
        if (file == null) return;
        String norm = file.getAbsolutePath().replace('\\', '/').toLowerCase(java.util.Locale.ROOT);
        String name = norm.substring(norm.lastIndexOf('/') + 1);
        VIRTUAL.remove(norm);
        VIRTUAL.remove(name);
        if (!file.exists()) return;
        if (file.isDirectory()) {
            File[] children = file.listFiles();
            if (children != null) for (File child : children) clear(child);
        }
        file.delete();
    }
    public static File download(String url) {
        if (url == null || url.trim().isEmpty()) return null;
        String name = Util.getFileName(url.trim());
        if (name.isEmpty()) name = "download-" + Integer.toHexString(url.hashCode());
        name = name.replaceAll("[^A-Za-z0-9._-]", "_");
        if (name.length() > 120) name = name.substring(0, 120);
        return download(url.trim(), new File(jar(), name));
    }
    public static File download(String url, File file) {
        if (url == null || url.trim().isEmpty() || file == null) return null;
        try {
            File target = file;
            if (target.isDirectory()) {
                String name = Util.getFileName(url.trim());
                if (name.isEmpty()) name = "download-" + Integer.toHexString(url.hashCode());
                name = name.replaceAll("[^A-Za-z0-9._-]", "_");
                if (name.length() > 120) name = name.substring(0, 120);
                target = new File(target, name);
            }
            if (target.isFile() && target.length() > 0) return target;
            File parent = target.getParentFile();
            if (parent != null && !parent.exists()) parent.mkdirs();
            HttpURLConnection connection = (HttpURLConnection) new URL(url.trim()).openConnection();
            connection.setInstanceFollowRedirects(true);
            connection.setConnectTimeout(15000);
            connection.setReadTimeout(20000);
            connection.setRequestProperty("User-Agent", Util.CHROME);
            try {
                int code = connection.getResponseCode();
                if (code < 200 || code > 299) return null;
                File temp = new File(target.getParentFile(), target.getName() + ".part");
                long total = 0;
                try (InputStream input = connection.getInputStream(); FileOutputStream output = new FileOutputStream(temp)) {
                    byte[] buffer = new byte[16384];
                    int read;
                    while ((read = input.read(buffer)) >= 0) {
                        total += read;
                        if (total > MAX) { temp.delete(); return null; }
                        output.write(buffer, 0, read);
                    }
                }
                if (target.exists()) target.delete();
                if (!temp.renameTo(target)) { temp.delete(); return null; }
                return target;
            } finally { connection.disconnect(); }
        } catch (Exception ignored) { return null; }
    }
    public static File download(String url, String name) {
        if (url == null || url.trim().isEmpty()) return null;
        String safe = (name == null ? "" : name).replaceAll("[^A-Za-z0-9._-]", "_");
        if (safe.isEmpty()) return download(url);
        if (safe.length() > 120) safe = safe.substring(0, 120);
        return download(url.trim(), new File(jar(), safe));
    }
}
