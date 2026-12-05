plugins { id("com.android.application") }

android {
    namespace = "com.freedesk.compatlab"
    compileSdk = 37
    defaultConfig {
        applicationId = "com.freedesk.compatlab"
        minSdk = 26
        targetSdk = 37
        versionCode = 8
        versionName = "0.1.7-research"
        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
    }
    compileOptions {
        isCoreLibraryDesugaringEnabled = true
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    sourceSets.getByName("main").kotlin.srcDir(layout.buildDirectory.dir("generated/hostAbi").get().asFile)
    sourceSets.getByName("androidTest").assets.srcDir(rootProject.project(":app").layout.buildDirectory.dir("generated/runtimeAssets").get().asFile)
    sourceSets.getByName("androidTest").kotlin.srcDir(layout.buildDirectory.dir("generated/hostTestFixtures").get().asFile)
    sourceSets.getByName("androidTest").assets.srcDir(layout.buildDirectory.dir("generated/hostResearchAssets").get().asFile)
}

// Reuse public host ABI and ELF inspection; no main-app database, NAS, login or playback code.
val copyHostAbi = tasks.register<Sync>("copyHostAbi") {
    from(rootProject.file("app/src/main/java")) {
        include("com/github/catvod/crawler/Spider.kt",
            "com/github/catvod/crawler/SpiderApi.kt", "com/github/catvod/crawler/CatVodRequests.kt", "com/github/catvod/crawler/CatVodHttp.kt",
            "com/github/catvod/Proxy.kt", "com/freedesk/tv/NativeElf.kt", "com/freedesk/tv/RestrictedSourceClassLoader.kt")
    }
    into(layout.buildDirectory.dir("generated/hostAbi"))
}
tasks.named("preBuild").configure { dependsOn(copyHostAbi) }
val copyHostTestFixtures = tasks.register<Copy>("copyHostTestFixtures") {
    from(rootProject.file("app/src/androidTest/java")) { include("com/freedesk/tv/OwnedMediaHttpServer.kt") }
    into(layout.buildDirectory.dir("generated/hostTestFixtures"))
}
tasks.matching { it.name == "compileDebugAndroidTestKotlin" }.configureEach { dependsOn(copyHostTestFixtures) }
val copyProtectedRootFixture = tasks.register<Copy>("copyProtectedRootFixture") {
    from(rootProject.file("verification/fixtures/source-newwex-root-612.jar"))
    into(layout.buildDirectory.dir("generated/hostResearchAssets"))
}
tasks.matching { it.name == "mergeDebugAndroidTestAssets" }.configureEach {
    dependsOn(":app:dexFreedeskBoundaryFixture", ":app:dexFreedeskHostApiFixture", copyProtectedRootFixture)
}

dependencies {
    coreLibraryDesugaring("com.android.tools:desugar_jdk_libs:2.1.5")
    // Match the primary host's resolved standard/HTTP libraries; keep diagnostic differences explicit.
    implementation("org.jetbrains.kotlin:kotlin-stdlib:2.4.10")
    implementation("com.squareup.okio:okio-jvm:3.9.0")
    implementation("com.squareup.okhttp3:okhttp:4.12.0")
    implementation("com.google.code.gson:gson:2.14.0")
    implementation("org.jsoup:jsoup:1.23.2")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-core:1.9.0")
    implementation("wang.harlon.quickjs:wrapper-android:3.2.3")
    testImplementation("junit:junit:4.13.2")
    testImplementation("org.json:json:20240303")
    androidTestImplementation("androidx.test:runner:1.6.2")
    androidTestImplementation("androidx.test.ext:junit:1.2.1")
    // Keep runner transitive libraries on versions already verified by the primary app.
    androidTestImplementation("androidx.annotation:annotation-jvm:1.9.1")
    androidTestImplementation("androidx.lifecycle:lifecycle-common:2.9.4")
    androidTestImplementation("org.jetbrains.kotlinx:kotlinx-coroutines-core:1.9.0")
}
// Reuse the project's direct JUnit runner; Gradle's forked test worker cannot connect on this host.
tasks.register<JavaExec>("checkLab") {
    dependsOn("compileDebugUnitTestKotlin")
    mainClass.set("org.junit.runner.JUnitCore")
    args("com.freedesk.compatlab.LabRuntimeGuardTest", "com.freedesk.compatlab.FixedSearchProbeScopeTest", "com.freedesk.compatlab.FixedRequestShapeTest")
    systemProperty("freedesk.auditFixture", rootProject.file("verification/fixtures/lubin-runtime-331.bin").path)
    systemProperty("freedesk.feimaoFixture", rootProject.file("verification/fixtures/runtime-feimao-408.bin").path)
    systemProperty("freedesk.currentFeimaoFixture", rootProject.file("verification/fixtures/feimao-current-root-546.jar").path)
    classpath = files(
        layout.buildDirectory.dir("intermediates/built_in_kotlinc/debug/compileDebugKotlin/classes"),
        layout.buildDirectory.dir("intermediates/built_in_kotlinc/debugUnitTest/compileDebugUnitTestKotlin/classes")
    ) + configurations.getByName("debugUnitTestRuntimeClasspath").filter { it.extension == "jar" }
}
