pluginManagement { repositories { google(); mavenCentral(); gradlePluginPortal() } }
dependencyResolutionManagement {
    repositoriesMode.set(RepositoriesMode.FAIL_ON_PROJECT_REPOS)
    repositories { google(); mavenCentral() }
}
rootProject.name = "Freedesk-TV"
include(":app")
include(":compat-lab")
// Optional independent ABI probe; never packaged in the application.
if (providers.gradleProperty("includeRuntimeProbe").orNull == "true") include(":runtime-probe")
// Standalone performance tooling, excluded from normal app builds and packaging.
if (providers.gradleProperty("includeProfileProbe").orNull == "true") include(":profile-probe")
if (providers.gradleProperty("includeStartupBenchmark").orNull == "true") include(":startup-benchmark")
