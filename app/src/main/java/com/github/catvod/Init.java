package com.github.catvod;

import android.app.Application;
import android.content.Context;
import android.os.Handler;
import android.os.Looper;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.SynchronousQueue;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;

/** Lightweight standard TVBox host facade for directory spiders. */
public final class Init {
    // Worker threads are pooled across archives. Bind the owning context for
    // each request and carry it explicitly through this facade's callbacks.
    private static final ThreadLocal<Context> CURRENT = new ThreadLocal<>();
    private static final ExecutorService EXECUTOR = new ThreadPoolExecutor(
            4, 24, 60L, TimeUnit.SECONDS, new SynchronousQueue<>(), runnable -> {
                Thread thread = new Thread(runnable, "catvod-compat");
                thread.setDaemon(true);
                return thread;
            }, new ThreadPoolExecutor.CallerRunsPolicy());
    private Init() {}
    public static void init(Context value) {
        if (value == null) CURRENT.remove();
        else CURRENT.set(value.getApplicationContext() == null ? value : value.getApplicationContext());
    }
    public static Context context() { return CURRENT.get(); }
    public static Context getContext() { return context(); }
    public static Context get() { return context(); }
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
            } catch (VirtualMachineError fatal) {
                throw fatal;
            } catch (Throwable ignored) {
                // Third-party spider callbacks posted to the compat pool or helper main looper
                // must not take down the entire directory process on optional hook/linkage faults.
            } finally {
                init(previous);
                Thread.currentThread().setContextClassLoader(parent);
            }
        });
    }
    public static void execute(Runnable runnable) { if (runnable != null) EXECUTOR.execute(bind(runnable)); }
    public static void run(Runnable runnable) { post(runnable); }
    public static void run(Runnable runnable, int delay) { postDelayed(runnable, delay); }
    public static void show(String message) {
        try { com.github.catvod.utils.Notify.show(message); } catch (Throwable ignored) {}
    }
    public static void show(String message, int duration) { show(message); }
    public static void post(Runnable runnable) {
        if (runnable == null) return;
        ensureWindow();
        try {
            Looper looper = Looper.getMainLooper();
            if (looper != null) { new Handler(looper).post(bind(runnable)); return; }
        } catch (Throwable ignored) {}
        execute(runnable);
    }
    public static void post(Runnable runnable, long delay) { postDelayed(runnable, delay); }
    public static void postDelayed(Runnable runnable, long delay) {
        if (runnable == null) return;
        ensureWindow();
        try {
            Looper looper = Looper.getMainLooper();
            if (looper != null) { new Handler(looper).postDelayed(bind(runnable), Math.max(0L, delay)); return; }
        } catch (Throwable ignored) {}
        final Runnable scheduled = bind(runnable);
        EXECUTOR.execute(() -> {
            if (delay > 0) {
                try { Thread.sleep(Math.min(30_000L, delay)); }
                catch (InterruptedException ignored) { Thread.currentThread().interrupt(); }
            }
            scheduled.run();
        });
    }
    private static void ensureWindow() {
        try {
            if (Looper.myLooper() == Looper.getMainLooper()) return;
            cn.liuguang.cinema.catalog.DirectoryWindow.ensureOpen();
        } catch (Throwable ignored) {}
    }
    public static android.app.Activity activity() { return getActivity(); }
    public static android.app.Activity getCurrentActivity() { return getActivity(); }
    public static android.app.Activity getActivity() {
        ensureWindow();
        return cn.liuguang.cinema.catalog.DirectoryWindow.currentActivity();
    }
}
