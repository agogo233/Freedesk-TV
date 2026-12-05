package com.github.catvod.spider;

/** Owned native fixture; never included in the application APK. */
public final class FreedeskNativeFixture extends com.github.catvod.crawler.Spider {
    static { System.loadLibrary("freedesk_owned_native"); }
    public static native int nativeValue();
    @Override public String homeContent(boolean filter) {
        return "{\"class\":[],\"list\":[{\"vod_id\":\"native\",\"vod_name\":\"原创JNI结果" + nativeValue() + "\"}]}";
    }
    @Override public String searchContent(String key, boolean quick) { return homeContent(false); }
}
