param(
    [string]$NdkDir = ""
)

$ErrorActionPreference = "Stop"

if (-not $NdkDir) {
    $sdk = $env:ANDROID_HOME
    if (-not $sdk) { $sdk = "$env:LOCALAPPDATA\Android\Sdk" }
    foreach ($ver in @("28.2.13676358", "26.1.10909125", "25.1.8937393")) {
        $cand = Join-Path $sdk "ndk\$ver"
        if (Test-Path $cand) { $NdkDir = $cand; break }
    }
}
if (-not (Test-Path $NdkDir)) {
    throw "Android NDK not found. Pass -NdkDir <path>."
}

$binDir = Join-Path $NdkDir "toolchains\llvm\prebuilt\windows-x86_64\bin"
$repoRoot = (Resolve-Path (Join-Path $PSScriptRoot "..\..")).Path
$crateDir = $PSScriptRoot

$targets = @(
    @{
        RustTarget = "armv7-linux-androideabi"
        Abi        = "armeabi-v7a"
        Linker     = Join-Path $binDir "armv7a-linux-androideabi21-clang.cmd"
        RustFlags  = ""
    },
    @{
        RustTarget = "aarch64-linux-android"
        Abi        = "arm64-v8a"
        Linker     = Join-Path $binDir "aarch64-linux-android21-clang.cmd"
        RustFlags  = "-C link-arg=-Wl,-z,max-page-size=16384"
    }
)

Push-Location $crateDir
try {
    foreach ($t in $targets) {
        if (-not (Test-Path $t.Linker)) {
            throw "Linker missing: $($t.Linker)"
        }
        Write-Host "==> Building $($t.Abi) ($($t.RustTarget)) ..."
        $envKey = "CARGO_TARGET_" + ($t.RustTarget.ToUpper() -replace "-", "_") + "_LINKER"
        Set-Item -Path "Env:$envKey" -Value $t.Linker
        if ($t.RustFlags) {
            $env:RUSTFLAGS = $t.RustFlags
        } else {
            Remove-Item Env:RUSTFLAGS -ErrorAction SilentlyContinue
        }

        cargo build --release --target $t.RustTarget
        if ($LASTEXITCODE -ne 0) { throw "cargo build failed for $($t.RustTarget)" }

        $soPath = Join-Path $crateDir "target\$($t.RustTarget)\release\libdovi_rpu.so"
        if (-not (Test-Path $soPath)) { throw "Missing artifact: $soPath" }
        $sizeKb = [math]::Round((Get-Item $soPath).Length / 1024.0, 1)
        Write-Host "    Built $soPath ($sizeKb KB)"
        if ((Get-Item $soPath).Length -gt 650 * 1024) {
            throw "libdovi_rpu.so for $($t.Abi) exceeds 650 KB budget: $sizeKb KB"
        }

        foreach ($projDir in @("app", "Android5-7\app")) {
            $destDir = Join-Path $repoRoot "$projDir\src\main\jniLibs\$($t.Abi)"
            New-Item -ItemType Directory -Force -Path $destDir | Out-Null
            Copy-Item -Force $soPath (Join-Path $destDir "libdovi_rpu.so")
        }
    }

    $readelf = Join-Path $binDir "llvm-readelf.exe"
    if (Test-Path $readelf) {
        $arm64So = Join-Path $repoRoot "app\src\main\jniLibs\arm64-v8a\libdovi_rpu.so"
        Write-Host "==> Verifying 16KB page alignment on arm64-v8a:"
        & $readelf -l $arm64So | Select-String "LOAD"
    }
} finally {
    Remove-Item Env:RUSTFLAGS -ErrorAction SilentlyContinue
    Pop-Location
}
Write-Host "ALL DONE."
