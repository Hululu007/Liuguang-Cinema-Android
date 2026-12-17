package com.github.catvod.spider;

import android.content.Context;

public final class Init {
    static int count;
    public static void init(Context ctx) {
        if (++count != 1) throw new IllegalStateException();
        if (Init.class.getClassLoader().getResource("fixture/optional") != null)
            throw new UnsatisfiedLinkError("Test optional entry only");
    }
}
