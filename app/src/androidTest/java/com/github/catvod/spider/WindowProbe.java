package com.github.catvod.spider;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.Context;
import android.content.SharedPreferences;
import android.widget.Button;
import com.github.catvod.crawler.Spider;
import java.io.DataInputStream;
import java.io.IOException;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import okhttp3.Call;
import okhttp3.Callback;
import okhttp3.Request;
import okhttp3.Response;
import org.json.JSONArray;
import org.json.JSONObject;

/** An independent, locally built archive. No provider IDs, tokens or share links.
 * Reads its settings only during initialization, like SDK singletons do. */
public final class WindowProbe extends Spider {
    private static final String OPTIONS = "playback";
    private int port;
    private int workers;
    private int line;

    @Override public void init(Context app, String ext) throws Exception {
        try (DataInputStream in = new DataInputStream(WindowProbe.class.getClassLoader()
                .getResourceAsStream("fixture/transport"))) {
            port = in.readInt();
            if (port < 1024 || port > 65535 || in.read() != -1) throw new IllegalArgumentException();
        }
        SharedPreferences prefs = app.getSharedPreferences(OPTIONS, Context.MODE_PRIVATE);
        workers = prefs.getInt("downloadThreads",1);
        line = prefs.getInt("source",1);
        if (workers < 1 || workers > 3 || line < 1 || line > 2) throw new IllegalStateException();
    }

    @Override public String homeContent(boolean filters) throws Exception {
        return new JSONObject().put("list",new JSONArray().put(new JSONObject()
            .put("vod_id","options-" + workers + "-" + line)
            .put("vod_name","播放设置"))).toString();
    }

    @Override public String detailContent(List<String> ids) {
        final Activity owner = getActivity();
        if (owner == null) return "";
        com.github.catvod.Init.postDelayed(() -> {
            if (owner != getActivity()) return;
            new AlertDialog.Builder(owner).setTitle("受控并发设置")
                .setPositiveButton("打开下一步", (dialog,which) -> {
                    // No worker ThreadLocal survives this platform click.
                    com.github.catvod.Init.postDelayed(() -> {
                        if (com.github.catvod.Init.context() != getContext() || getActivity() != owner) return;
                        Button save = new Button(owner);
                        save.setText("应用三路读取");
                        save.setOnClickListener(view -> {
                            owner.getSharedPreferences(OPTIONS,Context.MODE_PRIVATE).edit()
                                .putInt("downloadThreads",3).putInt("source",2).apply();
                            owner.finish();
                        });
                        owner.setContentView(save);
                    },640);
                }).setNegativeButton("关闭",null).show();
        },530);
        return "";
    }

    @Override public String action(String value) throws Exception {
        final Activity owner = getActivity();
        if (value.startsWith("{")) {
            JSONObject request = new JSONObject(value);
            if (request.getInt("mark") != 717) throw new IllegalArgumentException();
            if ("ui-window".equals(request.getString("actionId"))) {
                if (owner == null || !"请在应用内操作".equals(request.getString("msg")))
                    throw new IllegalStateException();
                return detailContent(java.util.Collections.emptyList());
            }
            SharedPreferences prefs = getContext().getSharedPreferences(OPTIONS,Context.MODE_PRIVATE);
            if ("ui-choices".equals(request.getString("actionId"))) {
                if (!"请在应用内操作".equals(request.getString("msg"))) throw new IllegalArgumentException();
                JSONArray fields = new JSONArray();
                fields.put(new JSONObject().put("id","downloadThreads").put("label","下载并发").put("value","1")
                    .put("choices",new JSONArray().put(new JSONObject().put("label","保持一路").put("value","1"))
                        .put(new JSONObject().put("label","改用三路").put("value","3"))));
                for (int i=2; i<=17; i++)
                    fields.put(new JSONObject().put("key","setting"+i).put("label","线路选项"+i).put("value","default"+i));
                return new JSONObject().put("type","input").put("title","并发与线路")
                    .put("fields",fields).put("button",1).put("action",new JSONObject()
                        .put("actionId","ui-commit").put("mark",717)).toString();
            }
            if ("ui-commit".equals(request.getString("actionId"))) {
                if (request.length()!=19 || request.getInt("downloadThreads")!=3 ||
                    !"line2".equals(request.getString("setting17"))) throw new IllegalArgumentException();
                for (int i=2; i<=16; i++)
                    if (!("default"+i).equals(request.getString("setting"+i))) throw new IllegalArgumentException();
                if (prefs.getBoolean("submitted",false)) throw new IllegalStateException();
                prefs.edit().putInt("downloadThreads",3).putInt("source",2).putBoolean("submitted",true).apply();
                return new JSONObject().put("status","success").put("msg","线路已由组件写入")
                    .put("refresh","stale").put("action","stale").toString();
            }
            throw new IllegalArgumentException();
        }
        if (owner == null) return "{\"msg\":\"local only\"}";
        if (!"discard".equals(value)) throw new IllegalArgumentException();
        com.github.catvod.Init.post(() -> {
            owner.getSharedPreferences(OPTIONS,Context.MODE_PRIVATE).edit().putInt("downloadThreads",2).apply();
            Button form = new Button(owner);
            form.setText("等待放弃更改");
            owner.setContentView(form);
        });
        return "";
    }

    @Override public String playerContent(String flag, String id, List<String> extra) throws Exception {
        if (!id.startsWith("magnet:?xt=urn:btih:") && !id.equals("https://pan.quark.cn/s/aaaaaaaaaaaa"))
            throw new IllegalArgumentException();
        return new JSONObject().put("parse",0).put("url","proxy://do=read&line=" + line).toString();
    }

    @Override public Object[] proxyLocal(Map<String,String> args) throws Exception {
        if ("progressive".equals(args.get("do"))) {
            long start;
            long count;
            if ("bytes=1048576-18874367".equals(args.get("range"))) {
                start = 1048576;
                count = 17825792;
            } else if ("bytes=19713293-19975436".equals(args.get("range"))) {
                start = 19713293;
                count = 262144;
            } else throw new IllegalArgumentException();
            Map<String,String> headers = new java.util.HashMap<>();
            headers.put("Content-Range","bytes " + start + "-" + (start+count-1) + "/20971520");
            headers.put("Content-Length",Long.toString(count));
            java.io.InputStream bytes = new java.io.InputStream() {
                long offset;
                @Override public int read() { return offset < count ? (int)((start + offset++) & 255) : -1; }
                @Override public int read(byte[] b,int off,int size) {
                    if (offset >= count) return -1;
                    int take = (int)Math.min(count-offset,size);
                    for (int i=0; i<take; i++) b[off+i]=(byte)(start+offset+i);
                    offset += take;
                    return take;
                }
            };
            return new Object[]{206,"video/mp4",headers,bytes};
        }
        if (!"read".equals(args.get("do")) || !Integer.toString(line).equals(args.get("line")))
            throw new IllegalStateException();
        CountDownLatch replies = new CountDownLatch(workers);
        AtomicInteger total = new AtomicInteger();
        for (int i=0; i<workers; i++) {
            Request request = new Request.Builder().url("http://127.0.0.1:" + port + "/line/" + line)
                .header("Range","bytes=" + i + "-" + i).build();
            client().newCall(request).enqueue(new Callback() {
                public void onFailure(Call call, IOException error) { replies.countDown(); }
                public void onResponse(Call call, Response response) throws IOException {
                    try (Response r = response) {
                        if (r.code()==206 && r.body()!=null && "x".equals(r.body().string())) total.incrementAndGet();
                    } finally { replies.countDown(); }
                }
            });
        }
        if (!replies.await(6,TimeUnit.SECONDS) || total.get()!=workers) throw new IOException("missing worker");
        return new Object[]{200,"application/octet-stream",new byte[]{(byte)line,(byte)workers}};
    }
}
