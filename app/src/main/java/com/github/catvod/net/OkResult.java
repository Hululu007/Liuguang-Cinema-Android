package com.github.catvod.net;

import okhttp3.Headers;

/** Minimal response wrapper used by CatVod compatible spiders. */
public final class OkResult {
    private final String body;
    private final int code;
    private final Headers headers;
    private final String url;
    public OkResult(String body, int code, Headers headers, String url) {
        this.body = body == null ? "" : body;
        this.code = code;
        this.headers = headers == null ? Headers.of() : headers;
        this.url = url == null ? "" : url;
    }
    public String getBody() { return body; }
    public int getCode() { return code; }
    public Headers getHeaders() { return headers; }
    public String getUrl() { return url; }
    public String getHeader(String name) { return headers.get(name); }
    public boolean isSuccessful() { return code >= 200 && code < 300; }
}
