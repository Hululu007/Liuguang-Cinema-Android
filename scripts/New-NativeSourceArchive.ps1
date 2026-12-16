#requires -Version 7.4
[CmdletBinding()]
param(
    [Parameter(Mandatory)][string]$Destination,
    [string]$Cache = (Join-Path $PSScriptRoot '../build/source-cache')
)
$ErrorActionPreference = 'Stop'
$ProgressPreference = 'SilentlyContinue'
# Version pins from GSYVideoPlayer v15.0.0 and IJK init-android-ffmpeg6.sh.
# Check the download before adding it. No extracted files or build scripts are executed.
$files = @(
    @{ Name='ijkplayer-4af4d9f9712efac867eef7de28372c7676335388.tar.gz'
       Url='https://codeload.github.com/CarGuo/ijkplayer/tar.gz/4af4d9f9712efac867eef7de28372c7676335388'
       SHA256='6A6FFE5B9600293B520A9599F426F0ECBB7F6B1585D6C924473DE16C937150D5' }
    @{ Name='FFmpeg-7b4aad19e204f16200e23756e6a3fa9d1b3097d4.tar.gz'
       Url='https://codeload.github.com/CarGuo/FFmpeg/tar.gz/7b4aad19e204f16200e23756e6a3fa9d1b3097d4'
       SHA256='15F6373C5BE48D607F58F218B1F25B211F6E1E9C8088A887D8AFB7D0EC9A2AF7' }
    @{ Name='OpenSSL-938b2b47eb2a7c2d12fd0f23aa14b560249883ca.tar.gz'
       Url='https://codeload.github.com/openssl/openssl/tar.gz/938b2b47eb2a7c2d12fd0f23aa14b560249883ca'
       SHA256='D02B6E969838D102887AF8F3956E2710472DAE2A070B4D943F5C76D1885A5672' }
    @{ Name='libyuv-a0c7dd3e4b095649881f39152655437b8cde1589.tar.gz'
       Url='https://codeload.github.com/Bilibili/libyuv/tar.gz/a0c7dd3e4b095649881f39152655437b8cde1589'
       SHA256='72EC38BD33DCF11094FFFF188F945EC37CC9AE6708A7E7FB05DC15235FFE443F' }
    @{ Name='SoundTouch-6bf39cd3bf6b0c156267d12446b0d6bdcfcd53c2.tar.gz'
       Url='https://codeload.github.com/Bilibili/soundtouch/tar.gz/6bf39cd3bf6b0c156267d12446b0d6bdcfcd53c2'
       SHA256='FBE2DB43F049F84ADDACC34FF32C51116F15A2536F7269445C425FF284D691F4' }
    @{ Name='gsyijkjava-1.0.0-sources.jar'
       Url='https://repo.maven.apache.org/maven2/io/github/carguo/gsyijkjava/1.0.0/gsyijkjava-1.0.0-sources.jar'
       SHA256='0D130BAEC0F59776CAB263D521D3B3167971C8D00C3E0F753B95961602CA7EEC' }
)
$dir = [IO.Directory]::CreateDirectory([IO.Path]::GetFullPath($Cache)).FullName
$dest = [IO.Path]::GetFullPath($Destination)
[IO.Directory]::CreateDirectory([IO.Path]::GetDirectoryName($dest)) | Out-Null
if ([IO.File]::Exists($dest)) { throw 'Choose a new destination, the archive already exists' }
foreach ($part in $files) {
    $path = Join-Path $dir $part.Name
    if (!(Test-Path -LiteralPath $path -PathType Leaf)) {
        $tmp = Join-Path $dir ([IO.Path]::GetRandomFileName())
        try {
            Invoke-WebRequest -Uri $part.Url -OutFile $tmp -TimeoutSec 300 -MaximumRetryCount 2
            if ((Get-FileHash -LiteralPath $tmp).Hash -ne $part.SHA256) { throw "Verify the upstream source archive for $($part.Name)" }
            [IO.File]::Move($tmp,$path)
        } finally {
            if (Test-Path -LiteralPath $tmp -PathType Leaf) { Remove-Item -LiteralPath $tmp -Force }
        }
    }
    if ((Get-FileHash -LiteralPath $path).Hash -ne $part.SHA256) { throw "Source mismatch $($part.Name)" }
}
$base = Join-Path $PSScriptRoot '..'
$zip = [IO.Compression.ZipFile]::Open($dest,[IO.Compression.ZipArchiveMode]::Create)
try {
    foreach ($part in $files) {
        [IO.Compression.ZipFileExtensions]::CreateEntryFromFile($zip,(Join-Path $dir $part.Name),$part.Name,
            [IO.Compression.CompressionLevel]::NoCompression) | Out-Null
    }
    foreach ($name in 'THIRD_PARTY.md','app/src/main/assets/legal/第三方许可原文.md','scripts/New-NativeSourceArchive.ps1','scripts/Test-ReleaseApk.ps1') {
        [IO.Compression.ZipFileExtensions]::CreateEntryFromFile($zip,(Join-Path $base $name),[IO.Path]::GetFileName($name)) | Out-Null
    }
} finally { $zip.Dispose() }
$verify = [IO.Compression.ZipFile]::OpenRead($dest)
try {
    foreach ($part in $files) {
        $inputStream = $verify.GetEntry($part.Name).Open()
        try {
            if ((Get-FileHash -InputStream $inputStream -Algorithm SHA256).Hash -ne $part.SHA256) { throw 'Damaged ZIP payload' }
        } finally { $inputStream.Dispose() }
    }
} finally { $verify.Dispose() }
Get-FileHash -LiteralPath $dest -Algorithm SHA256
