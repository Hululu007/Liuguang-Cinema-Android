package com.github.catvod;

import android.app.Application;
import android.content.Context;
import android.os.Handler;
import android.os.Looper;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/** Lightweight standard TVBox host facade for directory spiders. */
public final class Init {
    // Worker threads are pooled across archives. Bind the owning context for
    // each request and carry it explicitly through this facade's callbacks.
    private static final ThreadLocal<Context> CURRENT = new ThreadLocal<>();
    private static final ExecutorService EXECUTOR = Executors.newFixedThreadPool(2, runnable -> {
        Thread thread = new Thread(runnable, "catvod-compat");
        thread.setDaemon(true);
        return thread;
    });
    private Init() {}
    public static void init(Context value) {
        if (value == null) CURRENT.remove();
        else CURRENT.set(value.getApplicationContext() == null ? value : value.getApplicationContext());
    }
    public static Context context() { return CURRENT.get(); }
    public static Context getContext() { return context(); }
    public static Application application() { return context() instanceof Application ? (Application) context() : null; }
    private static Runnable bind(Runnable runnable) {
        Context owner = context();
        if (owner == null) {
            Runnable callback = cn.liuguang.cinema.catalog.DirectoryWindow.bindCallback(runnable);
            if (callback != null) return callback;
        }
        return cn.liuguang.cinema.catalog.DirectoryTransport.bind(() -> {
            Context previous = context();
            ClassLoader parent = Thread.currentThread().getContextClassLoader();
            try {
                init(owner);
                if (owner != null) Thread.currentThread().setContextClassLoader(owner.getClassLoader());
                runnable.run();
            } finally {
                init(previous);
                Thread.currentThread().setContextClassLoader(parent);
            }
        });
    }
    public static void execute(Runnable runnable) { if (runnable != null) EXECUTOR.execute(bind(runnable)); }
    public static void run(Runnable runnable) { execute(runnable); }
    public static void run(Runnable runnable, int delay) {
        if (runnable == null) return;
        Runnable scheduled = bind(runnable);
        EXECUTOR.execute(() -> {
            if (delay > 0) {
                try { Thread.sleep(Math.min(30_000L, delay)); } catch (InterruptedException ignored) { Thread.currentThread().interrupt(); }
            }
            scheduled.run();
        });
    }
    public static void show(String message) {
        try { com.github.catvod.utils.Notify.show(message); } catch (Throwable ignored) {}
    }
    public static void show(String message, int duration) { show(message); }
    public static void post(Runnable runnable) {
        if (runnable == null) return;
        try {
            Looper looper = Looper.getMainLooper();
            if (looper != null) { new Handler(looper).post(bind(runnable)); return; }
        } catch (Throwable ignored) {}
        execute(runnable);
    }
    public static void postDelayed(Runnable runnable, long delay) {
        if (runnable == null) return;
        try {
            Looper looper = Looper.getMainLooper();
            if (looper != null) { new Handler(looper).postDelayed(bind(runnable), Math.max(0L, delay)); return; }
        } catch (Throwable ignored) {}
        run(runnable, (int) Math.min(Integer.MAX_VALUE, Math.max(0L, delay)));
    }
    public static android.app.Activity getActivity() {
        return cn.liuguang.cinema.catalog.DirectoryWindow.currentActivity();
    }
}
