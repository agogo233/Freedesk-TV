$ErrorActionPreference = 'Stop'
if (-not $env:JAVA_HOME) { Write-Warning 'JAVA_HOME is not set; Gradle will use the default java on PATH (JDK 17 recommended).' }
$env:JAVA_OPTS = '-Xmx3g -Dfile.encoding=UTF-8 -Duser.country=CN -Duser.language=zh -Duser.variant'
Push-Location (Join-Path $PSScriptRoot '..')
try {
    & .\gradlew.bat --no-daemon '-Dorg.gradle.internal.instrumentation.agent=false' :app:checkCatalog :compat-lab:checkLab :compat-lab:assembleDebug :compat-lab:assembleDebugAndroidTest
    if ($LASTEXITCODE -ne 0) { throw "Compatibility lab build failed: $LASTEXITCODE" }
} finally { Pop-Location }
