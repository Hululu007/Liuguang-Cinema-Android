package com.github.catvod.utils;

import java.net.URLDecoder;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.util.Base64;
import java.util.Locale;
import java.util.UUID;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** Lightweight standard CatVod utility helpers. */
public final class Util {
    private static final char[] HEX = "0123456789abcdef".toCharArray();
    private static final SecureRandom RANDOM = new SecureRandom();
    public static final String CHROME = "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/124.0.0.0 Safari/537.36";
    public static final String WEB_VIEW = "Mozilla/5.0 (Linux; Android 14) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/124.0.0.0 Mobile Safari/537.36";
    private static final Pattern VIDEO = Pattern.compile(
        "(?i)\\.(?:m3u8?|mp4|mkv|webm|flv|avi|mov|wmv|ts|m4v|mpd|rmvb|rm|mpe?g|3gp)(?:$|[?#&])");
    private Util() {}
    private static String digest(String algorithm, String input) {
        try {
            byte[] bytes = MessageDigest.getInstance(algorithm).digest((input == null ? "" : input).getBytes(StandardCharsets.UTF_8));
            char[] out = new char[bytes.length * 2];
            for (int i = 0; i < bytes.length; i++) {
                int value = bytes[i] & 0xff;
                out[i * 2] = HEX[value >>> 4];
                out[i * 2 + 1] = HEX[value & 15];
            }
            return new String(out);
        } catch (Exception ignored) { return ""; }
    }
    public static String md5(String input) { return digest("MD5", input); }
    public static String sha1(String input) { return digest("SHA-1", input); }
    public static String sha256(String input) { return digest("SHA-256", input); }
    public static String base64Encode(String input) {
        return Base64.getEncoder().encodeToString((input == null ? "" : input).getBytes(StandardCharsets.UTF_8));
    }
    public static String base64Decode(String input) {
        try { return new String(Base64.getDecoder().decode(input == null ? "" : input), StandardCharsets.UTF_8); }
        catch (Exception ignored) { return ""; }
    }
    public static String urlEncode(String input) {
        try { return URLEncoder.encode(input == null ? "" : input, StandardCharsets.UTF_8.name()); }
        catch (Exception ignored) { return input == null ? "" : input; }
    }
    public static String urlDecode(String input) {
        try { return URLDecoder.decode(input == null ? "" : input, StandardCharsets.UTF_8.name()); }
        catch (Exception ignored) { return input == null ? "" : input; }
    }
    public static boolean isEmpty(String value) { return value == null || value.isEmpty(); }
    public static boolean isNotEmpty(String value) { return value != null && !value.isEmpty(); }
    public static boolean isNull(String value) { return isEmpty(value) || "null".equalsIgnoreCase(value); }
    public static int parseInt(String value) { return parseInt(value, 0); }
    public static int parseInt(String value, int fallback) {
        try { return Integer.parseInt(value == null ? "" : value.trim()); } catch (Exception ignored) { return fallback; }
    }
    public static String rand(int length) {
        int size = Math.max(1, Math.min(256, length));
        String alphabet = "abcdefghijklmnopqrstuvwxyzABCDEFGHIJKLMNOPQRSTUVWXYZ0123456789";
        StringBuilder out = new StringBuilder(size);
        for (int i = 0; i < size; i++) out.append(alphabet.charAt(RANDOM.nextInt(alphabet.length())));
        return out.toString();
    }
    public static String uuid() { return UUID.randomUUID().toString(); }
    public static String getFileName(String url) {
        if (url == null) return "";
        String value = url;
        int query = value.indexOf('?');
        if (query >= 0) value = value.substring(0, query);
        int hash = value.indexOf('#');
        if (hash >= 0) value = value.substring(0, hash);
        return value.substring(value.lastIndexOf('/') + 1);
    }
    public static String findByRegex(String input, String regex) {
        if (input == null || regex == null) return "";
        try {
            Matcher matcher = Pattern.compile(regex).matcher(input);
            if (!matcher.find()) return "";
            return matcher.groupCount() >= 1 ? matcher.group(1) : matcher.group(0);
        } catch (Exception ignored) { return ""; }
    }
    public static String findByRegex(String input, String regex, int group) {
        if (input == null || regex == null || group < 0) return "";
        try {
            Matcher matcher = Pattern.compile(regex).matcher(input);
            if (!matcher.find() || group > matcher.groupCount()) return "";
            return matcher.group(group);
        } catch (Exception ignored) { return ""; }
    }
    public static boolean isVideoFormat(String url) {
        return url != null && VIDEO.matcher(url).find();
    }
    public static String removeExt(String url) {
        if (url == null || url.isEmpty()) return "";
        int pathEnd = url.length();
        int query = url.indexOf('?');
        int hash = url.indexOf('#');
        if (query >= 0) pathEnd = Math.min(pathEnd, query);
        if (hash >= 0) pathEnd = Math.min(pathEnd, hash);
        int slash = url.lastIndexOf('/', pathEnd - 1);
        int dot = url.lastIndexOf('.', pathEnd - 1);
        if (dot > slash && dot + 1 < pathEnd) {
            String ext = url.substring(dot + 1, pathEnd);
            if (ext.matches("[A-Za-z0-9]{1,8}")) return url.substring(0, dot) + url.substring(pathEnd);
        }
        return url;
    }
    public static String fixUrl(String url) {
        if (url == null) return "";
        String value = url.trim();
        if (value.startsWith("//")) return "https:" + value;
        if (value.startsWith("http://") || value.startsWith("https://")) return value;
        if (value.startsWith("www.")) return "http://" + value;
        return value;
    }
    public static String safe(String value, String fallback) { return isEmpty(value) ? fallback : value; }
    public static String lower(String value) { return value == null ? "" : value.toLowerCase(Locale.ROOT); }
}
