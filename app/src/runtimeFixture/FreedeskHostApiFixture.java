package com.github.catvod.spider;

import android.content.Context;
import com.github.catvod.crawler.Spider;
import com.github.catvod.crawler.SpiderApi;
import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import org.json.JSONObject;
import java.util.List;

/** Owned Java binary: exercises the same initApi invocation descriptors as user packages. */
public final class FreedeskHostApiFixture extends Spider {
    private SpiderApi api;
    private String base;
    @Override public void initApi(SpiderApi value) { api = value; }
    @Override public void init(Context context, String extend) {
        if (api == null) throw new IllegalStateException("initApi must precede init");
        if (!api.getAddress(false).equals("http://127.0.0.1:" + api.getPort() + "/")) throw new IllegalStateException("Local proxy ABI mismatch");
        base = extend;
    }
    @Override public String searchContent(String keyword, boolean quick, String page) {
        try {
            JsonArray requests = new JsonArray();
            JsonObject first = new JsonObject(); first.addProperty("url", base + "/json"); requests.add(first);
            JsonObject second = new JsonObject(); second.addProperty("url", base + "/post"); second.addProperty("method", "POST");
            JsonObject data = new JsonObject(); data.addProperty("keyword", keyword); second.add("data", data);
            JsonObject headers = new JsonObject(); headers.addProperty("Content-Type", "application/json"); second.add("headers", headers); requests.add(second);
            return new JSONObject().put("responses", new org.json.JSONArray(api.multiReq(requests))).put("sourceProcess", android.os.Process.myPid())
                .put("initApiBeforeInit", true).put("proxyPort", api.getPort()).toString();
        } catch (Exception failure) { throw new IllegalStateException(failure); }
    }
    @Override public String playerContent(String flag, String id, List<String> vipFlags) {
        try { return new JSONObject().put("url", api.webParse(base + "/page", flag)).put("parse", 0).toString(); }
        catch (Exception failure) { throw new IllegalStateException(failure); }
    }
}
