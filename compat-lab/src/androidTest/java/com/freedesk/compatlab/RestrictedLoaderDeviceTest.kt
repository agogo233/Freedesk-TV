package com.freedesk.compatlab

import androidx.test.platform.app.InstrumentationRegistry
import com.freedesk.tv.RestrictedSourceClassLoader
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import java.io.File

class RestrictedLoaderDeviceTest {
    @Test fun excludedClassFailsDuringDirectResolutionAndReflectionBeforeItsInitializerRuns() {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val context = instrumentation.targetContext
        val file = File.createTempFile("owned-boundary-", ".jar", context.codeCacheDir)
        val name = "com.github.catvod.spider.FreedeskBoundaryFixture"
        val excluded = "$name\$Denied"
        System.clearProperty("freedesk.boundary.marker")
        try {
            file.outputStream().use { output -> check(file.setReadOnly()); instrumentation.context.assets.open("owned-boundary-runtime.jar").use { it.copyTo(output) } }
            val loader = RestrictedSourceClassLoader(file.absolutePath, context.codeCacheDir.absolutePath, context.classLoader, setOf(excluded))
            val fixture = loader.loadClass(name)
            assertEquals(7, fixture.getMethod("allowed").invoke(null))
            assertTrue(runCatching { loader.loadClass(excluded) }.exceptionOrNull() is ClassNotFoundException)
            for (method in listOf("direct", "reflected")) {
                val failure = runCatching { fixture.getMethod(method).invoke(null) }.exceptionOrNull()
                assertNotNull("Excluded $method unexpectedly ran", failure)
                assertTrue(generateSequence(failure) { it.cause }.any { it is ClassNotFoundException || it is NoClassDefFoundError })
                assertNull(System.getProperty("freedesk.boundary.marker"))
            }
            File(context.filesDir, "restricted-loader.json").writeText(JSONObject().put("status", "passed").put("ownedFixtureOnly", true)
                .put("directAndReflectiveResolutionDenied", true).put("excludedInitializerRan", false).put("allowedClassRan", true).toString(2))
        } finally { file.delete(); System.clearProperty("freedesk.boundary.marker") }
    }
}
