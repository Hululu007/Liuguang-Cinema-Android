package com.github.catvod;

import android.app.Application;
import android.content.Context;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/** Lightweight standard TVBox host facade for directory spiders. */
public final class Init {
    private static volatile Context context;
    private static final ExecutorService EXECUTOR = Executors.newFixedThreadPool(2, runnable -> {
        Thread thread = new Thread(runnable, "catvod-compat");
        thread.setDaemon(true);
        return thread;
    });
    private Init() {}
    public static void init(Context value) {
        if (value != null) context = value.getApplicationContext() == null ? value : value.getApplicationContext();
    }
    public static Context context() { return context; }
    public static Context getContext() { return context; }
    public static Application application() { return context instanceof Application ? (Application) context : null; }
    public static void execute(Runnable runnable) { if (runnable != null) EXECUTOR.execute(runnable); }
    public static void run(Runnable runnable) { if (runnable != null) EXECUTOR.execute(runnable); }
    public static void run(Runnable runnable, int delay) {
        if (runnable == null) return;
        EXECUTOR.execute(() -> {
            if (delay > 0) {
                try { Thread.sleep(Math.min(30_000L, delay)); } catch (InterruptedException ignored) { Thread.currentThread().interrupt(); }
            }
            runnable.run();
        });
    }
    public static android.app.Activity getActivity() { return null; }
}
