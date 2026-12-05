param(
    [switch]$Release,
    [switch]$Optimized,
    [ValidateSet('', 'armeabi-v7a', 'arm64-v8a', 'x86', 'x86_64')][string]$TargetAbi,
    [string]$GradleExecutable = (Join-Path $PSScriptRoot '../gradlew.bat'),
    [string[]]$GradleArguments = @()
)
$ErrorActionPreference = 'Stop'
if ($Release -and $Optimized) { throw 'Choose Release or Optimized' }
if (-not $env:JAVA_HOME) { Write-Warning 'JAVA_HOME is not set; Gradle will use the default java on PATH (JDK 17 recommended).' }
# Match the wrapper JVM to avoid a separate daemon on this development machine.
$env:JAVA_OPTS = '-Xmx3g -Dfile.encoding=UTF-8 -Duser.country=CN -Duser.language=zh -Duser.variant'
Push-Location (Join-Path $PSScriptRoot '..')
try {
    $variant = if ($Release) { 'release' } elseif ($Optimized) { 'performanceOptimized' } else { 'debug' }
    $target = if ($Release) { ':app:assembleRelease' } elseif ($Optimized) { ':app:assemblePerformanceOptimized' } else { ':app:assembleDebug' }
    $abis = if ($TargetAbi) { @($TargetAbi) } else { @('armeabi-v7a', 'arm64-v8a') }
    $output = Join-Path 'app/build/abi-apks' ("$variant-" + (Get-Date -Format 'yyyyMMdd-HHmmssfff'))
    $buildArgs = @('--no-daemon', '-Dorg.gradle.internal.instrumentation.agent=false') + $GradleArguments +
        @(':app:checkCatalog', $target, ':app:assembleDebugAndroidTest')
    $hashes = @()
    $version = $null
    Add-Type -AssemblyName System.IO.Compression.FileSystem
    foreach ($abi in $abis) {
        & $GradleExecutable @buildArgs "-PtargetAbi=$abi"
        if ($LASTEXITCODE -ne 0) { throw "Build failed for ${abi}: $LASTEXITCODE" }
        $variantPath = "app/build/outputs/apk/$variant"
        $metadata = Get-Content -LiteralPath "$variantPath/output-metadata.json" -Raw | ConvertFrom-Json
        $apk = $metadata.elements | Select-Object -First 1
        if (@($metadata.elements).Count -ne 1 -or !$apk.versionName -or !$apk.outputFile) {
            throw "Expected a single versioned APK for $abi"
        }
        $buildVersion = "$($apk.versionName)/$($apk.versionCode)"
        if ($version -and $version -ne $buildVersion) { throw 'APK versions differ across architectures' }
        $version = $buildVersion
        $source = Resolve-Path -LiteralPath (Join-Path $variantPath $apk.outputFile)
        $archive = [IO.Compression.ZipFile]::OpenRead($source.Path)
        try {
            $actualAbis = @($archive.Entries | ForEach-Object {
                if ($_.FullName -match '^lib/([^/]+)/[^/]+\.so$') { $Matches[1] }
            } | Sort-Object -Unique)
            if ($actualAbis.Count -ne 1 -or $actualAbis[0] -ne $abi) { throw "Native ABI verification failed for $abi" }
        } finally { $archive.Dispose() }
        New-Item -ItemType Directory -Path $output -Force | Out-Null
        $apkName = "Freedesk-TV-V$($apk.versionName)-$abi-$variant.apk"
        $destination = Join-Path $output $apkName
        Copy-Item -LiteralPath $source.Path -Destination $destination
        Copy-Item -LiteralPath 'app/build/outputs/apk/androidTest/debug/app-debug-androidTest.apk' -Destination (
            Join-Path $output "Freedesk-TV-V$($apk.versionName)-$abi-androidTest.apk")
        $hash = (Get-FileHash -LiteralPath $destination -Algorithm SHA256).Hash
        $hashes += "$hash  $apkName"
    }
    $hashes | Set-Content -LiteralPath (Join-Path $output 'apk-sha256.txt') -Encoding ascii
    (Resolve-Path -LiteralPath $output).Path
} finally { Pop-Location }
