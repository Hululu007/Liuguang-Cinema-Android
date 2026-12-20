package com.github.catvod.spider;

import com.github.catvod.crawler.Spider;

public final class NativeExample extends Spider {
    private static void checkLibrary() {
        ClassLoader loader = NativeExample.class.getClassLoader();
        String found = ((dalvik.system.BaseDexClassLoader)loader).findLibrary("directory_sample");
        String flags = " path=" + (loader.toString().contains("!/lib")) + " available=" + (found != null);
        try { System.loadLibrary("directory_sample"); }
        catch (UnsatisfiedLinkError problem) {
            String msg = String.valueOf(problem.getMessage()).toLowerCase();
            for (String part:new String[]{"couldn't find","library","wrong elf","unexpected","cannot locate","not accessible","namespace","no such file","dlopen","denied","not found","failed to map","permission","jni_onload","not permitted","bad elf","already loaded","bad zip","load segment","alignment","invalid","classloader-namespace"})
                if (msg.contains(part)) flags += " "+part;
            android.util.Log.d("SampleDirectory",flags);throw problem;
        }
    }
    @Override public String homeContent(boolean filters) {
        if (!Init.nativeOwner) throw new IllegalStateException("Wrapper unavailable during bootstrap");
        checkLibrary();
        return "{\"list\":[{\"vod_id\":\"native-test\",\"vod_name\":\"本地库\"}]}";
    }
}
