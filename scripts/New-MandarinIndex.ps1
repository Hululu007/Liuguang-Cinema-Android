#requires -Version 7.4
# Explicit, reproducible data maintenance. Gradle uses the checked-in table as is.
[CmdletBinding()]
param([string]$Archive = "$PSScriptRoot/../qa-private/fixtures/unicode/Unihan-17.0.0.zip")
$ErrorActionPreference = 'Stop'
$hash = 'F7A48B2B545ACFAA77B2D607AE28747404CE02BAEFEE16396C5D2D7A8EF34B5E'
$inputPath = [IO.Path]::GetFullPath($Archive)
if (!(Test-Path -LiteralPath $inputPath -PathType Leaf)) {
    [IO.Directory]::CreateDirectory([IO.Path]::GetDirectoryName($inputPath)) | Out-Null
    $temp = $inputPath + '.' + [guid]::NewGuid().ToString('N')
    try {
        Invoke-WebRequest 'https://www.unicode.org/Public/17.0.0/ucd/Unihan.zip' -OutFile $temp -TimeoutSec 100
        if ((Get-FileHash -LiteralPath $temp).Hash -ne $hash) {throw 'Unexpected Unihan archive digest'}
        [IO.File]::Move($temp,$inputPath)
    } finally {
        if ([IO.File]::Exists($temp)) {[IO.File]::Delete($temp)}
    }
}
if ((Get-FileHash -LiteralPath $inputPath).Hash -ne $hash) {throw 'Unexpected Unihan archive digest'}
$zip = [IO.Compression.ZipFile]::OpenRead($inputPath)
try {
    $reader = [IO.StreamReader]::new($zip.GetEntry('Unihan_Readings.txt').Open())
    $words = @{}
    try {
        while (($line = $reader.ReadLine()) -ne $null) {
            if ($line -cnotmatch '^U\+([A-F0-9]+)\t(kMandarin|kHanyuPinlu|kXHC1983)\t(.+)$') {continue}
            $cp = [Convert]::ToInt32($Matches[1],16)
            if (!$words.ContainsKey($cp)) { $words[$cp] = @{} }
            $value = $Matches[3].ToLowerInvariant().Normalize([Text.NormalizationForm]::FormD)
            $words[$cp][$Matches[2]] = $value.Replace("u`u{0308}",'v') -creplace '\p{Mn}',''
        }
    } finally { $reader.Dispose() }
} finally { $zip.Dispose() }

# One row per set of readings. Mandarin is first. Pinlu and the modern dictionary
# retain common alternative readings without listing all combinations of a title.
$rows = @{}
$chars = [int[]]$words.Keys
[Array]::Sort($chars)
foreach ($cp in $chars) {
    $data = $words[$cp]
    $readings = [Collections.Generic.List[string]]::new()
    foreach ($field in ('kMandarin','kHanyuPinlu','kXHC1983')) {
        if (!$data.ContainsKey($field)) {continue}
        foreach ($reading in [regex]::Matches($data[$field],'[a-z]+')) {
            if (!$readings.Contains($reading.Value)) { $readings.Add($reading.Value) }
        }
    }
    if (!$readings.Count) { continue }
    $id = $readings -join ','
    if (!$rows.ContainsKey($id)) { $rows[$id]=[Text.StringBuilder]::new() }
    [void]$rows[$id].Append([char]::ConvertFromUtf32($cp))
}
$keys = [string[]]$rows.Keys
[Array]::Sort($keys,[StringComparer]::Ordinal)
$output = [Text.StringBuilder]::new()
foreach ($key in $keys) { [void]$output.Append("$key`t$($rows[$key])`n") }
$dir = [IO.Directory]::CreateDirectory("$PSScriptRoot/../app/src/main/resources/cinema")
$target = Join-Path $dir.FullName 'mandarin.tsv'
if (![IO.File]::Exists($target) -or [IO.File]::ReadAllText($target) -cne $output.ToString()) {
    [IO.File]::WriteAllText($target,$output.ToString(),[Text.UTF8Encoding]::new($false))
}
Write-Output "$($chars.Count) characters / $($keys.Count) pronunciation groups / $((Get-FileHash -LiteralPath $target).Hash)"
