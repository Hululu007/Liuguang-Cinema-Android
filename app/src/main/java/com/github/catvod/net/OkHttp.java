package com.github.catvod.net;

import com.github.catvod.crawler.Spider;
import java.io.IOException;
import java.util.Collections;
import java.util.Map;
import okhttp3.OkHttpClient;
import okhttp3.Request;
import okhttp3.Response;

/** Compatibility facade for read-only directory requests in the isolated process. */
public final class OkHttp {
    private OkHttp() {}
    public static OkHttpClient client() { return Spider.client(); }
    public static String string(String url) throws IOException { return string(url, Collections.emptyMap()); }
    public static String string(String url, Map<String,String> headers) throws IOException {
        Request.Builder builder = new Request.Builder().url(url);
        if (headers != null) headers.forEach(builder::header);
        try (Response response = client().newCall(builder.build()).execute()) {
            if (response.body() == null) throw new IOException("Empty response");
            return response.body().string();
        }
    }
}
