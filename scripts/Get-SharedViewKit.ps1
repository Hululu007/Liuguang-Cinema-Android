# Original AAR published in ITGSA's SharedViewDemo, pinned to an immutable HTTPS revision.
[CmdletBinding()]
param([string]$Archive)
$ErrorActionPreference = 'Stop'
$expected = '7C0937ECDE545A262619E5FA19D56A21B0AD3FD8013CBC4FE058C497808702BD'
$dir = [IO.Path]::GetFullPath((Join-Path $PSScriptRoot '../app/libs'))
[IO.Directory]::CreateDirectory($dir) | Out-Null
$out = Join-Path $dir 'sharedview-kit-1.0.0.5.aar'
if ((Test-Path -LiteralPath $out -PathType Leaf) -and (Get-FileHash -LiteralPath $out).Hash -eq $expected) {
    Write-Output 'SharedViewKit verified.'
    return
}
$temp = Join-Path $dir ([IO.Path]::GetRandomFileName())
try {
    if ($Archive) {
        Copy-Item -LiteralPath $Archive -Destination $temp
    } else {
        Invoke-WebRequest -Uri 'https://gitee.com/itgsa_sharedviewkit/SharedViewDemo/raw/f7b128fb78b348d89b476ed27e837fe12ce992a4/app/libs/sharedview-kit-1.0.0.5.aar' -OutFile $temp -TimeoutSec 60 -MaximumRetryCount 2
    }
    if ((Get-FileHash -LiteralPath $temp).Hash -ne $expected) { throw 'SharedViewKit 校验失败，请先核对金标联盟公开版本和接口。' }
    [IO.File]::Move($temp,$out,$true)
    Write-Output 'SharedViewKit verified.'
} finally {
    if (Test-Path -LiteralPath $temp -PathType Leaf) { Remove-Item -LiteralPath $temp -Force }
}
