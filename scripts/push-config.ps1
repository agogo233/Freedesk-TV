# Push a config file straight into the app-owned directory, bypassing the TV ROM picker.
#
# Why the detour: Android 11+ FUSE rejects `adb push` chown on files created under
# /storage/emulated/0/Android/data, and Git Bash rewrites absolute device paths. This script
# uses PowerShell (no MSYS) plus a /data/local/tmp staging hop, then verifies the digest.
#
# Usage:
#   .\scripts\push-config.ps1 -File '.\config.json' -Serial 192.168.1.100:5555
#   .\scripts\push-config.ps1 -File '.\config.json' -Serial 192.168.1.100:5555 -Package com.freedesk.tv.debug
param(
    [Parameter(Mandatory = $true)][string]$File,
    [string]$Serial = $env:ANDROID_SERIAL,
    [string]$Package = 'com.freedesk.tv.debug',
    [string]$Adb = ''
)
$ErrorActionPreference = 'Stop'
if ([string]::IsNullOrWhiteSpace($Serial)) { throw 'Provide -Serial or set ANDROID_SERIAL' }
$adb = if (-not [string]::IsNullOrWhiteSpace($Adb)) {
    $Adb
} elseif ($env:ANDROID_HOME -and (Test-Path "$env:ANDROID_HOME\platform-tools\adb.exe")) {
    "$env:ANDROID_HOME\platform-tools\adb.exe"
} elseif ($env:LOCALAPPDATA -and (Test-Path "$env:LOCALAPPDATA\Android\Sdk\platform-tools\adb.exe")) {
    "$env:LOCALAPPDATA\Android\Sdk\platform-tools\adb.exe"
} else {
    'adb'
}
if (-not (Test-Path $File)) { throw "not found: $File" }
$name = Split-Path $File -Leaf
$target = "/storage/emulated/0/Android/data/$Package/files/configs/$name"
$stage = '/data/local/tmp/freedesk-push.tmp'

if ($Serial -like '*:*') {
    & $adb connect $Serial | Out-Null
}
& $adb -s $Serial push $File $stage
if ($LASTEXITCODE -ne 0) { throw "push to staging failed: $LASTEXITCODE" }

# `cat >` writes with the shell uid; FUSE allows the app to read its own directory regardless.
& $adb -s $Serial shell "mkdir -p '/storage/emulated/0/Android/data/$Package/files/configs' && cat $stage > '$target' && rm $stage"
if ($LASTEXITCODE -ne 0) { throw "copy into configs failed: $LASTEXITCODE" }

$hostMd5 = (Get-FileHash $File -Algorithm MD5).Hash.ToLower()
$deviceMd5 = (& $adb -s $Serial shell "md5sum '$target'") -replace '\s+.*$', ''
$deviceMd5 = $deviceMd5.Trim().ToLower()
Write-Output "host   md5 = $hostMd5"
Write-Output "device md5 = $deviceMd5"
if ($hostMd5 -ne $deviceMd5) { throw "digest mismatch: device copy is corrupt" }
Write-Output "OK -> $target"
Write-Output 'Next: 来源 -> 配置目录导入 -> 应用配置目录 -> 选中该文件 -> 导入这些来源'
