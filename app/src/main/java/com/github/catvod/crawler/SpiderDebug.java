package com.github.catvod.crawler;

import android.util.Log;
import cn.liuguang.cinema.BuildConfig;

/** Binary-compatible diagnostic sink. Never log plug-in text, addresses or session data. */
public final class SpiderDebug {
    private SpiderDebug() {}
    public static void log(String message) {
        if (BuildConfig.DEBUG && message != null) Log.v("CinemaDirectory", "Component log message");
    }
    public static void log(Throwable error) {
        if (BuildConfig.DEBUG && error != null) Log.d("CinemaDirectory", "Component reported an error");
    }
    public static void log(Object message) {
        if (message instanceof Throwable) log((Throwable)message);
        else if (message instanceof String) log((String)message);
    }
}
