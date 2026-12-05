package com.github.catvod.spider;

import java.util.Map;

/** Owned static package-proxy fixture. */
public class Proxy {
    public static Object[] proxy(Map<String, String> params) { return FreedeskFixture.current.proxyLocal(params); }
}
