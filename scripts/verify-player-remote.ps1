param([string]$Adb = "$env:LOCALAPPDATA\Android\Sdk\platform-tools\adb.exe", [string]$Serial = $env:ANDROID_SERIAL)
$ErrorActionPreference = 'Stop'
$checks = [System.Collections.Generic.List[string]]::new()
function Device([string[]]$Arguments) {
    $output = & $Adb -s $Serial @Arguments 2>&1
    if ($LASTEXITCODE -ne 0) { throw "Device command failed: $output" }
    return ($output -join "`n")
}
function Keys([int[]]$Codes) {
    foreach ($code in $Codes) { Device @('shell','input','keyevent',"$code") >$null; Start-Sleep -Milliseconds 350 }
}
function Focus([string]$Pattern, [string]$Check) {
    Device @('shell','uiautomator','dump','/sdcard/freedesk-remote-check.xml') >$null
    try {
        [xml]$ui = Device @('shell','cat','/sdcard/freedesk-remote-check.xml')
        $node = $ui.SelectSingleNode('//node[@focused="true"]')
        $label = (@($node.text) + @($node.SelectNodes('.//node[@text!=""]') | ForEach-Object { $_.text })) -join ' '
        if ($label -notmatch $Pattern) { throw "Focus check failed: $Check; focused label: $label" }
        $checks.Add($Check)
        Write-Output "PASS: $Check"
    } finally { Device @('shell','rm','-f','/sdcard/freedesk-remote-check.xml') >$null }
}
# Requires a previously configured nonempty music queue. No touch or media playback is used.
Device @('shell','am','force-stop','com.freedesk.tv.debug') >$null
Device @('shell','am','start','-n','com.freedesk.tv.debug/com.freedesk.tv.MainActivity') >$null
Start-Sleep -Milliseconds 1000
Keys @(19,22,22,22,23)
Focus '添加本地媒体' 'Music page initial focus'
Keys @(22,23)
Focus '^\s*播放\s*$' 'Restored player stays paused'
Keys @(22,22,22,22,23)
Focus '^\s*播放模式\s*$' 'More panel initial focus'
Keys @(23)
Focus '^\s*顺序\s*$' 'Mode subpanel initial focus'
Keys @(4)
Focus '^\s*播放模式\s*$' 'Back restores parent mode entry'
Keys @(20,23)
Focus '选择 LRC' 'Lyrics subpanel initial focus'
Keys @(4)
Focus '^\s*歌词\s*$' 'Back restores parent lyrics entry'
Keys @(20,20,23)
Focus '^\s*0.5×\s*$' 'Speed subpanel initial focus'
Keys @(4)
Focus '^\s*倍速' 'Back restores parent speed entry'
Keys @(4)
Focus '^\s*更多\s*$' 'Closing More restores its opener'
Keys @(21,23)
Focus '当前曲目' 'Queue opens on the current instance'
Keys @(4)
Focus '^\s*队列\s*$' 'Closing Queue restores its opener'
Keys @(4,4)
Focus '^\s*正在播放\s*$' 'Two Back presses exit to the music opener'
[ordered]@{ serial=$Serial; checkedAt=(Get-Date).ToUniversalTime().ToString('o'); input='D-pad, center and back only'; checks=$checks; result='passed' } |
    ConvertTo-Json -Depth 4 | Set-Content -LiteralPath (Join-Path $PSScriptRoot '..\verification\tablet-player-remote.json') -Encoding utf8
