package com.github.catvod.spider;

import android.content.Context;
import android.os.Process;
import com.github.catvod.crawler.Spider;
import com.github.catvod.crawler.SpiderDebug;
import com.google.gson.JsonParser;
import org.json.JSONArray;
import org.json.JSONObject;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.io.ByteArrayInputStream;
import java.io.File;
import java.nio.file.Files;

/** Owned fixture compiled independently into test assets, never the application APK. */
public class FreedeskFixture extends Spider {
    public static FreedeskFixture current;
    private String stream;
    private boolean emptyHome;
    private boolean useProxy;
    private boolean proxyScheme;
    private boolean hls;
    private boolean hangDestroy;
    private byte[] audio;
    private Context context;
    @Override public void init(Context context, String extend) {
        super.init(context, extend);
        this.context = context;
        current = this;
        stream = JsonParser.parseString(extend).getAsJsonObject().get("stream").getAsString();
        try {
            // Exercise the same public Android host API used during real CatVod initialization.
            android.net.ConnectivityManager connectivity = (android.net.ConnectivityManager) context.getSystemService(Context.CONNECTIVITY_SERVICE);
            connectivity.getActiveNetworkInfo(); // May be null offline; must not throw for a missing host permission.
            Files.write(new File(context.getFilesDir(), "runtime-network-state.json").toPath(), new JSONObject()
                .put("status", "passed").put("sourceProcessId", Process.myPid()).put("publicNetworkStateApiCalled", true)
                .put("networkStatePermissionGranted", context.checkCallingOrSelfPermission("android.permission.ACCESS_NETWORK_STATE") == android.content.pm.PackageManager.PERMISSION_GRANTED)
                .toString().getBytes(java.nio.charset.StandardCharsets.UTF_8));
            emptyHome = new JSONObject(extend).optBoolean("emptyHome");
            String expectedSiteKey = new JSONObject(extend).optString("expectedSiteKey");
            if (!expectedSiteKey.isEmpty() && !expectedSiteKey.equals(siteKey)) throw new IllegalStateException("Original site key was not passed to Spider");
            useProxy = new JSONObject(extend).optBoolean("proxy");
            proxyScheme = new JSONObject(extend).optBoolean("proxyScheme");
            hls = new JSONObject(extend).optBoolean("hls");
            hangDestroy = new JSONObject(extend).optBoolean("hangDestroy");
            if (useProxy) audio = Files.readAllBytes(new File(context.getFilesDir(), "queue-test.wav").toPath());
            if (Spider.safeDns().lookup("localhost").isEmpty() || Spider.client().callTimeoutMillis() != 30000) throw new IllegalStateException("Host ABI unavailable");
        } catch (Exception failure) { throw new IllegalStateException(failure); }
        SpiderDebug.log("private-test-secret-must-not-escape");
        SpiderDebug.log(new IllegalStateException("private-test-secret-must-not-escape"));
    }
    private String page(String name, boolean detail) {
        try {
            JSONObject row = new JSONObject().put("vod_id", "owned-id").put("vod_name", name).put("vod_remarks", String.valueOf(Process.myPid()));
            if (detail) row.put("vod_play_from", "自有测试").put("vod_play_url", "第一集$opaque-one#第二集$opaque-two");
            return new JSONObject().put("list", new JSONArray().put(row)).toString();
        } catch (Exception failure) { throw new IllegalStateException(failure); }
    }
    @Override public String homeContent(boolean filter) {
        if (emptyHome) return "";
        try { return new JSONObject().put("class", new JSONArray().put(new JSONObject().put("type_id", "7").put("type_name", "自有分类"))).toString(); }
        catch (Exception failure) { throw new IllegalStateException(failure); }
    }
    @Override public String homeVideoContent() { return page("首页补充", false); }
    @Override public String categoryContent(String tid, String pg, boolean filter, HashMap<String, String> extend) { return page("分类:" + tid + ":" + pg + (extend.containsKey("year") ? ":年份:" + extend.get("year") : ""), false); }
    @Override public String detailContent(List<String> ids) { return page("详情:" + ids.get(0), true); }
    @Override public String searchContent(String key, boolean quick, String pg) {
        if (key.equals("owned-blank-search")) return "";
        if (key.equals("owned-empty-list-search")) return "{\"list\":[]}";
        if (key.equals("owned-malformed-search")) return "<html>owned invalid response</html>";
        if (key.equals("hang")) try { Thread.sleep(60000); } catch (InterruptedException failure) { Thread.currentThread().interrupt(); }
        if (key.equals("throw")) throw new IllegalStateException("private-test-secret-must-not-escape");
        return page("搜索:" + key + ":" + pg, false);
    }
    @Override public String playerContent(String flag, String id, List<String> vipFlags) {
        try {
            if (id.equals("web-task")) return new JSONObject().put("url", "proxy://go=SuperParse&url=owned-task").toString();
            String url = useProxy ? (proxyScheme ? "proxy://" : com.github.catvod.Proxy.getUrl(true) + "?") + "id=" + id + "&siteKey=untrusted&method=untrusted" + (hls ? "&url=https%3A%2F%2Fexample.org%2Fhls%2Fmaster.m3u8" : "") : stream + "?id=" + id;
            JSONObject headers = new JSONObject().put("User-Agent", "owned-dex-fixture");
            if (useProxy) headers.put("Cookie", "owned-proxy=1").put("Authorization", "Bearer owned-proxy");
            return new JSONObject().put("parse", 0).put("url", url).put("header", headers).put("mime", hls ? "application/vnd.apple.mpegurl" : "audio/wav").toString();
        }
        catch (Exception failure) { throw new IllegalStateException(failure); }
    }
    @Override public Object[] proxyLocal(Map<String, String> params) {
        if (!params.get("siteKey").equals(siteKey) || !params.get("user-agent").equals("owned-dex-fixture")) throw new IllegalStateException("Proxy context missing");
        if (!"owned-proxy=1".equals(params.get("cookie")) || !"Bearer owned-proxy".equals(params.get("authorization"))) throw new IllegalStateException("Private proxy headers missing");
        if (hls) {
            try {
                if ("bad-hls".equals(params.get("id"))) return new Object[]{200, "application/vnd.apple.mpegurl", new ByteArrayInputStream("#EXTM3U\nhttps://other.example/secret.aac\n".getBytes("UTF-8"))};
                if ("large-hls".equals(params.get("id"))) return new Object[]{200, "application/vnd.apple.mpegurl", new ByteArrayInputStream(new byte[1048577])};
                String url = params.get("url");
                String name = url.substring(url.lastIndexOf('/') + 1);
                if (!url.startsWith("https://example.org/hls/") || name.contains("..")) throw new IllegalArgumentException("Unexpected HLS path");
                byte[] data = Files.readAllBytes(new File(context.getFilesDir(), "proxy-hls-" + name).toPath());
                String mime = name.endsWith("m3u8") ? "application/vnd.apple.mpegurl" : "application/octet-stream";
                return new Object[]{200, mime, new ByteArrayInputStream(data), java.util.Collections.singletonMap("Content-Length", String.valueOf(data.length))};
            } catch (Exception failure) { throw new IllegalStateException(failure); }
        }
        if (params.get("id").equals("bad-header")) return new Object[]{200, "audio/wav", new ByteArrayInputStream(audio), java.util.Collections.singletonMap("Content-Length", "1\r\nInjected: true")};
        String range = params.get("range");
        int start = range == null ? 0 : Integer.parseInt(range.substring(6).split("-", -1)[0]);
        HashMap<String, String> headers = new HashMap<>();
        headers.put("Accept-Ranges", "bytes");
        if (start >= audio.length) return new Object[]{416, "audio/wav", new ByteArrayInputStream(new byte[0]), java.util.Collections.singletonMap("Content-Length", "0")};
        headers.put("Content-Length", String.valueOf(audio.length - start));
        if (start > 0) headers.put("Content-Range", "bytes " + start + "-" + (audio.length - 1) + "/" + audio.length);
        return new Object[]{start > 0 ? 206 : 200, "audio/wav", new ByteArrayInputStream(audio, start, audio.length - start), headers};
    }
    @Override public void destroy() {
        while (hangDestroy) try { Thread.sleep(1000); } catch (InterruptedException ignored) { }
    }
}
