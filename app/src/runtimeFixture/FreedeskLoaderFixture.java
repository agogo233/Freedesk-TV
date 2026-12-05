package com.github.catvod.spider;

import com.github.catvod.crawler.Spider;
import dalvik.system.DexClassLoader;

/** Negative fixture: inspect only. Never initialize or execute. */
public class FreedeskLoaderFixture extends Spider {
    public ClassLoader externalCode(String path) { return new DexClassLoader(path, path, null, getClass().getClassLoader()); }
    public Process externalProcess() throws java.io.IOException { return Runtime.getRuntime().exec("must-never-run"); }
}
