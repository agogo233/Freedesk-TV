import java.io.File
import java.net.URI
import java.util.Properties

plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.plugin.compose")
}
// Public installed-app OAuth parameters; user access/refresh tokens are never build inputs.
val youtubeClientId = providers.gradleProperty("youtubeClientId").orElse(providers.environmentVariable("FREEDESK_YOUTUBE_CLIENT_ID")).getOrElse("")
val youtubeClientSecret = providers.gradleProperty("youtubeClientSecret").orElse(providers.environmentVariable("FREEDESK_YOUTUBE_CLIENT_SECRET")).getOrElse("")
require(youtubeClientId.isBlank() || youtubeClientId.matches(Regex("[A-Za-z0-9_-]{10,200}\\.apps\\.googleusercontent\\.com"))) { "Invalid TV OAuth client ID" }
require(youtubeClientSecret.isBlank() || youtubeClientSecret.length <= 300 && youtubeClientSecret.all { it.code in 33..126 }) { "Invalid TV OAuth client parameter" }
if (providers.gradleProperty("requireYouTubeOAuth").orNull == "true") require(youtubeClientId.isNotBlank() && youtubeClientSecret.isNotBlank()) { "Distribution build requires own TV OAuth configuration" }
fun buildConfigString(value: String) = "\"" + value.replace("\\", "\\\\").replace("\"", "\\\"") + "\""
val updateFeedUrl = providers.gradleProperty("updateFeedUrl").orElse(providers.environmentVariable("FREEDESK_UPDATE_FEED_URL")).getOrElse("https://github.com/cwe88108/Freedesk-TV/releases/latest/download/update.json")
require(updateFeedUrl.isBlank() || URI(updateFeedUrl).let { it.scheme == "https" && it.host != null && it.userInfo == null && it.fragment == null }) { "Update feed must use HTTPS" }
val sourceCommit = providers.gradleProperty("sourceCommit").getOrElse("unbound")
require(sourceCommit == "unbound" || sourceCommit.matches(Regex("[0-9a-f]{40}"))) { "Invalid source commit" }
val signingStore = providers.environmentVariable("FREEDESK_SIGNING_STORE").orNull
val signingPassword = providers.environmentVariable("FREEDESK_SIGNING_STORE_PASSWORD").orNull
val signingAlias = providers.environmentVariable("FREEDESK_SIGNING_KEY_ALIAS").orNull
val signingKeyPassword = providers.environmentVariable("FREEDESK_SIGNING_KEY_PASSWORD").orNull
val distributionSigning = listOf(signingStore, signingPassword, signingAlias, signingKeyPassword).all { !it.isNullOrBlank() }
val verifyDistributionReadiness = tasks.register("verifyDistributionReadiness") {
    doLast {
        if (providers.gradleProperty("requireYouTubeOAuth").orNull != "false") {
            require(youtubeClientId.isNotBlank() && youtubeClientSecret.isNotBlank()) { "Distribution requires own TV OAuth configuration" }
        }
        require(distributionSigning && file(signingStore!!).isFile) { "Distribution requires the existing stable signing key" }
        require(updateFeedUrl.isNotBlank()) { "Distribution requires an HTTPS update feed" }
        require(sourceCommit != "unbound") { "Distribution requires a bound source commit" }
    }
}
val targetAbi = providers.gradleProperty("targetAbi").orNull
val targetAbis = targetAbi?.split(',')?.map { it.trim() }?.filter { it.isNotEmpty() }.orEmpty()
val allowedAbis = setOf("armeabi-v7a", "arm64-v8a", "x86", "x86_64")
require(targetAbis.all { it in allowedAbis }) { "Unsupported targetAbi: $targetAbi" }
android {
    namespace = "com.freedesk.tv"
    compileSdk = 37
    defaultConfig {
        applicationId = "com.freedesk.tv"
        minSdk = 26
        targetSdk = 37
        versionCode = 20101
        versionName = "2.1.1"
        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
        buildConfigField("String", "UPDATE_FEED_URL", buildConfigString(updateFeedUrl))
        buildConfigField("String", "SOURCE_COMMIT", buildConfigString(sourceCommit))
        buildConfigField("String", "YOUTUBE_OAUTH_CLIENT_ID", buildConfigString(youtubeClientId))
        buildConfigField("String", "YOUTUBE_OAUTH_CLIENT_SECRET", buildConfigString(youtubeClientSecret))
        if (targetAbis.isNotEmpty()) ndk { abiFilters += targetAbis }
    }
    signingConfigs {
        if (distributionSigning) create("distribution") {
            storeFile = file(signingStore!!); storePassword = signingPassword
            keyAlias = signingAlias; keyPassword = signingKeyPassword
        }
    }
    buildTypes {
        debug { applicationIdSuffix = ".debug" }
        release {
            isMinifyEnabled = true
            proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"), "runtime-abi-rules.pro")
            if (distributionSigning) signingConfig = signingConfigs.getByName("distribution")
        }
        // Local measurement only: preserve installed debug identity and signing key.
        // First isolate debuggability; R8 requires a separate dynamic-source ABI audit.
        create("performance") {
            initWith(getByName("release"))
            applicationIdSuffix = ".debug"
            signingConfig = signingConfigs.getByName("debug")
            isDebuggable = false
            isMinifyEnabled = false
            matchingFallbacks += listOf("release")
        }
        create("performanceOptimized") {
            initWith(getByName("performance"))
            isMinifyEnabled = true
            proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"), "runtime-abi-rules.pro")
        }
    }
    buildFeatures { compose = true; buildConfig = true }
    compileOptions {
        isCoreLibraryDesugaringEnabled = true
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    testOptions { unitTests.isReturnDefaultValues = true }
    sourceSets.getByName("androidTest").assets.srcDir(layout.buildDirectory.dir("generated/runtimeAssets").get().asFile)
    sourceSets.getByName("performanceOptimized").manifest.srcFile("src/performance/AndroidManifest.xml")
    // 默认启用已采集的 Baseline Profile 以确保电视盒子安装即 AOT 编译至 speed-profile。
    if (providers.gradleProperty("includeCollectedProfile").orNull != "false") {
        listOf("release", "performance", "performanceOptimized").forEach { variant ->
            sourceSets.getByName(variant).baselineProfiles.srcDir("src/performance/generated/baselineProfiles")
        }
    }
}
dependencies {
    implementation("com.google.zxing:core:3.5.3")
    coreLibraryDesugaring("com.android.tools:desugar_jdk_libs:2.1.5")
    implementation("org.jsoup:jsoup:1.23.2")
    implementation(platform("androidx.compose:compose-bom:2026.08.00"))
    implementation("androidx.activity:activity-compose:1.9.3")
    implementation("androidx.compose.foundation:foundation")
    implementation("androidx.compose.ui:ui-tooling-preview")
    implementation("androidx.tv:tv-material:1.1.0")
    implementation("androidx.lifecycle:lifecycle-viewmodel-ktx:2.8.7")
    implementation("androidx.media3:media3-exoplayer:1.11.1")
    implementation("androidx.media3:media3-decoder:1.11.1")
    implementation("androidx.media3:media3-datasource-okhttp:1.11.1")
    implementation("androidx.media3:media3-exoplayer-hls:1.11.1")
    implementation("androidx.media3:media3-exoplayer-dash:1.11.1")
    implementation("androidx.media3:media3-exoplayer-rtsp:1.11.1")
    implementation("androidx.media3:media3-datasource-rtmp:1.11.1")
    implementation("androidx.media3:media3-session:1.11.1")
    implementation("androidx.media3:media3-ui:1.11.1")
    // 统一 FFmpeg 音视频软解扩展（内置 libdav1d AV1 视频软解兜底 + Dolby E-AC3/AC-3/TrueHD 与 DTS 全制式音频软解）。
    implementation("io.github.anilbeesetti:nextlib-media3ext:1.11.1-0.19.0") {
        isTransitive = false
    }
    implementation("androidx.documentfile:documentfile:1.0.1")
    implementation("androidx.profileinstaller:profileinstaller:1.4.1")
    implementation("io.coil-kt:coil-compose:2.7.0")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.9.0")
    implementation("com.hierynomus:smbj:0.15.0")
    // CatVod packages link these public JVM APIs; org.json cannot replace their ABI.
    implementation("com.squareup.okhttp3:okhttp:4.12.0")
    implementation("com.google.code.gson:gson:2.14.0")
    // Locked JS runtime for the JS source archive (drpy profile v1); host provides the engine,
    // unreviewed packages must never ship their own.
    implementation("io.github.dokar3:quickjs-kt-android:1.0.15")
    // CatVod Java/JNI ABI; this is separate from the host's drpy script engine.
    implementation("wang.harlon.quickjs:wrapper-android:3.2.3")
    // TV player AST preprocessing is incompatible with the existing QuickJS runtime on ARM32.
    implementation("com.eclipsesource.j2v8:j2v8:6.2.1@aar")
    testImplementation("junit:junit:4.13.2")
    testImplementation("org.json:json:20240303")
    androidTestImplementation("androidx.test:runner:1.6.2")
    androidTestImplementation("androidx.test.ext:junit:1.2.1")
    androidTestImplementation(platform("androidx.compose:compose-bom:2026.08.00"))
    androidTestImplementation("androidx.compose.ui:ui-test-junit4")
    androidTestImplementation("androidx.media3:media3-ui-compose:1.11.1")
}

tasks.matching { it.name in setOf("assembleRelease", "bundleRelease", "packageRelease") }.configureEach { dependsOn(verifyDistributionReadiness) }

// 本机环境会拦截 Gradle javac-worker 回环套接字，改用命令行直接调用 javac 避免 Worker Daemon 超时。
tasks.withType<org.gradle.api.tasks.compile.JavaCompile>().configureEach {
    val javacExe = File(System.getProperty("java.home"), "bin/javac" + if (System.getProperty("os.name").startsWith("Windows", true)) ".exe" else "")
    if (javacExe.isFile) {
        options.isFork = true
        options.forkOptions.executable = javacExe.path
    }
}

// The development host blocks Gradle's test-worker loopback socket. JUnitCore
// runs the same test class directly, without the worker communication channel.
tasks.register<JavaExec>("checkCatalog") {
    dependsOn("compileDebugUnitTestKotlin")
    mainClass.set("org.junit.runner.JUnitCore")
    args("com.freedesk.tv.youtube.SnapshotWriteQueueTest", "com.freedesk.tv.CatalogBatchTest", "com.freedesk.tv.CatalogOptimizationTest", "com.freedesk.tv.youtube.YouTubeAuthorizationRoutingTest", "com.freedesk.tv.CatalogTest", "com.freedesk.tv.PlaybackYouTubeTest", "com.freedesk.tv.youtube.YouTubePageCacheTest", "com.freedesk.tv.youtube.YouTubeHdmiHdrTest",
        "com.freedesk.tv.YouTubeRecommendationsTest", "com.freedesk.tv.YouTubePlayerRecommendationsTest", "com.freedesk.tv.youtube.YouTubeCatalogRoutingTest",
        "com.freedesk.tv.youtube.YouTubeMusicLockupTest", "com.freedesk.tv.SourceConfigurationTest", "com.freedesk.tv.RepositorySelectionTest", "com.freedesk.tv.DisplayAndSourceManagementTest", "com.freedesk.tv.TvUiPolicyTest", "com.freedesk.tv.UpdateManifestTest", "com.freedesk.tv.youtube.YouTubeAccountProfilesTest", "com.freedesk.tv.SourceCompatibilityTest", "com.freedesk.tv.youtube.YouTubeOAuthProtocolTest", "com.freedesk.tv.OptimizationFixesTest", "com.freedesk.tv.Newwex4kP0RegressionTest", "com.freedesk.tv.BlurayTsAudioTest", "com.freedesk.tv.Batch1EnhancementTest", "com.freedesk.tv.Batch2EnhancementTest", "com.freedesk.tv.Batch3EnhancementTest", "com.freedesk.tv.DolbyVisionP7Test")
    classpath = files(
        layout.buildDirectory.dir("intermediates/built_in_kotlinc/debug/compileDebugKotlin/classes"),
        layout.buildDirectory.dir("intermediates/built_in_kotlinc/debugUnitTest/compileDebugUnitTestKotlin/classes"),
        "src/test/resources"
    ) + configurations.getByName("debugUnitTestRuntimeClasspath").filter { it.extension == "jar" }
}

// External source availability must not decide whether the deterministic app build passes.
tasks.register<JavaExec>("checkSourceConfigurations") {
    dependsOn("compileDebugUnitTestKotlin")
    mainClass.set("org.junit.runner.JUnitCore")
    args("com.freedesk.tv.SourceConfigurationTest")
    classpath = tasks.named<JavaExec>("checkCatalog").get().classpath
}

// Direct SDK tools avoid this host's Gradle javac-worker loopback failure.
// Java fixtures verify real static JVM calls and do not include test-runner DEX.
val resolvedAndroidSdkDir: File = run {
    val localProps = Properties()
    val localPropsFile = rootProject.file("local.properties")
    if (localPropsFile.isFile) localPropsFile.inputStream().use { localProps.load(it) }
    listOfNotNull(
        localProps.getProperty("sdk.dir")?.takeIf { it.isNotBlank() }?.let { File(it) },
        System.getenv("ANDROID_HOME")?.takeIf { it.isNotBlank() }?.let { File(it) },
        System.getenv("ANDROID_SDK_ROOT")?.takeIf { it.isNotBlank() }?.let { File(it) },
        rootProject.file(".tools/android-sdk")
    ).firstOrNull { it.isDirectory } ?: rootProject.file(".tools/android-sdk")
}
val fixtureClasses = layout.buildDirectory.dir("runtimeFixtureClasses")
val sdkJar = listOf("platforms/android-37.0/android.jar", "platforms/android-37/android.jar")
    .map { File(resolvedAndroidSdkDir, it) }
    .firstOrNull { it.isFile }
    ?: File(resolvedAndroidSdkDir, "platforms/android-37.0/android.jar")
val d8Jar = File(resolvedAndroidSdkDir, "build-tools/36.0.0/lib/d8.jar").takeIf { it.isFile }
    ?: File(resolvedAndroidSdkDir, "build-tools").listFiles()
        ?.sortedByDescending { it.name }
        ?.map { File(it, "lib/d8.jar") }
        ?.firstOrNull { it.isFile }
    ?: File(resolvedAndroidSdkDir, "build-tools/36.0.0/lib/d8.jar")
val hostClasses = layout.buildDirectory.dir("intermediates/built_in_kotlinc/debug/compileDebugKotlin/classes")
val compileRuntimeFixtures = tasks.register<Exec>("compileRuntimeFixtures") {
    dependsOn("compileDebugKotlin")
    inputs.files(fileTree("src/runtimeFixture") { include("*.java") })
    inputs.dir(hostClasses)
    outputs.dir(fixtureClasses)
    doFirst {
        fixtureClasses.get().asFile.mkdirs()
        commandLine(listOf(File(System.getProperty("java.home"), "bin/javac" + if (System.getProperty("os.name").startsWith("Windows", true)) ".exe" else "").path,
            "-encoding", "UTF-8", "-source", "8", "-target", "8", "-d", fixtureClasses.get().asFile.path,
            "-classpath", (files(sdkJar, hostClasses) + configurations.getByName("debugRuntimeClasspath").filter { it.extension == "jar" }).asPath) +
            fileTree("src/runtimeFixture") { include("*.java") }.files.map { it.path })
    }
}
listOf(Triple("FreedeskFixture", "owned-runtime.jar", listOf("FreedeskFixture")),
    Triple("FreedeskHtmlFixture", "owned-html-runtime.jar", listOf("FreedeskHtmlFixture")),
    Triple("FreedeskHostApiFixture", "owned-host-api-runtime.jar", listOf("FreedeskHostApiFixture")),
    Triple("FreedeskBoundaryFixture", "owned-boundary-runtime.jar", listOf("FreedeskBoundaryFixture", "FreedeskBoundaryFixture\$Denied")),
    Triple("FreedeskFlagsFixture", "owned-flags-runtime.jar", listOf("FreedeskFlagsFixture")),
    Triple("FreedeskSniffFixture", "owned-sniff-runtime.jar", listOf("FreedeskSniffFixture")),
    Triple("FreedeskNativeFixture", "owned-native-dex.jar", listOf("FreedeskNativeFixture")),
    Triple("FreedeskQuickJsFixture", "owned-quickjs-runtime.jar", listOf("FreedeskQuickJsFixture", "FreedeskQuickJsFixture$1")),
    Triple("FreedeskOptionalInitFixture", "owned-optional-init-runtime.jar", listOf("FreedeskFixture", "Init")),
    Triple("FreedeskLoaderFixture", "unreviewed-runtime.jar", listOf("FreedeskLoaderFixture")),
    Triple("FreedeskStaticFixture", "owned-static-runtime.jar", listOf("FreedeskFixture", "Proxy"))).forEach { (entry, archive, entries) ->
    val dexFixture = tasks.register<JavaExec>("dex$entry") {
        dependsOn(compileRuntimeFixtures)
        mainClass.set("com.android.tools.r8.D8")
        classpath = files(d8Jar)
        val classFiles = entries.map { name -> fixtureClasses.map { it.file("com/github/catvod/spider/$name.class") } }
        val output = layout.buildDirectory.file("generated/runtimeAssets/$archive")
        inputs.files(classFiles); outputs.file(output)
        doFirst {
            output.get().asFile.parentFile.mkdirs()
            args("--min-api", "26", "--lib", sdkJar.path, "--classpath", hostClasses.get().asFile.path,
                "--output", output.get().asFile.path)
            args(classFiles.map { it.get().asFile.path })
        }
    }
    tasks.matching { it.name == "mergeDebugAndroidTestAssets" }.configureEach { dependsOn(dexFixture) }
}

// Test-only native fixture, built from owned C source with the locally installed NDK.
val nativeFixtureDirectory = layout.buildDirectory.dir("runtimeNativeFixtures")
val nativeFixtureNdk = providers.environmentVariable("ANDROID_NDK_HOME").orElse(
    File(resolvedAndroidSdkDir, "ndk/28.2.13676358").path)
val nativeFixtureTargets = mapOf("arm64-v8a" to "aarch64-linux-android26", "armeabi-v7a" to "armv7a-linux-androideabi26",
    "x86_64" to "x86_64-linux-android26", "x86" to "i686-linux-android26")
val nativeFixtureTasks = nativeFixtureTargets.map { (abi, target) ->
    tasks.register<Exec>("compileOwnedNative${abi.replace('-', '_')}") {
        inputs.file("src/nativeFixture/owned.c")
        inputs.property("ndkPath", nativeFixtureNdk)
        inputs.property("androidTarget", target)
        val output = nativeFixtureDirectory.map { it.file("$abi/libfreedesk_owned_native.so") }
        outputs.file(output)
        doFirst {
            output.get().asFile.parentFile.mkdirs()
            val windowsHost = System.getProperty("os.name").startsWith("Windows", true)
            val toolchain = File(nativeFixtureNdk.get(), "toolchains/llvm/prebuilt/" + if (windowsHost) "windows-x86_64" else "linux-x86_64")
            commandLine(File(toolchain, "bin/clang" + if (windowsHost) ".exe" else "").path, "--target=$target", "--sysroot=${File(toolchain, "sysroot").path}",
                "-shared", "-fPIC", "-Wl,-z,max-page-size=16384", "-Wl,-z,common-page-size=16384",
                "-Wl,-soname,libfreedesk_owned_native.so", "-o", output.get().asFile.path, file("src/nativeFixture/owned.c").path)
        }
    }
}
val ownedNativeArchive = tasks.register<Zip>("packageOwnedNativeRuntime") {
    dependsOn("dexFreedeskNativeFixture", nativeFixtureTasks)
    destinationDirectory.set(layout.buildDirectory.dir("generated/runtimeAssets"))
    archiveFileName.set("owned-native-runtime.jar")
    from(provider { zipTree(layout.buildDirectory.file("generated/runtimeAssets/owned-native-dex.jar").get().asFile) })
    nativeFixtureTargets.keys.forEach { abi -> from(nativeFixtureDirectory.map { it.dir(abi) }) { into("lib/$abi") } }
}
tasks.matching { it.name == "mergeDebugAndroidTestAssets" }.configureEach { dependsOn(ownedNativeArchive) }



