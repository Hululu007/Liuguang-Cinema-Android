package com.github.catvod.spider;

import android.content.Context;
import android.os.Looper;
import com.github.catvod.crawler.Spider;
import java.io.DataInputStream;
import java.io.IOException;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import okhttp3.Call;
import okhttp3.FormBody;
import okhttp3.OkHttpClient;
import okhttp3.Request;
import okhttp3.Response;
import org.json.JSONArray;
import org.json.JSONObject;

/** Instrumentation APK only. All addresses are loopback and the fixture
 * provides only a binary port, never credentials or repository parameters. */
public final class ClientProbe extends Spider {
    private static int port;
    private static int sequence;
    private static OkHttpClient template;
    private static OkHttpClient lastSite;
    private static String lastKey;
    private static Call stale;
    private OkHttpClient cached;

    static void bootstrap() {
        try (DataInputStream in = new DataInputStream(ClientProbe.class.getClassLoader()
                .getResourceAsStream("fixture/transport"))) {
            port = in.readInt();
            if (port < 1024 || port > 65535 || in.read() != -1) throw new IllegalArgumentException();
        } catch (IOException error) { throw new IllegalStateException(error); }
        template = client().newBuilder().addInterceptor(chain ->
            chain.proceed(chain.request().newBuilder().header("X-Template","unexpected").build())).build();
    }

    @Override public void init(Context context, String ext) {
        if (template == null || Init.count != 1 || !siteKey.matches("[ab]")) throw new IllegalStateException();
        cached = client().newBuilder().build();
    }

    private Request.Builder request(String path) {
        return new Request.Builder().url("http://127.0.0.1:" + port + "/" + siteKey + "/" + sequence + "/" + path);
    }

    private static void read(Call call) throws Exception {
        try (Response response = call.execute()) {
            if (response.code() != 200 || response.body() == null || !"ok".equals(response.body().string()))
                throw new IllegalStateException("unexpected response");
        }
    }

    @Override public String homeContent(boolean filters) throws Exception {
        sequence++;
        if (stale != null) {
            try (Response unexpected = stale.execute()) { throw new IllegalStateException("stale call"); }
            catch (IOException expected) { /* Issued before the prior owner left. */ }
        }
        if (lastSite != null && !siteKey.equals(lastKey)) {
            try {
                lastSite.newCall(request("forbidden").build());
                throw new AssertionError("foreign client");
            } catch (IllegalStateException expected) { /* No request may be created here. */ }
        }
        stale = template.newCall(request("forbidden").build());
        lastSite = cached;
        lastKey = siteKey;
        read(cached.newCall(request("site").build()));

        CompletableFuture<Boolean> finished = new CompletableFuture<>();
        com.github.catvod.Init.post(() -> {
            try {
                if (Looper.myLooper() != Looper.getMainLooper() || com.github.catvod.Init.context() != context)
                    throw new IllegalStateException("missing main context");
                Call prepared = template.newCall(request("sdk").build());
                com.github.catvod.Init.execute(() -> {
                    try {
                        if (Looper.myLooper() == Looper.getMainLooper() || com.github.catvod.Init.context() != context ||
                            client() == null) throw new IllegalStateException("missing worker context");
                        read(prepared);
                        finished.complete(true);
                    } catch (Throwable error) { finished.completeExceptionally(error); }
                });
            } catch (Throwable error) { finished.completeExceptionally(error); }
        });
        finished.get(8,TimeUnit.SECONDS);
        JSONObject row = new JSONObject().put("vod_id",siteKey + sequence).put("vod_name","目录请求");
        return new JSONObject().put("list",new JSONArray().put(row)).toString();
    }

    @Override public String action(String command) throws Exception {
        if (!"submit".equals(command)) throw new IllegalArgumentException();
        Request task = request("save").post(new FormBody.Builder().add("mode","3").build()).build();
        try (Response response = cached.newCall(task).execute()) {
            if (response.code() != 307) throw new IllegalStateException("replayed action");
        }
        return new JSONObject().put("type","msg").put("msg","checked").toString();
    }
}
