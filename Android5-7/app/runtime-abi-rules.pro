# External source DEX files are not R8 inputs. Their host ABI must survive even
# when the main app has no static call to a particular field or overload.
# Keep this audit outside AGP's merged mapping output directory.
-printusage build/reports/r8/performanceOptimized-usage.txt
-keep,includedescriptorclasses class com.github.catvod.** { *; }

# Approved CatVod packages link these library APIs directly. Preserve the public
# and protected contracts, not the application's complete business/UI package.
-keep,includedescriptorclasses public class okhttp3.** {
    public *;
    protected *;
}
-keep,includedescriptorclasses public class okio.** {
    public *;
    protected *;
}
-keep,includedescriptorclasses public class com.google.gson.** {
    public *;
    protected *;
}

# Source DEX files parse HTML using the host jsoup API. They are not visible to
# R8, so inlining/renaming only the calls made by the app breaks binary linking.
-keep,includedescriptorclasses public class org.jsoup.** {
    public *;
    protected *;
}

# Locked J2V8 6.2.1 AAR has no consumer rules. JNI uses runtime names and callbacks
# that are not all visible to the Java call graph. Scope retention to this engine.
-keep class com.eclipsesource.v8.** { *; }

# Media3 DefaultRenderersFactory discovers and instantiates FfmpegAudioRenderer via reflection
# when EXTENSION_RENDERER_MODE_ON is enabled; keep the FFmpeg decoder package and JNI hooks intact.
-keep class androidx.media3.decoder.ffmpeg.** { *; }
# NextLib Media3 FFmpeg/libdav1d extension uses JNI bindings; preserve classes and native hooks under R8.
-keep class io.github.anilbeesetti.nextlib.media3ext.** { *; }

# MIT libdovi_rpu JNI bridge for real-time Dolby Vision Profile 7 -> 8.1 conversion and L1 extraction.
-keep class com.freedesk.tv.DoviRpuNative { *; }

# The two QuickJS artifacts provide their own consumer rules; retain those.
# WebView invokes annotated members from script, outside the Java call graph.
-keepclassmembers class * {
    @android.webkit.JavascriptInterface <methods>;
}

# SMBJ's event bus discovers subscribers and invocation constructors reflectively.
-keep class net.engio.mbassy.** { *; }
-keepclassmembers,includedescriptorclasses class com.hierynomus.smbj.** {
    @net.engio.mbassy.listener.Handler <methods>;
}
-keepattributes RuntimeVisibleAnnotations,AnnotationDefault

# SMBJ 0.15.0 explicitly skips SpnegoAuthenticator on Android (SmbConfig).
# MBassador 1.3.2 EL is optional; all three SMBJ subscribers use an empty condition.
# These exact absent desktop interfaces are not supported features of this app.
# Re-audit on SMBJ/MBassador upgrades; never replace with a global -ignorewarnings.
-dontwarn org.ietf.jgss.GSSContext
-dontwarn org.ietf.jgss.GSSCredential
-dontwarn org.ietf.jgss.GSSException
-dontwarn org.ietf.jgss.GSSManager
-dontwarn org.ietf.jgss.GSSName
-dontwarn org.ietf.jgss.Oid
-dontwarn javax.el.BeanELResolver
-dontwarn javax.el.ELContext
-dontwarn javax.el.ELResolver
-dontwarn javax.el.ExpressionFactory
-dontwarn javax.el.FunctionMapper
-dontwarn javax.el.ValueExpression
-dontwarn javax.el.VariableMapper
