package com.github.catvod.spider;

import android.content.Context;
import com.github.catvod.crawler.Spider;
import org.json.JSONObject;
import java.util.List;

/** Owned test code only: demonstrates the CatVod manual media-check contract. */
public class FreedeskSniffFixture extends Spider {
    private String page;
    private String prefix;
    private int parse;
    private int jx;
    @Override public void init(Context context, String extend) {
        try { JSONObject config = new JSONObject(extend); page = config.getString("page"); prefix = config.optString("playUrl", ""); parse = config.optInt("parse", 1); jx = config.optInt("jx", 0); }
        catch (Exception failure) { throw new IllegalStateException(failure); }
    }
    @Override public boolean manualVideoCheck() { return true; }
    @Override public boolean isVideoFormat(String url) {
        if (!Thread.currentThread().getName().equals("source-calls"))
            throw new IllegalStateException("Source classifier left its worker");
        return url.contains("/stream?id=owned");
    }
    @Override public String playerContent(String flag, String id, List<String> vipFlags) {
        try { return new JSONObject().put("parse", parse).put("jx", jx).put("playUrl", prefix).put("url", page).toString(); }
        catch (Exception failure) { throw new IllegalStateException(failure); }
    }
}
