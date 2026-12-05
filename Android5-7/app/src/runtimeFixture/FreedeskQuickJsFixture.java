package com.github.catvod.spider;

import android.os.Process;
import com.github.catvod.crawler.Spider;
import com.whl.quickjs.wrapper.JSCallFunction;
import com.whl.quickjs.wrapper.JSObject;
import com.whl.quickjs.wrapper.QuickJSContext;

/** Owned source verifies the host Java/JNI ABI without loading any third-party source code. */
public class FreedeskQuickJsFixture extends Spider {
    @Override public String homeContent(boolean filter) {
        QuickJSContext engine = QuickJSContext.create();
        try {
            engine.setMemoryLimit(16 * 1024 * 1024);
            engine.setMaxStackSize(512 * 1024);
            JSObject global = engine.getGlobalObject();
            // The context owns its cached global object and releases it during destroy().
                global.setProperty("ownedHostCall", new JSCallFunction() {
                    @Override public Object call(Object... args) { return "JNI:" + args[0]; }
                });
                Object value = engine.evaluate("ownedHostCall('中文')");
                if (!"JNI:中文".equals(value)) throw new IllegalStateException("Host callback failed");
                return "{\"class\":[{\"type_id\":\"owned\",\"type_name\":\"QuickJS宿主\"}],\"list\":[{\"vod_id\":\"owned\",\"vod_name\":\"JNI:中文\",\"vod_remarks\":\"" + Process.myPid() + "\"}]}";
        } finally { engine.destroy(); }
    }
}
