[CmdletBinding()]
param(
    [Parameter(Mandatory)][string]$Serial,
    [ValidateSet('cast','normal','baseline','burst','auto','scarce','weak','fixed','redirect','masked','reject')][string[]]$Case=@('cast','normal','burst','auto','scarce'),
    [string]$Adb='adb',
    [string]$Media
)
# The rejection scenario requires the isolated guest app, all other
# scenarios require the isolated playback QA app. The fixture server and
# the USB reverse survive for precisely the duration of this test run.
$ErrorActionPreference='Stop'
$adbPath=(Get-Command $Adb -CommandType Application | Select-Object -First 1).Source
$node=(Get-Command node -CommandType Application | Select-Object -First 1).Source
$pkg=if ($Case -contains 'reject') {
    if ($Case.Count -ne 1) {throw 'Run the inventory-only quality test separately'}
    'cn.liuguang.cinema.inventoryqa.debug'
} else {'cn.liuguang.cinema.qa.debug'}
$runner="$pkg.test/androidx.test.runner.AndroidJUnitRunner"
if ($Serial -notmatch '^[a-zA-Z0-9._:-]+$' -or (& $adbPath -s $Serial get-state) -ne 'device') { throw 'An online adb device is required' }
if (!(& $adbPath -s $Serial shell pm list instrumentation | Select-String -SimpleMatch $runner)) { throw 'Install the isolated QA APK and its instrumentation first' }
$standard=@{fixed='fixedRenditionContinuity'; reject='rejectedQualityKeepsPlaying'; weak='adaptiveWeakNetwork'; redirect='oneTimeManifestRedirectPreservesTheRelativeSegmentBase'; masked='playlistUnderMp4DoesNotEnterTheProgressiveCache'}
$ordinary=$standard.ContainsKey($Case[0])
if ($Case | Where-Object {$standard.ContainsKey($_) -ne $ordinary}) {throw 'Run ordinary and HFR fixture sets separately'}
$group=if ($ordinary) {'media'} else {'hfr'}
$port=if ($ordinary) {41791} else {41793}
$manifest=if ($ordinary) {'master.m3u8'} else {'hfr.m3u8'}
if (!$Media) {$Media="$PSScriptRoot/../qa-private/fixtures/$group"}
$root=(Get-Item -LiteralPath $Media).FullName
if (!(Test-Path -LiteralPath "$root/$manifest" -PathType Leaf)) { throw "Run qa/make-$group.ps1 first" }
$key=[guid]::NewGuid().ToString('N')
$scratch=Join-Path $PSScriptRoot "../qa-private/hfr-$key"
$failures=@()
$reverse=$false
$server=$null
$test=$null
New-Item -ItemType Directory -Path $scratch | Out-Null
try {
    $serverArgs=@(('"{0}/fixture-server.mjs"' -f $PSScriptRoot),('"{0}"' -f $root))
    if (!$ordinary) {$serverArgs+='--hfr'}
    $server=Start-Process $node -PassThru -WindowStyle Hidden -ArgumentList $serverArgs -RedirectStandardOutput "$scratch/server.txt" -RedirectStandardError "$scratch/server.err"
    for ($k=0;$k -lt 80 -and !$server.HasExited;$k++) {
        if (Select-String -LiteralPath "$scratch/server.txt" -Pattern "^Ready $port" -Quiet) {break}
        Start-Sleep -Milliseconds 100
    }
    if ($server.HasExited -or $k -eq 80) { throw "Loopback port $port unavailable" }
    & $adbPath -s $Serial reverse --no-rebind "tcp:$port" "tcp:$port"
    if ($LASTEXITCODE) { throw "Reverse tcp:$port already in use or unsupported" }
    $reverse=$true
    foreach ($mode in $Case) {
        $method=if ($ordinary) {$standard[$mode]} elseif ($mode -eq 'cast') {'castInPlayer'} else {'highFrameRate'}
        $network=switch($mode) {'cast' {'normal'} 'baseline' {'normal'} 'auto' {'burst'} default {$mode}}
        $guard=[int]($mode -ne 'baseline')
        $abr=[int]($mode -in 'auto','scarce')
        $report="$scratch/test.txt"
        $argsList=@('-s',$Serial,'shell','am','instrument','-w','-r','-e','physicalQa','1','-e','qualityFaults',[int]($mode -eq 'reject'),'-e','media','1','-e','hfr','1',
            '-e','diagnoseStall',[int]($mode -in 'weak','fixed'),'-e','network',$network,'-e','guard',$guard,'-e','abr',$abr,'-e','class',"'cn.liuguang.cinema.PlayerDeviceTest#$method'",$runner)
        $test=Start-Process $adbPath -WindowStyle Hidden -PassThru -ArgumentList $argsList -RedirectStandardOutput $report -RedirectStandardError "$scratch/test.err"
        for ($k=0;$k -lt 50 -and !$test.HasExited;$k++) {
            if (Select-String -LiteralPath $report -Pattern 'foreground-ready|INSTRUMENTATION_CODE' -Quiet) { break }
            if (Select-String -LiteralPath $report -Pattern 'foreground-request' -Quiet) {
                & $adbPath -s $Serial shell am start -W -n "$pkg/cn.liuguang.cinema.MainActivity" | Out-Null
                break
            }
            Start-Sleep -Milliseconds 320
        }
        if (!$test.WaitForExit(155000)) {throw "Guest test timed out in $mode"}
        $test.WaitForExit()
        $output=Get-Content -LiteralPath $report
        $output | Select-String -Pattern '^QA (cast|hfr|ABR|Decoder|Clock|HLS untyped|reject)|^OK |^INSTRUMENTATION_STATUS: stack=|^Tests run:|^FAILURES' |
            ForEach-Object { $_.Line.Substring(0,[Math]::Min(220,$_.Line.Length)) }
        $verified=if ($mode -eq 'fixed') {
            @($output -match '^QA Clock fixed=(240|480|720) ').Count -eq 3
        } else { [bool]($output -match '^QA (cast overlay|hfr summary|ABR summary|HLS untyped redirect|reject rollback=true)') }
        if ($test.ExitCode -or !($output -match '^OK \(1 test\)') -or !$verified -or
            $output -match '^INSTRUMENTATION_STATUS_CODE: -[1234]' -or !($output -match '^INSTRUMENTATION_CODE: -1$')) {
            $failures += $mode
        }
    }
    if ($failures.Count) { throw "Playback checks failed for $($failures -join ', ')" }
} finally {
    if ($test -and !$test.HasExited) {
        & $adbPath -s $Serial shell am force-stop $pkg | Out-Null
        if (!$test.WaitForExit(5000)) { $test.Kill(); $test.WaitForExit() }
    }
    if ($reverse -and (& $adbPath -s $Serial reverse --list | Select-String "\s+tcp:$port\s+tcp:$port\s*$")) {
        & $adbPath -s $Serial reverse --remove "tcp:$port"
    }
    if ($server -and !$server.HasExited) { $server.Kill(); $server.WaitForExit() }
    foreach ($leaf in 'server.txt','server.err','test.txt','test.err') {
        $file=Join-Path $scratch $leaf
        if (Test-Path -LiteralPath $file -PathType Leaf) {Remove-Item -LiteralPath $file -Force}
    }
    if (![IO.Directory]::GetFileSystemEntries($scratch).Length) { [IO.Directory]::Delete($scratch) }
}
