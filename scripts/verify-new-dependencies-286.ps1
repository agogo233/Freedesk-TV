$ErrorActionPreference = 'Stop'
$pins = Get-Content -Raw (Join-Path $PSScriptRoot '../verification/dependency-new-pins-286.json') | ConvertFrom-Json
$results = foreach ($pin in $pins) {
    $cacheRoot = Join-Path $env:USERPROFILE ".gradle/caches/modules-2/files-2.1/$($pin.Group)/$($pin.Name)/$($pin.Version)"
    $file = Get-ChildItem -LiteralPath $cacheRoot -Recurse -File | Where-Object Name -EQ $pin.Artifact | Select-Object -First 1
    if (!$file) { throw "Missing cached artifact: $($pin.Artifact)" }
    if ((Get-FileHash -LiteralPath $file.FullName -Algorithm SHA256).Hash -ne $pin.SHA256) { throw "Pin mismatch: $($pin.Artifact)" }
    $repository = if ($pin.Group -eq 'com.android.tools') { 'https://dl.google.com/dl/android/maven2' } else { 'https://repo.maven.apache.org/maven2' }
    $url = "$repository/$($pin.Group.Replace('.', '/'))/$($pin.Name)/$($pin.Version)/$($pin.Artifact)"
    $algorithm = 'SHA256'
    try { $checksumBody = (Invoke-WebRequest "$url.sha256" -TimeoutSec 12).Content }
    catch { $algorithm = 'SHA1'; $checksumBody = (Invoke-WebRequest "$url.sha1" -TimeoutSec 12).Content }
    $checksum = $(if ($checksumBody -is [byte[]]) { [Text.Encoding]::ASCII.GetString($checksumBody) } else { [string]$checksumBody }).Trim()
    if ((Get-FileHash -LiteralPath $file.FullName -Algorithm $algorithm).Hash -ne $checksum) { throw "Publisher checksum mismatch: $($pin.Artifact)" }
    [pscustomobject]@{ Artifact=$pin.Artifact; URL=$url; SHA256=$pin.SHA256; PublisherChecksumAlgorithm=$algorithm; PublisherChecksum=$checksum; Status='verified' }
}
$results | ConvertTo-Json -Depth 4 | Set-Content -Encoding UTF8 (Join-Path $PSScriptRoot '../verification/dependency-publisher-checks-286.json')
$results | Select-Object Artifact,Status,PublisherChecksumAlgorithm | Format-Table -AutoSize
