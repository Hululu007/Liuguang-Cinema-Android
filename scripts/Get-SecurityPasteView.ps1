# Public ITGSA paste widget. No partner repository, credentials or optional modules.
[CmdletBinding()]
param([string]$Archive)
$ErrorActionPreference = 'Stop'
$expected = 'D93FDB599C22180141BCA364470BA3E475936A6FC7ED91B859E808F6C349875C'
$dir = [IO.Path]::GetFullPath((Join-Path $PSScriptRoot '../app/libs'))
[IO.Directory]::CreateDirectory($dir) | Out-Null
$out = Join-Path $dir 'SecurityPasteView.aar'
if ((Test-Path -LiteralPath $out -PathType Leaf) -and (Get-FileHash -LiteralPath $out).Hash -eq $expected) {
    Write-Output 'SecurityPasteView verified.'
    return
}
$temp = Join-Path $dir ([IO.Path]::GetRandomFileName())
try {
    if ($Archive) {
        Copy-Item -LiteralPath $Archive -Destination $temp
    } else {
        Invoke-WebRequest -Uri 'https://swsdl.vivo.com.cn/appstore/developer/uploadFile/20251225/dahx3c/SecurityPasteView.aar' -OutFile $temp -TimeoutSec 60 -MaximumRetryCount 2
    }
    if ((Get-FileHash -LiteralPath $temp).Hash -ne $expected) { throw 'SecurityPasteView 校验失败，请先核对金标联盟公开版本和接口。' }
    [IO.File]::Move($temp,$out,$true)
    Write-Output 'SecurityPasteView verified.'
} finally {
    if (Test-Path -LiteralPath $temp -PathType Leaf) { Remove-Item -LiteralPath $temp -Force }
}
