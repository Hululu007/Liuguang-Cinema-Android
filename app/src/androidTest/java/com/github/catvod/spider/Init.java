package com.github.catvod.spider;

import android.content.Context;

public final class Init {
    static int count;
    static boolean nativeOwner;
    private static boolean canLoadWrapper(Context ctx) {
        try {
            ClassLoader child = new ClassLoader(ctx.getApplicationContext().getClassLoader()) {};
            Class<?> wrapper = Class.forName(NativeExample.class.getName(), false, child);
            return wrapper == NativeExample.class && wrapper.getClassLoader() == Init.class.getClassLoader();
        } catch (ClassNotFoundException | LinkageError e) {
            return false;
        }
    }
    public static void init(Context ctx) {
        if (++count != 1) throw new IllegalStateException();
        nativeOwner = canLoadWrapper(ctx);
        if (Init.class.getClassLoader().getResource("fixture/optional") != null)
            throw new UnsatisfiedLinkError("Test optional entry only");
        if (Init.class.getClassLoader().getResource("fixture/transport") != null)
            ClientProbe.bootstrap();
    }
}
