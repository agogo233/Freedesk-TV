package com.github.catvod.spider;

/** Owned fixture. The excluded helper has no native/process/network behavior. */
public class FreedeskBoundaryFixture extends com.github.catvod.crawler.Spider {
    @Override public String homeContent(boolean filter) {
        return "{\"list\":[{\"vod_id\":\"owned\",\"vod_name\":\"owned:" + allowed() + "\",\"vod_remarks\":\""
            + android.os.Process.myPid() + ":" + System.getProperty("freedesk.boundary.marker", "not-loaded") + "\"}]}";
    }
    @Override public String searchContent(String key, boolean quick) {
        try { if ("direct".equals(key)) direct(); else reflected(); }
        catch (Exception failure) { throw new IllegalStateException(failure); }
        return "{\"list\":[]}";
    }
    public static int allowed() { return 7; }
    public static int direct() { return Denied.value(); }
    public static int reflected() throws Exception {
        return (Integer) Class.forName("com.github.catvod.spider.FreedeskBoundaryFixture$Denied", true,
            FreedeskBoundaryFixture.class.getClassLoader()).getMethod("value").invoke(null);
    }
    public static class Denied {
        static { System.setProperty("freedesk.boundary.marker", "loaded"); }
        public static int value() { return 42; }
    }
}
