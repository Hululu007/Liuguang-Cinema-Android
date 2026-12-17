# Pinned Python interpreter for the WebView JavaScript sandbox. No npm install or post-install scripts.
[CmdletBinding()]
param([string]$Archive)
$ErrorActionPreference = 'Stop'
$dir = [IO.Path]::GetFullPath((Join-Path $PSScriptRoot '../app/src/main/assets/skulpt'))
[IO.Directory]::CreateDirectory($dir) | Out-Null
$hashes = @{
    'skulpt.min.js' = '1A319D8EEDF314DBA5AF2444313E3CF2AC072A335DF0F5100277E8F49B64EAE9'
    'skulpt-stdlib.js' = 'E3ECCCBC17C6164D19ED3C5561AAAEB752C38C8EFA2D88B62B5FB7A7E1B086A7'
    'LICENSE' = 'E407544486B5CFF8BDB1FAA9930AE5D980FD363D1003D3A032F9915674DA0FA9'
}
function Test-SkulptFiles([string]$Path) {
    foreach ($item in $hashes.Keys) {
        $file = Join-Path $Path $item
        if (!(Test-Path -LiteralPath $file -PathType Leaf) -or (Get-FileHash -LiteralPath $file).Hash -ne $hashes[$item]) { return $false }
    }
    return $true
}
if (Test-SkulptFiles $dir) { Write-Output 'Skulpt 1.2.0 verified.'; return }
$temp = [IO.Directory]::CreateTempSubdirectory('cinema-skulpt-')
$pack = Join-Path $temp.FullName 'dist.tgz'
try {
    if ($Archive) { Copy-Item -LiteralPath $Archive -Destination $pack }
    else { Invoke-WebRequest -Uri 'https://registry.npmjs.org/skulpt/-/skulpt-1.2.0.tgz' -OutFile $pack -TimeoutSec 90 }
    if ((Get-FileHash -LiteralPath $pack).Hash -ne '71A2EA106FF15F3B883DABD1BAA77A4CB495DEBF12893BBCFBE2EAB835570140') {
        throw 'Skulpt archive checksum mismatch.'
    }
    tar -xzf $pack -C $temp.FullName package/LICENSE package/dist/skulpt.min.js package/dist/skulpt-stdlib.js
    if ($LASTEXITCODE -ne 0) { throw 'Unable to read Skulpt archive.' }
    $path = Join-Path $temp.FullName 'package/dist'
    Copy-Item -LiteralPath (Join-Path $temp.FullName 'package/LICENSE') -Destination $path
    if (!(Test-SkulptFiles $path)) { throw 'Skulpt asset verification failed.' }
    foreach ($item in $hashes.Keys) { Copy-Item -LiteralPath (Join-Path $path $item) -Destination $dir -Force }
    Write-Output 'Skulpt 1.2.0 verified.'
} finally {
    if ($temp.Parent.FullName -eq [IO.Path]::GetFullPath([IO.Path]::GetTempPath()).TrimEnd([IO.Path]::DirectorySeparatorChar) -and
        $temp.Name -match '^cinema-skulpt-[A-Za-z0-9._-]+$') {
        Remove-Item -LiteralPath $temp.FullName -Recurse -Force
    }
}
