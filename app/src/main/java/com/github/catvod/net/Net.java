package com.github.catvod.net;

import java.io.IOException;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import okhttp3.Call;
import okhttp3.Request;
import okhttp3.Response;

/** Small request API for directory spiders. All network I/O goes through the per-call Binder capability. */
public final class Net {
    public String get(String address) throws IOException { return OkHttp.string(address); }
    public String get(String address, Map<String,String> headers) throws IOException { return OkHttp.string(address,headers); }
    public String get(String address, int timeout) throws IOException {
        Call call = OkHttp.client().newCall(new Request.Builder().url(address).build());
        if (timeout > 0) call.timeout().timeout(Math.min(16000L, timeout < 100 ? timeout * 1000L : timeout), TimeUnit.MILLISECONDS);
        try (Response response = call.execute()) {
            if (response.body() == null) throw new IOException("Empty directory response");
            return response.body().string();
        }
    }
    public String post(String address, String body) throws IOException { return OkHttp.post(address, body).getBody(); }
    public String post(String address, Map<String,String> headers, String body) throws IOException {
        return OkHttp.post(address, headers, body).getBody();
    }
    public String post(String address, String body, Map<String,String> headers) throws IOException {
        return OkHttp.post(address, headers, body).getBody();
    }
    public String postJson(String address, String json) throws IOException { return OkHttp.postJson(address, json).getBody(); }
    public String postJson(String address, Map<String,String> headers, String json) throws IOException {
        return OkHttp.postJson(address, headers, json).getBody();
    }
    public OkResult post(String address, Map<String,String> form, Map<String,String> headers) throws IOException {
        return OkHttp.post(address, form, headers);
    }
    public void sleep(long millis) throws InterruptedException { Thread.sleep(Math.min(21000L, Math.max(0L,millis))); }
}
