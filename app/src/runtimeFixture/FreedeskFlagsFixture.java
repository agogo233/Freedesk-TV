package com.github.catvod.spider;

import com.github.catvod.crawler.Spider;
import org.json.JSONArray;
import org.json.JSONObject;
import java.util.List;

/** Owned ABI fixture; returns metadata without opening any media URL. */
public final class FreedeskFlagsFixture extends Spider {
    @Override public String playerContent(String flag, String id, List<String> vipFlags) {
        try {
            return new JSONObject().put("parse", 0).put("jx", 0).put("url", "https://example.org/owned.mp4")
                .put("flagsSeen", new JSONArray(vipFlags)).toString();
        } catch (Exception failure) { throw new IllegalStateException(failure); }
    }
}
