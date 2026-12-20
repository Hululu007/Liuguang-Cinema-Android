package com.github.catvod.net;

import com.github.catvod.crawler.Spider;
import java.io.IOException;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import okhttp3.Call;
import okhttp3.MediaType;
import okhttp3.OkHttpClient;
import okhttp3.Request;
import okhttp3.RequestBody;
import okhttp3.Response;

/** Compatibility facade for directory requests in the isolated process. All transport
 * still goes through Spider.client(), which is bridged by the Binder capability. */
public final class OkHttp {
    private OkHttp() {}
    private static final MediaType JSON = MediaType.get("application/json; charset=utf-8");
    private static final MediaType TEXT = MediaType.get("text/plain; charset=utf-8");
    private static final MediaType FORM = MediaType.get("application/x-www-form-urlencoded; charset=utf-8");

    public static OkHttpClient client() { return Spider.client(); }
    public static OkHttpClient client(long timeout) {
        OkHttpClient base = client();
        if (timeout <= 0) return base;
        return base.newBuilder()
            .connectTimeout(timeout, TimeUnit.MILLISECONDS)
            .readTimeout(timeout, TimeUnit.MILLISECONDS)
            .writeTimeout(timeout, TimeUnit.MILLISECONDS).build();
    }
    public static OkHttpClient newClient() { return client(); }
    public static OkHttpClient noRedirect() { return noRedirect(client()); }
    public static OkHttpClient noRedirect(OkHttpClient client) {
        return client.newBuilder().followRedirects(false).followSslRedirects(false).build();
    }
    public static Call newCall(String url) { return newCall(new Request.Builder().url(url).build()); }
    public static Call newCall(String url, Map<String,String> headers) {
        Request.Builder builder = new Request.Builder().url(url);
        applyHeaders(builder, headers);
        return newCall(builder.build());
    }
    public static Call newCall(String url, String tag) {
        return newCall(new Request.Builder().url(url).tag(tag).build());
    }
    public static Call newCall(OkHttpClient client, String url) {
        return client.newCall(new Request.Builder().url(url).build());
    }
    public static Call newCall(String url, Map<String,String> params, Map<String,String> headers) throws IOException {
        Request.Builder builder = new Request.Builder().url(appendQuery(url, params));
        applyHeaders(builder, headers);
        return newCall(builder.build());
    }
    public static Call newCall(Request.Builder builder) { return newCall(builder.build()); }
    public static Call newCall(Request request) { return client().newCall(request); }
    public static String string(String url) throws IOException { return string(url, Collections.emptyMap()); }
    public static String string(String url, Map<String,String> headers) throws IOException {
        Request.Builder builder = new Request.Builder().url(url);
        applyHeaders(builder, headers);
        return string(builder.build());
    }
    public static String string(String url, Map<String,String> params, Map<String,String> headers) throws IOException {
        return get(url, params, headers).getBody();
    }
    public static String string(Request request) throws IOException {
        try (Response response = client().newCall(request).execute()) {
            if (response.body() == null) throw new IOException("Empty response");
            return response.body().string();
        }
    }
    public static byte[] bytes(String url) throws IOException { return bytes(url, Collections.emptyMap()); }
    public static byte[] bytes(String url, Map<String,String> headers) throws IOException {
        Request.Builder builder = new Request.Builder().url(url);
        applyHeaders(builder, headers);
        try (Response response = client().newCall(builder.build()).execute()) {
            if (response.body() == null) throw new IOException("Empty response");
            return response.body().bytes();
        }
    }
    public static OkResult post(String url, String body) throws IOException {
        return post(url, Collections.emptyMap(), body);
    }
    public static OkResult post(String url, Map<String,String> headers, String body) throws IOException {
        return result(postRequest(url, headers, RequestBody.create(JSON, body == null ? "" : body)));
    }
    public static OkResult post(String url, String body, Map<String,String> headers) throws IOException {
        return post(url, headers, body);
    }
    public static OkResult postJson(String url, String json) throws IOException { return post(url, json); }
    public static OkResult postJson(String url, Map<String,String> headers, String json) throws IOException {
        return post(url, headers, json);
    }
    public static OkResult postJson(String url, String json, Map<String,String> headers) throws IOException {
        return post(url, headers, json);
    }
    public static OkResult post(String url, Map<String,String> form, Map<String,String> headers, boolean ignored) throws IOException {
        return postForm(url, form, headers);
    }
    /** CatVod overload: Map second argument is a form, third is headers. */
    public static OkResult post(String url, Map<String,String> form, Map<String,String> headers) throws IOException {
        return postForm(url, form, headers);
    }
    public static OkResult post(String url, String body, Map<String,String> headers, int ignored) throws IOException {
        return result(postRequest(url, headers, RequestBody.create(JSON, body == null ? "" : body)));
    }
    public static OkResult post(String url, Map<String,String> form) throws IOException {
        return postForm(url, form, Collections.emptyMap());
    }
    public static OkResult get(String url, Map<String,String> headers) throws IOException {
        Request.Builder builder = new Request.Builder().url(url);
        applyHeaders(builder, headers);
        return result(builder.build());
    }
    public static void cancel(String tag) {
        if (tag != null && !cn.liuguang.cinema.catalog.DirectoryTransport.cancelManaged(null, tag)) cancel(client(), tag);
    }
    public static void cancel(OkHttpClient client, String tag) {
        if (tag == null) return;
        if (cn.liuguang.cinema.catalog.DirectoryTransport.cancelManaged(client, tag)) return;
        for (Call call : client.dispatcher().queuedCalls()) if (tag.equals(call.request().tag())) call.cancel();
        for (Call call : client.dispatcher().runningCalls()) if (tag.equals(call.request().tag())) call.cancel();
    }
    public static void cancelAll() {
        if (!cn.liuguang.cinema.catalog.DirectoryTransport.cancelManaged(null, null)) cancelAll(client());
    }
    public static void cancelAll(OkHttpClient client) {
        if (!cn.liuguang.cinema.catalog.DirectoryTransport.cancelManaged(client, null)) client.dispatcher().cancelAll();
    }
    public static OkResult get(String url, Map<String,String> params, Map<String,String> headers) throws IOException {
        String address = appendQuery(url, params);
        Request.Builder builder = new Request.Builder().url(address);
        applyHeaders(builder, headers);
        return result(builder.build());
    }
    public static String getLocation(String url) throws IOException {
        return getLocation(url, Collections.emptyMap());
    }
    public static String getLocation(String url, Map<String,String> headers) throws IOException {
        Request.Builder builder = new Request.Builder().url(url);
        applyHeaders(builder, headers);
        try (Response response = noRedirect().newCall(builder.build()).execute()) {
            return response.header("Location");
        }
    }

    private static OkResult postForm(String url, Map<String,String> form, Map<String,String> headers) throws IOException {
        RequestBody body = RequestBody.create(FORM, encodeForm(form));
        return result(postRequest(url, headers, body));
    }
    private static Request postRequest(String url, Map<String,String> headers, RequestBody body) {
        Request.Builder builder = new Request.Builder().url(url).post(body);
        applyHeaders(builder, headers);
        return builder.build();
    }
    private static OkResult result(Request request) throws IOException {
        try (Response response = client().newCall(request).execute()) {
            String text = response.body() == null ? "" : response.body().string();
            return new OkResult(text, response.code(), response.headers(), response.request().url().toString());
        }
    }
    private static void applyHeaders(Request.Builder builder, Map<String,String> headers) {
        if (headers == null) return;
        for (Map.Entry<String,String> entry : headers.entrySet()) {
            String key = entry.getKey();
            String value = entry.getValue();
            if (key != null && value != null) builder.header(key, value);
        }
    }
    private static String appendQuery(String url, Map<String,String> params) throws IOException {
        if (params == null || params.isEmpty()) return url;
        StringBuilder out = new StringBuilder(url);
        out.append(url.contains("?") ? '&' : '?');
        boolean first = true;
        for (Map.Entry<String,String> entry : params.entrySet()) {
            if (!first) out.append('&');
            first = false;
            out.append(URLEncoder.encode(String.valueOf(entry.getKey()), StandardCharsets.UTF_8.name()))
                .append('=').append(URLEncoder.encode(String.valueOf(entry.getValue()), StandardCharsets.UTF_8.name()));
        }
        return out.toString();
    }
    private static String encodeForm(Map<String,String> form) throws IOException {
        if (form == null || form.isEmpty()) return "";
        List<String> pairs = new ArrayList<>();
        for (Map.Entry<String,String> entry : form.entrySet()) {
            pairs.add(URLEncoder.encode(String.valueOf(entry.getKey()), StandardCharsets.UTF_8.name()) + "=" +
                URLEncoder.encode(String.valueOf(entry.getValue()), StandardCharsets.UTF_8.name()));
        }
        return String.join("&", pairs);
    }
}
