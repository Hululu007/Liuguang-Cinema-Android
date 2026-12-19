# Version-independent cache for synthetic QA media. Never infer a cache hit from existence alone.
function Get-FixtureDigest {
    param([Parameter(Mandatory)][string[]]$Values)
    $bytes = [Text.Encoding]::UTF8.GetBytes(($Values | ConvertTo-Json -Compress))
    [Convert]::ToHexString([Security.Cryptography.SHA256]::HashData($bytes))
}

function Get-FixtureInputs {
    param([Parameter(Mandatory)][string]$Generator, [Parameter(Mandatory)][string]$Encoder)
    Get-FixtureDigest @((Get-FileHash -LiteralPath $Generator).Hash, (Get-FileHash -LiteralPath $Encoder).Hash)
}

function Invoke-CachedFixture {
    param(
        [Parameter(Mandatory)][string]$Directory,
        [Parameter(Mandatory)][ValidatePattern('^[a-zA-Z0-9_-]+$')][string]$Key,
        [Parameter(Mandatory)][string]$Fingerprint,
        [Parameter(Mandatory)][string[]]$RequiredFiles,
        [string]$SegmentPattern,
        [Parameter(Mandatory)][scriptblock]$Generate,
        [switch]$Force
    )
    $root = Get-Item -LiteralPath $Directory -Force
    if (!$root.PSIsContainer -or $root.LinkType) { throw 'Expected a local fixture directory.' }
    $metadata = Join-Path $root.FullName '.qa-cache'
    if (!(Test-Path -LiteralPath $metadata)) { [void][IO.Directory]::CreateDirectory($metadata) }
    if ((Get-Item -LiteralPath $metadata -Force).LinkType) { throw 'Unexpected fixture cache link.' }
    $manifest = Join-Path $metadata "$Key.json"
    $mutex = [Threading.Mutex]::new($false, 'CinemaFixture-' + (Get-FixtureDigest @($root.FullName.ToUpperInvariant(),$Key)))
    $owned = $false
    try {
        try { $owned = $mutex.WaitOne([TimeSpan]::FromMinutes(15)) }
        catch [Threading.AbandonedMutexException] { $owned = $true }
        if (!$owned) { throw "Timed out waiting for $Key." }
        function Get-Outputs {
            $names = @($RequiredFiles)
            if ($SegmentPattern) {
                $parts = @(Get-ChildItem -LiteralPath $root.FullName -File | Where-Object Name -Match $SegmentPattern | Sort-Object Name)
                if (!$parts.Count) { return }
                $names += $parts.Name
            }
            $records = foreach ($leaf in $names) {
                if ($leaf -notmatch '^[a-zA-Z0-9_-]+\.[a-zA-Z0-9]+$') { throw 'Unexpected fixture name.' }
                $item = Get-Item -LiteralPath (Join-Path $root.FullName $leaf) -Force -ErrorAction SilentlyContinue
                if (!$item -or $item.Length -le 0 -or $item.PSIsContainer) { return }
                if ($item.LinkType) { throw "Unexpected fixture link at $leaf." }
                "$leaf $($item.Length) $((Get-FileHash -LiteralPath $item.FullName).Hash)"
            }
            Get-FixtureDigest $records
        }
        if (!$Force -and (Test-Path -LiteralPath $manifest -PathType Leaf)) {
            $cached = try { Get-Content -LiteralPath $manifest -Raw | ConvertFrom-Json -ErrorAction Stop } catch { $null }
            if ($cached -and $cached.input -eq $Fingerprint -and $cached.output -and $cached.output -eq (Get-Outputs)) {
                Write-Host "Reusing verified fixture $Key"
                return
            }
        }
        foreach ($item in Get-ChildItem -LiteralPath $root.FullName -Force) {
            if ($item.LinkType -and ($item.Name -in $RequiredFiles -or ($SegmentPattern -and $item.Name -match $SegmentPattern))) {
                throw "Unexpected fixture link at $($item.Name)."
            }
        }
        & $Generate
        $digest = Get-Outputs
        if (!$digest) { throw "Incomplete fixture $Key." }
        $temp = "$manifest.new"
        if ((Get-Item -LiteralPath $temp -Force -ErrorAction SilentlyContinue).LinkType) { throw 'Unexpected cache file link.' }
        try {
            [IO.File]::WriteAllText($temp, (@{input=$Fingerprint;output=$digest} | ConvertTo-Json -Compress))
            [IO.File]::Move($temp,$manifest,$true)
        } finally {
            if ([IO.File]::Exists($temp)) { [IO.File]::Delete($temp) }
        }
    } finally {
        if ($owned) { $mutex.ReleaseMutex() }
        $mutex.Dispose()
    }
}
