package com.github.catvod.spider;

import com.github.catvod.crawler.Spider;

/** Loading the class without ownership must cause no initializer side effect. */
public final class DirectoryEntryProbe {
    private DirectoryEntryProbe() {}
    public static int loaded;
    public static final class 目录_2 extends Spider {
        static { loaded++; }
    }
    public static final class Other {
        static { loaded++; }
    }
}
