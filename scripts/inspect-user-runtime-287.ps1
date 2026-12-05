$ErrorActionPreference = 'Stop'
$workspace = Split-Path $PSScriptRoot -Parent
$configs = @(@{Name='sample-a';URL='https://example.org/sample-a.json'},@{Name='sample-c';URL='https://example.org/sample-c.json'})
$references = foreach ($config in $configs) {
    $document = Get-Content -Raw (Join-Path $workspace "verification/fixtures/config-287-$($config.Name).json") | ConvertFrom-Json
    foreach ($site in $document.sites | Where-Object type -EQ 3) {
        $reference = if ($site.jar) { [string]$site.jar } else { [string]$document.spider }
        [pscustomobject]@{Reference=$reference;Config=$config.Name;Key=$site.key;API=$site.api}
    }
}
$client = [Net.Http.HttpClient]::new()
$client.Timeout = [TimeSpan]::FromSeconds(20)
$client.DefaultRequestHeaders.UserAgent.ParseAdd('Freedesk-TV/1.0.0')
$index = 0
try {
    $rows = foreach ($group in $references | Group-Object Reference) {
        $index++
        $parts = $group.Name -split ';md5;'
        $url = [Uri]$parts[0]
        if ($url.Scheme -notin @('http','https') -or $url.UserInfo) { throw 'Invalid runtime URL' }
        $file = Join-Path $workspace ('verification/fixtures/runtime-287-{0:d2}.bin' -f $index)
        $row = [ordered]@{URL=$url.AbsoluteUri;ExpectedMD5=$parts[1];SiteCount=$group.Count;SiteAPIs=@($group.Group.API | Select-Object -Unique);Config=($group.Group.Config | Select-Object -Unique);File=$file;CodeExecuted=$false}
        try {
            $response = $client.GetAsync($url, [Net.Http.HttpCompletionOption]::ResponseHeadersRead).GetAwaiter().GetResult()
            try {
                $row.Status = [int]$response.StatusCode
                $row.ContentType = [string]$response.Content.Headers.ContentType
                if (!$response.IsSuccessStatusCode) { throw "HTTP $($row.Status)" }
                if ($response.Content.Headers.ContentLength -gt 32MB) { throw 'Runtime exceeds32MiB' }
                $input = $response.Content.ReadAsStreamAsync().GetAwaiter().GetResult()
                $output = [IO.File]::Create($file)
                try {
                    $buffer = [byte[]]::new(8192); $total = 0
                    while (($count = $input.Read($buffer,0,$buffer.Length)) -gt 0) {
                        $total += $count; if ($total -gt 32MB) { throw 'Runtime exceeds32MiB' }
                        $output.Write($buffer,0,$count)
                    }
                } finally { $output.Dispose(); $input.Dispose() }
            } finally { $response.Dispose() }
            $row.Bytes = (Get-Item -LiteralPath $file).Length
            $row.SHA256 = (Get-FileHash -LiteralPath $file -Algorithm SHA256).Hash
            $row.MD5 = (Get-FileHash -LiteralPath $file -Algorithm MD5).Hash
            $row.MD5Checked = !!$row.ExpectedMD5
            $row.MD5Matches = if ($row.ExpectedMD5) { $row.ExpectedMD5 -eq $row.MD5 } else { $null }
            $stream = [IO.File]::OpenRead($file)
            try { $magic = [byte[]]::new(16); $n = $stream.Read($magic,0,16); $row.Magic = [Convert]::ToHexString($magic[0..($n-1)]) } finally { $stream.Dispose() }
            if ($row.Magic.StartsWith('504B')) {
                $archive = [IO.Compression.ZipFile]::OpenRead($file)
                try {
                    if ($archive.Entries.Count -gt 4096 -or ($archive.Entries | Measure-Object Length -Sum).Sum -gt 64MB) { throw 'Archive expansion exceeds limit' }
                    $row.Dex = @($archive.Entries | Where-Object FullName -Match '^classes\d*\.dex$' | ForEach-Object FullName)
                    $row.Native = @($archive.Entries | Where-Object FullName -Like '*.so' | ForEach-Object FullName)
                    $row.Protected = @($archive.Entries | Where-Object FullName -Like '*.guard' | ForEach-Object FullName)
                } finally { $archive.Dispose() }
            }
        } catch { $row.Error = $_.Exception.GetBaseException().Message }
        [pscustomobject]$row
    }
    $rows | ConvertTo-Json -Depth 6 | Set-Content -Encoding UTF8 (Join-Path $workspace 'verification/user-runtime-inventory-287.json')
    $rows | Select-Object SiteCount,Status,Bytes,MD5Matches,@{Name='DEX';Expression={@($_.Dex | Where-Object { $_ }).Count}},@{Name='Native';Expression={@($_.Native | Where-Object { $_ }).Count}},@{Name='Protected';Expression={@($_.Protected | Where-Object { $_ }).Count}},Error | Format-Table -AutoSize
} finally { $client.Dispose() }
