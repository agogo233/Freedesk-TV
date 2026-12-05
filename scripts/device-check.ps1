param(
    [ValidateSet('Development', 'Acceptance')]
    [string]$Stage = 'Development',
    [string]$Serial = $env:ANDROID_SERIAL,
    [string]$Adb = "$env:LOCALAPPDATA\Android\Sdk\platform-tools\adb.exe"
)

$ErrorActionPreference = 'Stop'
$serial = $Serial
if ([string]::IsNullOrWhiteSpace($serial)) { throw 'Provide -Serial (e.g. 192.168.1.100:5555) or set ANDROID_SERIAL' }
if (-not (Test-Path -LiteralPath $Adb)) { throw "ADB not found: $Adb" }

function Read-Adb([string[]]$Arguments) {
    $output = & $Adb -s $serial @Arguments 2>&1
    if ($LASTEXITCODE -ne 0) { throw "ADB failed for ${serial}: $output" }
    return ($output -join "`n").Trim()
}

$state = Read-Adb @('get-state')
if ($state -ne 'device') { throw "Device is unavailable: $serial ($state)" }
$record = [ordered]@{
    checkedAt = (Get-Date).ToUniversalTime().ToString('o')
    stage = $Stage
    serial = $serial
    model = Read-Adb @('shell', 'getprop', 'ro.product.model')
    api = Read-Adb @('shell', 'getprop', 'ro.build.version.sdk')
    abi = Read-Adb @('shell', 'getprop', 'ro.product.cpu.abilist')
    display = Read-Adb @('shell', 'wm', 'size')
    density = Read-Adb @('shell', 'wm', 'density')
    result = 'Connection and hardware identification only; application tests not run.'
}
$path = Join-Path $PSScriptRoot "..\verification\device-$($Stage.ToLowerInvariant()).json"
$record | ConvertTo-Json | Set-Content -LiteralPath $path -Encoding utf8
$record | ConvertTo-Json
