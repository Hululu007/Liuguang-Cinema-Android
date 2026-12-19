#requires -Version 7.4
[CmdletBinding()]
param(
    [Parameter(Mandatory)][string]$Apk,
    [switch]$Signed,
    [string]$UpgradeFrom,
    [ValidatePattern('^[a-fA-F0-9]{64}$')][string]$ExpectedCertificate,
    [string]$Tag = 'v3.0.6',
    [string]$BuildTools = (Join-Path $env:ANDROID_HOME 'build-tools/37.0.0')
)
$ErrorActionPreference = 'Stop'
if (($ExpectedCertificate -or $UpgradeFrom) -and !$Signed) { throw 'Use -Signed to check the signing identity or upgrade path' }
$path = (Resolve-Path -LiteralPath $Apk).Path
$tool = if ($IsWindows) { '.exe' } else { '' }
if ($Tag -notmatch '^v([1-9]\d{0,5})\.(0|[1-9]\d?)(?:\.(0|[1-9]\d?))?$') { throw 'Stable tag required' }
$code = [long]$Matches[1]*10000 + [long]$Matches[2]*100 + [long]$Matches[3]
$ver = $Tag.Substring(1)
$info = & (Join-Path $BuildTools "aapt$tool") dump badging $path
if ($LASTEXITCODE -or !$info[0].StartsWith("package: name='cn.liuguang.cinema' versionCode='$code' versionName='$ver' ") -or
    $info -notcontains "sdkVersion:'26'" -or $info -notcontains "targetSdkVersion:'37'" -or
    ($info -match '^application-debuggable') -or !($info -match "^leanback-launchable-activity: name='cn.liuguang.cinema.MainActivity'") -or
    !($info -match "^launchable-activity: name='cn.liuguang.cinema.MainActivity'")) { throw 'Wrong app, launcher, SDK, version or debug flags' }
& (Join-Path $BuildTools "zipalign$tool") -c -P 16 4 $path
if ($LASTEXITCODE) { throw 'APK is not 16 KiB aligned' }
function Confirm-LoadAlignment([IO.Compression.ZipArchiveEntry]$Entry) {
    # Every ELF64 PT_LOAD segment on the two 64-bit ABIs must be aligned.
    $inputStream = $Entry.Open()
    try {
        $header = [byte[]]::new(64)
        $inputStream.ReadExactly($header,0,$header.Length)
        if ([BitConverter]::ToUInt32($header,0) -ne 0x464c457f -or $header[4] -ne 2 -or $header[5] -ne 1) { throw 'Expected little-endian ELF64' }
        $offset = [BitConverter]::ToInt64($header,32)
        $size = [BitConverter]::ToUInt16($header,54)
        $count = [BitConverter]::ToUInt16($header,56)
        if ($offset -ne 64 -or $size -ne 56 -or $count -gt 512) { throw "Unexpected ELF headers $($Entry.FullName)" }
        $record = [byte[]]::new($size)
        $segments = 0
        for ($i=0; $i -lt $count; $i++) {
            $inputStream.ReadExactly($record,0,$size)
            if ([BitConverter]::ToUInt32($record,0) -ne 1) { continue }
            $align = [BitConverter]::ToUInt64($record,48)
            if ($align -lt 16384 -or $align%16384 -ne 0) { throw "Insufficient ELF alignment $($Entry.FullName): $align" }
            $segments++
        }
        if (!$segments) { throw "Missing load segments in $($Entry.FullName)" }
    } finally { $inputStream.Dispose() }
}
# https://github.com/CarGuo/GSYVideoPlayer/blob/v15.0.0/doc/IJK_FFMPEG6_NATIVE.md
$ijk = @{
    'lib/arm64-v8a/libijkffmpeg.so' = '7de7ccb701a2e474a2f1ab0f08c88b74bed01d1c0508b4e3193d7cc36eefacee'
    'lib/arm64-v8a/libijkplayer.so' = 'a9410ba8afe168d30ccf380342ad6dbea61440ed53cc0125fc9127f12f6fda87'
    'lib/arm64-v8a/libijksdl.so' = '4bf14ee70b0059bc18e9b38d86d42f384ef5c740b234339563ef7560f3c3688a'
    'lib/armeabi-v7a/libijkffmpeg.so' = '69a816c75c2fb268c2e0dc66e3ff5eb774712d72c791785dac5a3368a336b105'
    'lib/armeabi-v7a/libijkplayer.so' = 'fbd8db076b21526efcb48421acf5dc864a30c3afd1dac1b0e2feee0b5fd4f0be'
    'lib/armeabi-v7a/libijksdl.so' = 'f7d035bb45de1c0317f1067e99585cfdf877b0c4084ae9a3093673c12ad6847f'
    'lib/x86_64/libijkffmpeg.so' = 'a0043fc8d3b565eaa42e5ed139098fd4fbe00d03b191bae6d181927cb79a44f5'
    'lib/x86_64/libijkplayer.so' = '5596c017b7d1ea9e525eba9ec768810fd8cbfc6462c5c0471aade985016e3893'
    'lib/x86_64/libijksdl.so' = '562307061c9133dd04e15edc741513215248587962c846ad288d573c9a1da62c'
}
$zip = [IO.Compression.ZipFile]::OpenRead($path)
try {
    $names = $zip.Entries.FullName
    if ($names -match '(?i)(\.p12|\.jks|\.keystore|\.log|\.db|\.sqlite|\.pem|\.properties\.local)$|(^|/)(qa-private|androidTest|\.git)/') { throw 'Unexpected private or development files' }
    foreach ($name in 'assets/fonts/MiSans-license.pdf','assets/fonts/MiSansVF.ttf','assets/legal/第三方组件.md','assets/legal/开源许可.md',
        'assets/legal/免责声明.md','assets/legal/用户协议.md','assets/legal/第三方许可原文.md',
        'assets/cinema/Collection.jpg','assets/cinema/Spotlight.jpg','assets/tokens.json') {
        if (!$zip.GetEntry($name)) { throw "Missing $name" }
    }
    # The TV keyboard loads this UTF-8 table through the application class loader.
    # Verify the packaged bytes independently of the source/JVM test classpath.
    if ($code -ge 30004) {
        $index = $zip.GetEntry('cinema/mandarin.tsv')
        if (!$index -or $index.Length -ne 158653) { throw 'Missing or incomplete TV pronunciation table' }
        $stream = $index.Open()
        try {
            if ((Get-FileHash -InputStream $stream -Algorithm SHA256).Hash -ne '2365745493BC9944BF12D0A8541A6B6D1A9460D3ECE5633B9AC5942591D66AF1') {
                throw 'Unexpected TV pronunciation table. Check the pinned Unihan data and generator.'
            }
        } finally { $stream.Dispose() }
    }
    $abis = @('arm64-v8a','armeabi-v7a','x86_64')
    foreach ($abi in $abis) {
        foreach ($stem in 'ijkffmpeg','ijkplayer','ijksdl','torrent4j') {
            if (!$zip.GetEntry("lib/$abi/lib$stem.so")) { throw "Missing $stem for $abi" }
        }
    }
    foreach ($file in $zip.Entries) {
        if ($file.FullName -match '^lib/([^/]+)/[^/]+\.so$') {
            if ($Matches[1] -notin $abis) { throw "Unverified ABI $($Matches[1])" }
            if ($Matches[1] -ne 'armeabi-v7a') { Confirm-LoadAlignment $file }
            if ($ijk.ContainsKey($file.FullName)) {
                $stream = $file.Open()
                try {
                    if ((Get-FileHash -InputStream $stream -Algorithm SHA256).Hash -ne $ijk[$file.FullName]) {
                        throw "Unexpected IJK binary: $($file.FullName)"
                    }
                } finally { $stream.Dispose() }
            }
        }
    }
} finally { $zip.Dispose() }
function Get-VerifiedReleaseIdentity([string]$PackagePath) {
    $report = & java -jar (Join-Path $BuildTools 'lib/apksigner.jar') verify --verbose --print-certs $PackagePath
    if ($LASTEXITCODE -or !($report -match '^Verified using v2 .+: true$') -or
        !($report -match '^Verified using v3 .+: true$') -or !($report -match '^Number of signers: 1$') -or
        ($report -match 'CN=Android Debug')) { throw 'Release signature verification failed' }
    # Older apksigner versions use "Signer #1", build-tools 37 uses e.g.
    # "V3.0 Signer:". A public-key digest is not the certificate fingerprint.
    function Get-SigningDigest([string[]]$Lines) {
        $pattern = '^(?:Signer #1|V[23](?:\.\d+)? Signer:) certificate SHA-256 digest: ([a-fA-F0-9]{64})$'
        $digests = @($Lines | ForEach-Object {
            if ($_.Trim() -cmatch $pattern) { $Matches[1].ToLowerInvariant() }
        } | Sort-Object -Unique)
        if ($digests.Count -ne 1) { throw 'Missing or ambiguous signing identity' }
        return $digests[0]
    }
    $fingerprint = Get-SigningDigest $report
    $legacy = & java -jar (Join-Path $BuildTools 'lib/apksigner.jar') verify --min-sdk-version 26 --max-sdk-version 27 --verbose --print-certs $PackagePath
    if ($LASTEXITCODE -or !($legacy -match '^Verified using v2 .+: true$') -or
        !($legacy -match '^Number of signers: 1$') -or (Get-SigningDigest $legacy) -ne $fingerprint) {
        throw 'Android 8 and later versions must verify the same certificate'
    }
    return $fingerprint
}
if ($Signed) {
    $fingerprint = Get-VerifiedReleaseIdentity $path
    if ($ExpectedCertificate -and $ExpectedCertificate -ne $fingerprint) { throw 'Unexpected release certificate' }
    if ($UpgradeFrom) {
        $previous = (Resolve-Path -LiteralPath $UpgradeFrom).Path
        $prior = & (Join-Path $BuildTools "aapt$tool") dump badging $previous
        if ($LASTEXITCODE -or ($prior -match '^application-debuggable') -or
            $prior[0] -cnotmatch "^package: name='cn\.liuguang\.cinema' versionCode='([0-9]+)' ") {
            throw 'Previous APK must be the production app'
        }
        $previousCode = [long]$Matches[1]
        if ($previousCode -le 0 -or $previousCode -ge $code) { throw 'An upgrade must increase versionCode' }
        if ((Get-VerifiedReleaseIdentity $previous) -ne $fingerprint) { throw 'Upgrade certificate mismatch' }
        "PASS cn.liuguang.cinema $previousCode -> $code, same verified signer on API 26 and later"
    }
    "Signer #1 certificate SHA-256 digest: $fingerprint"
}
"PASS $Tag ($code), API 26–37, TV and mobile launchers, 3 ABIs, IJK 15 checksums, ELF64/ZIP 16 KiB, signed check=$Signed"
(Get-FileHash -LiteralPath $path -Algorithm SHA256).Hash
