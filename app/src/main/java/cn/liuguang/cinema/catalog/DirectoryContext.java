package cn.liuguang.cinema.catalog;

import android.app.Application;
import android.app.Activity;
import android.os.Bundle;
import android.content.Context;
import android.content.SharedPreferences;
import android.os.Handler;
import android.os.Looper;
import cn.liuguang.cinema.data.SiteAccounts;
import java.io.File;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import java.util.WeakHashMap;

/** The isolated UID has no credential-encrypted storage. Keep guest settings in
 * this application facade, scoped to the current verified archive and caller.
 * In the native helper process, provide a dedicated private scratch directory so
 * reviewed spiders that unpack ABI .so assets can call System.load without touching host data. */
final class DirectoryContext extends Application {
    private final Map<String, Preferences> stores = new HashMap<>();
    private final boolean isolated;
    private final ThreadLocal<DirectoryOptions.Edits> edits = new ThreadLocal<>();
    void editSettings(DirectoryOptions.Edits changes) {
        if (changes == null || isolated) edits.remove();
        else edits.set(changes);
    }
    private DirectoryOptions.Edits currentEdits() {
        DirectoryOptions.Edits changes = edits.get();
        return changes != null ? changes : DirectoryWindow.currentEdits(this);
    }
    synchronized void restoreSettings(String raw) {
        if (isolated || raw == null || raw.isEmpty()) return;
        Map<String, Map<String,Object>> restored = DirectoryOptions.restore(raw);
        stores.clear();
        restored.forEach((namespace,values) -> {
            Preferences prefs = new Preferences(namespace);
            prefs.data.putAll(values);
            stores.put(namespace,prefs);
        });
    }
    private final ThreadLocal<IReadPublic> cookieBridge = new ThreadLocal<>();
    void setCookieBridge(IReadPublic network) {
        if (network == null || isolated) {
            cookieBridge.remove();
            com.github.catvod.utils.Path.setCredentialBridge(null);
        } else {
            cookieBridge.set(network);
            com.github.catvod.utils.Path.setCredentialBridge(key -> mapped(key, false, null));
        }
    }
    boolean hasCookieBridge() { return cookieBridge.get() != null; }
    private IReadPublic currentCookieBridge() {
        IReadPublic bridge = cookieBridge.get();
        return bridge != null ? bridge : DirectoryWindow.currentCookieBridge(this);
    }
    private String mapped(String key, boolean write, String value) {
        IReadPublic bridge = currentCookieBridge();
        if (bridge == null || key == null || key.length() > 48) return null;
        // Never send oversized writes across Binder. Preserve unrelated
        // private keys even when their names happen to contain "cookie".
        if (value != null && value.length() > 4096) return mapped(key, false, null) == null ? null : "";
        try {
            String result = bridge.cookie(key, write, value == null ? "" : value);
            return "-".equals(result) ? null : (result == null ? "" : result);
        } catch (android.os.RemoteException ex) { return ""; }
    }
    private File scratchRoot;
    private String archiveKey;
    private boolean persistent;
    DirectoryContext(Context base) { this(base, true); }
    DirectoryContext(Context base, boolean isolated) {
        this.isolated = isolated;
        attachBaseContext(base);
    }
    @Override public Context getApplicationContext() { return this; }
    // Some catalog adapters resolve their delegate via context.getClassLoader()
    // instead of their own Class. Never use another repository's loader.
    private volatile ClassLoader archiveLoader;
    void setArchiveLoader(ClassLoader value) { archiveLoader = value; }
    @Override public ClassLoader getClassLoader() {
        ClassLoader loader = archiveLoader;
        return loader == null ? super.getClassLoader() : loader;
    }

    // This Application is a per-archive facade, so Android will not dispatch
    // lifecycle events to it. Forward only the actual window owned by this runtime.
    private final java.util.concurrent.CopyOnWriteArrayList<ActivityLifecycleCallbacks> observers =
        new java.util.concurrent.CopyOnWriteArrayList<>();
    private volatile Activity currentWindow;
    @Override public void registerActivityLifecycleCallbacks(ActivityLifecycleCallbacks observer) {
        if (!isolated && observer != null) observers.addIfAbsent(observer);
    }
    @Override public void unregisterActivityLifecycleCallbacks(ActivityLifecycleCallbacks observer) {
        observers.remove(observer);
    }
    private void dispatch(Activity activity, java.util.function.Consumer<ActivityLifecycleCallbacks> call) {
        if (activity != currentWindow) return;
        DirectoryWindow.dispatchNetwork(this, activity, () -> {
            for (ActivityLifecycleCallbacks observer : observers) {
                try { call.accept(observer); }
                catch (RuntimeException | LinkageError ignored) { /* A component cannot abort host cleanup. */ }
            }
        });
    }
    void attachWindow(Activity activity, Bundle state) {
        if (isolated) return;
        currentWindow = activity;
        dispatch(activity, callback -> callback.onActivityCreated(activity, state));
    }
    void windowStarted(Activity activity) { dispatch(activity, callback -> callback.onActivityStarted(activity)); }
    void windowResumed(Activity activity) { dispatch(activity, callback -> callback.onActivityResumed(activity)); }
    void windowPaused(Activity activity) { dispatch(activity, callback -> callback.onActivityPaused(activity)); }
    void windowStopped(Activity activity) { dispatch(activity, callback -> callback.onActivityStopped(activity)); }
    void detachWindow(Activity activity) {
        dispatch(activity, callback -> callback.onActivityDestroyed(activity));
        if (currentWindow == activity) currentWindow = null;
    }

    synchronized void setArchiveKey(String key) {
        if (isolated || key == null || key.isEmpty()) return;
        if (!key.matches("[a-f0-9]{64}")) throw new IllegalArgumentException();
        if (key.equals(archiveKey)) return;
        if (archiveKey != null) throw new IllegalStateException();
        archiveKey = key;
        persistent = true;
        scratchRoot = null;
    }

    private static void chmodOwnerOnly(File file, boolean directory) {
        runCatchingSet(file, directory);
    }
    private static void runCatchingSet(File file, boolean directory) {
        try {
            file.setReadable(true, true);
            file.setWritable(true, true);
            if (directory) file.setExecutable(true, true);
            else file.setExecutable(false, false);
        } catch (Throwable ignored) {}
    }
    private static void makeReadOnly(File file) {
        try {
            file.setWritable(false, false);
            file.setReadable(true, true);
            file.setExecutable(false, false);
        } catch (Throwable ignored) {}
    }
    private static boolean archiveFile(String name) {
        String lower = name.toLowerCase(java.util.Locale.ROOT);
        return lower.endsWith(".so") || lower.matches(".*\\.so(?:\\.[0-9]{1,4}){1,3}") ||
                lower.endsWith(".dex") || lower.endsWith(".jar");
    }
    private static void lockdown(File file) {
        if (file == null || Files.isSymbolicLink(file.toPath()) || !file.exists()) return;
        if (file.isDirectory()) {
            File[] children = file.listFiles();
            if (children != null) for (File child : children) lockdown(child);
            chmodOwnerOnly(file, true);
        } else if (archiveFile(file.getName())) {
            makeReadOnly(file);
        }
    }
    private static void normalizeDirs(File file) {
        if (file == null || Files.isSymbolicLink(file.toPath()) || !file.isDirectory()) return;
        File[] children = file.listFiles();
        if (children != null) for (File child : children) {
            if (child.isDirectory()) normalizeDirs(child);
        }
        chmodOwnerOnly(file, true);
    }

    synchronized int lockdownScratch() {
        if (isolated) return 0;
        File root = scratchRoot;
        if (root == null) return 0;
        lockdown(root);
        return 1;
    }

    synchronized void normalizeScratchDirectories() {
        if (isolated) return;
        normalizeDirs(scratchRoot);
    }

    private static File privateDirectory(File parent, String child) {
        if (child.isEmpty() || child.equals(".") || child.equals("..") ||
                child.indexOf('/') >= 0 || child.indexOf('\\') >= 0 || child.indexOf('\0') >= 0)
            throw new IllegalArgumentException();
        File dir = new File(parent,child);
        if (Files.isSymbolicLink(dir.toPath()) || (!dir.isDirectory() && !dir.mkdir() && !dir.isDirectory()))
            throw new SecurityException("Directory storage unavailable");
        chmodOwnerOnly(dir, true);
        return dir;
    }

    private synchronized File scratchDir(String child) {
        if (isolated) return null;
        if (scratchRoot == null) {
            File base = null;
            try { base = super.getCodeCacheDir(); } catch (Throwable ignored) {}
            if (base == null) {
                try { base = super.getCacheDir(); } catch (Throwable ignored) {}
            }
            if (base == null) throw new SecurityException("Directory storage unavailable");
            File parent = privateDirectory(base, "spider-work");
            String name = archiveKey != null
                ? archiveKey
                : UUID.randomUUID().toString().replace("-", "").substring(0, 16);
            scratchRoot = privateDirectory(parent, name);
        }
        if (Files.isSymbolicLink(scratchRoot.toPath())) throw new SecurityException();
        return privateDirectory(scratchRoot,child);
    }

    private final Set<File> syncedCredentialFiles = new HashSet<>();
    private static final String[][] SHARED_FILE_MAP = {
        { "quark_cookie", "quark_cookie.txt", "quark.txt" },
        { "uc_cookie", "uc_cookie.txt", "uc.txt" },
        { "baidu_cookie", "baidu_cookie.txt", "baidu.txt" },
        { "bili_cookie", "bili_cookie.txt", "bilibili_cookie.txt" },
        { "ali_access_token", "ali_access_token.txt", "ali_token.txt" }
    };

    /** Project explicitly SHARED credentials into ephemeral per-session scratch files so
     * JAR-first spiders bundling their own com.github.catvod.utils.Path can read them.
     * Never projects LINKED markers, never runs in isolated/private mode, and clears on revoke/close. */
    synchronized void syncSharedCredentialFiles(boolean enabled) {
        if (isolated) return;
        if (!enabled || currentCookieBridge() == null) {
            clearSharedCredentialFiles();
            return;
        }
        File files = scratchDir("files");
        File cache = scratchDir("cache");
        if (files == null || cache == null) return;
        File tvDir = privateDirectory(files, "TV");
        File[] dirs = new File[] { files, tvDir, cache };
        for (String[] row : SHARED_FILE_MAP) {
            String value = mapped(row[0], false, null);
            boolean shareable = value != null && !value.isEmpty() && !value.contains("lg_site=");
            for (int i = 1; i < row.length; i++) {
                for (File dir : dirs) {
                    File target = new File(dir, row[i]);
                    if (shareable) {
                        try {
                            if (Files.isSymbolicLink(target.toPath())) continue;
                            byte[] bytes = value.getBytes(java.nio.charset.StandardCharsets.UTF_8);
                            try (java.io.FileOutputStream out = new java.io.FileOutputStream(target)) {
                                out.write(bytes);
                            }
                            chmodOwnerOnly(target, false);
                            syncedCredentialFiles.add(target);
                        } catch (Throwable ignored) {}
                    } else {
                        if (target.exists() && !Files.isSymbolicLink(target.toPath())) {
                            target.setWritable(true, true);
                            target.delete();
                        }
                        syncedCredentialFiles.remove(target);
                    }
                }
            }
        }
    }

    synchronized void clearSharedCredentialFiles() {
        if (syncedCredentialFiles.isEmpty()) return;
        for (File file : syncedCredentialFiles) {
            try {
                if (file != null && file.exists() && !Files.isSymbolicLink(file.toPath())) {
                    file.setWritable(true, true);
                    file.delete();
                }
            } catch (Throwable ignored) {}
        }
        syncedCredentialFiles.clear();
    }

    synchronized void cleanupScratch() {
        clearSharedCredentialFiles();
        stores.clear();
        observers.clear();
        currentWindow = null;
        if (persistent) return;
        File dir = scratchRoot;
        scratchRoot = null;
        if (dir != null) deleteTree(dir);
    }

    private static void deleteTree(File file) {
        if (file == null) return;
        if (Files.isSymbolicLink(file.toPath())) { file.delete(); return; }
        if (!file.exists()) return;
        if (file.isDirectory()) {
            File[] children = file.listFiles();
            if (children != null) {
                for (File child : children) deleteTree(child);
            }
        }
        file.setWritable(true, true);
        file.delete();
    }

    @Override public File getCacheDir() {
        File dir = scratchDir("cache");
        return dir != null ? dir : super.getCacheDir();
    }

    @Override public File getFilesDir() {
        File dir = scratchDir("files");
        return dir != null ? dir : super.getFilesDir();
    }

    @Override public File getCodeCacheDir() {
        File dir = scratchDir("code_cache");
        return dir != null ? dir : super.getCodeCacheDir();
    }

    @Override public File getExternalCacheDir() {
        File dir = scratchDir("ext_cache");
        return dir != null ? dir : super.getExternalCacheDir();
    }

    @Override public File getNoBackupFilesDir() {
        File dir = scratchDir("no_backup");
        return dir != null ? dir : super.getNoBackupFilesDir();
    }

    @Override public File getDir(String name, int mode) {
        if (mode != MODE_PRIVATE || name == null) throw new SecurityException();
        File dir = scratchDir("app_" + name);
        return dir != null ? dir : super.getDir(name, mode);
    }

    @Override public File[] getExternalFilesDirs(String type) {
        return isolated ? super.getExternalFilesDirs(type) : new File[]{getExternalFilesDir(type)};
    }

    @Override public File[] getExternalCacheDirs() {
        return isolated ? super.getExternalCacheDirs() : new File[]{getExternalCacheDir()};
    }

    @Override public File getExternalFilesDir(String type) {
        String safe = (type == null || type.isEmpty() || type.contains("/") || type.contains("\\") || type.contains(".."))
            ? "ext_files" : "ext_files_" + type;
        File dir = scratchDir(safe);
        return dir != null ? dir : super.getExternalFilesDir(type);
    }
    @SuppressWarnings("deprecation")
    @Override public synchronized SharedPreferences getSharedPreferences(String name, int mode) {
        if (mode != MODE_PRIVATE && mode != MODE_MULTI_PROCESS) throw new SecurityException();
        if (name == null || name.length() > 256 || (!stores.containsKey(name) && stores.size() >= 128))
            throw new IllegalArgumentException();
        return stores.computeIfAbsent(name, Preferences::new);
    }
    @Override public synchronized boolean deleteSharedPreferences(String name) {
        Preferences prefs = stores.remove(name);
        if (prefs != null) prefs.edit().clear().apply();
        return true;
    }

    private final class Preferences implements SharedPreferences {
        private final String namespace;
        Preferences(String namespace) { this.namespace = namespace; }
        private String mapped(String key, boolean write, String value) {
            return DirectoryContext.this.mapped(SiteAccounts.preferenceKey(namespace,key),write,value);
        }
        private Map<String, Object> data = new HashMap<>();
        private final Set<OnSharedPreferenceChangeListener> listeners = Collections.newSetFromMap(new WeakHashMap<>());
        @Override public synchronized Map<String, ?> getAll() {
            Map<String, Object> out = new HashMap<>(data);
            if (currentCookieBridge() != null) {
                Set<String> keys = new HashSet<>(out.keySet());
                Collections.addAll(keys, "quark_cookie", "uc_cookie", "baidu_cookie", "bili_cookie", "bilibili_cookie",
                        "quark_ck", "uc_ck", "baidu_ck", "bili_ck",
                        "ali_access_token", "cookie", "access_token", "SESSDATA", "BDUSS", "__puus", "__pus");
                for (String key : keys) {
                    String value = mapped(key, false, null);
                    if (value == null) continue;
                    if (value.isEmpty()) out.remove(key); else out.put(key, value);
                }
            }
            return out;
        }
        @Override public synchronized boolean contains(String key) {
            String token = mapped(key,false,null);
            return token == null ? data.containsKey(key) : !token.isEmpty();
        }
        @Override public synchronized boolean getBoolean(String key, boolean empty) { return (Boolean) data.getOrDefault(key, empty); }
        @Override public synchronized int getInt(String key, int empty) { return (Integer) data.getOrDefault(key, empty); }
        @Override public synchronized long getLong(String key, long empty) { return (Long) data.getOrDefault(key, empty); }
        @Override public synchronized float getFloat(String key, float empty) { return (Float) data.getOrDefault(key, empty); }
        @Override public synchronized String getString(String key, String empty) {
            String token = mapped(key,false,null);
            return token == null ? (String) data.getOrDefault(key,empty) : token.isEmpty() ? empty : token;
        }
        @SuppressWarnings("unchecked")
        @Override public synchronized Set<String> getStringSet(String key, Set<String> empty) {
            return (Set<String>) data.getOrDefault(key, empty);
        }
        @Override public synchronized void registerOnSharedPreferenceChangeListener(OnSharedPreferenceChangeListener listener) { listeners.add(listener); }
        @Override public synchronized void unregisterOnSharedPreferenceChangeListener(OnSharedPreferenceChangeListener listener) { listeners.remove(listener); }
        @Override public Editor edit() { return new Changes(); }

        private static boolean fits(Map<String,Object> values) {
            if (values.size() > 256) return false;
            long chars = 0;
            for (Map.Entry<String,Object> item : values.entrySet()) {
                chars += item.getKey().length() + 16;
                Object value = item.getValue();
                if (value instanceof String text) chars += text.length();
                if (value instanceof Set<?> set) {
                    if (set.size() > 512) return false;
                    for (Object entry : set) chars += ((String) entry).length() + 8L;
                }
                if (chars > 131072) return false;
            }
            return true;
        }
        private final class Changes implements Editor {
            private final Map<String,Object> pending = new HashMap<>();
            private boolean clear;
            private synchronized Editor put(String key, Object value) {
                pending.put(Objects.requireNonNull(key),value);
                return this;
            }
            @Override public Editor putBoolean(String key, boolean value) { return put(key,value); }
            @Override public Editor putInt(String key, int value) { return put(key,value); }
            @Override public Editor putLong(String key, long value) { return put(key,value); }
            @Override public Editor putFloat(String key, float value) { return put(key,value); }
            @Override public Editor putString(String key, String value) { return put(key,value); }
            @Override public Editor putStringSet(String key, Set<String> value) {
                return put(key,value == null ? null : Collections.unmodifiableSet(new HashSet<>(value)));
            }
            @Override public Editor remove(String key) { return put(key,null); }
            @Override public synchronized Editor clear() { clear = true; return this; }
            @Override public void apply() { if (!commit()) throw new IllegalStateException("Directory settings limit"); }
            @Override public synchronized boolean commit() {
                List<OnSharedPreferenceChangeListener> callbacks;
                Set<String> changed;
                synchronized (Preferences.this) {
                    Map<String,Object> next = clear ? new HashMap<>() : new HashMap<>(data);
                    pending.forEach((key,value) -> {
                        if (value == null || value instanceof String) {
                            String token = mapped(key,true,(String)value);
                            if (token != null) { next.remove(key); return; }
                        }
                        if (value == null) next.remove(key); else next.put(key,value);
                    });
                    if (!fits(next)) return false;
                    changed = new HashSet<>(data.keySet());
                    changed.addAll(next.keySet());
                    changed.removeIf(key -> Objects.equals(data.get(key),next.get(key)));
                    DirectoryOptions.Edits changes = currentEdits();
                    if (changes != null) changes.record(namespace,clear,pending,changed);
                    data = next;
                    clear = false;
                    pending.clear();
                    callbacks = new ArrayList<>(listeners);
                }
                if (!callbacks.isEmpty() && !changed.isEmpty()) {
                    Runnable notify = () -> changed.forEach(key -> callbacks.forEach(callback ->
                            callback.onSharedPreferenceChanged(Preferences.this,key)));
                    if (Looper.myLooper() == Looper.getMainLooper()) notify.run();
                    else new Handler(Looper.getMainLooper()).post(notify);
                }
                return true;
            }
        }
    }
}
