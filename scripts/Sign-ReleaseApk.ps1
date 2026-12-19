#requires -Version 7.4
# Signing happens on the maintainer's Windows account, never in CI.
[CmdletBinding()]
param(
    [Parameter(Mandatory)][string]$Apk,
    [Parameter(Mandatory)][string]$Output,
    [string]$Tag = 'v3.0.4',
    [switch]$Initialize,
    [string]$BuildTools = (Join-Path $env:ANDROID_HOME 'build-tools/37.0.0')
)
$ErrorActionPreference = 'Stop'
if (!$IsWindows) { throw 'The maintainer key uses Windows CurrentUser DPAPI' }
$unsigned = (Resolve-Path -LiteralPath $Apk).Path
$dest = [IO.Path]::GetFullPath($Output)
if ([IO.File]::Exists($dest) -or !$dest.EndsWith('.apk',[StringComparison]::OrdinalIgnoreCase)) { throw 'Choose a new .apk file' }
& (Join-Path $PSScriptRoot 'Test-ReleaseApk.ps1') -Apk $unsigned -Tag $Tag -BuildTools $BuildTools
$zip = [IO.Compression.ZipFile]::OpenRead($unsigned)
try {
    if ($zip.Entries.FullName -match '^META-INF/[^/]+\.(RSA|DSA|EC|SF)$') { throw 'This file was already signed' }
} finally { $zip.Dispose() }
$root = Join-Path ([Environment]::GetFolderPath('UserProfile')) '.android/Liuguang-Cinema-Android-release'
$store = Join-Path $root 'release.p12'
$file = Join-Path $root 'release.dpapi'
$signer = Join-Path $root 'certificate.sha256'
$alias = 'liuguang-cinema'
$scope = [Security.Cryptography.DataProtectionScope]::CurrentUser
$java = Join-Path $env:JAVA_HOME 'bin/java.exe'
$keytool = Join-Path $env:JAVA_HOME 'bin/keytool.exe'
$jar = Join-Path $BuildTools 'lib/apksigner.jar'
foreach ($tool in $java,$keytool,$jar) {
    if (!(Test-Path -LiteralPath $tool -PathType Leaf)) { throw "Tool not found $tool" }
}
$var = 'LG_ANDROID_RELEASE_INPUT'
function Invoke-ReleaseTool([string]$Tool,[string[]]$Options,[byte[]]$Secret) {
    $info = [Diagnostics.ProcessStartInfo]::new()
    $info.FileName = $Tool
    $info.UseShellExecute = $false
    $info.CreateNoWindow = $true
    foreach ($option in $Options) { $info.ArgumentList.Add($option) }
    $info.Environment[$var] = [Convert]::ToBase64String($Secret)
    $process = [Diagnostics.Process]::Start($info)
    try {
        $info.Environment.Remove($var) | Out-Null
        $process.WaitForExit()
        if ($process.ExitCode -ne 0) { throw "Signing tool failed with exit code $($process.ExitCode)" }
    } finally { $process.Dispose() }
}
if ($Initialize) {
    if (Test-Path -LiteralPath $root) { throw 'Existing release key directory. Never reinitialize it.' }
    $null = [IO.Directory]::CreateDirectory($root)
    $secret = [Security.Cryptography.RandomNumberGenerator]::GetBytes(48)
} else {
    if (!(Test-Path -LiteralPath $store -PathType Leaf) -or !(Test-Path -LiteralPath $file -PathType Leaf)) {
        throw 'Restore the existing release key before signing. First release only: pass -Initialize.'
    }
    $secret = [Security.Cryptography.ProtectedData]::Unprotect([IO.File]::ReadAllBytes($file),$null,$scope)
}
try {
    if ($Initialize) {
        $blob = [Security.Cryptography.ProtectedData]::Protect($secret,$null,$scope)
        $stream = [IO.File]::Open($file,[IO.FileMode]::CreateNew)
        try { $stream.Write($blob) } finally { $stream.Dispose() }
        Invoke-ReleaseTool $keytool @('-genkeypair','-keystore',$store,'-storetype','PKCS12','-alias',$alias,
            '-storepass:env',$var,'-keypass:env',$var,'-dname','CN=Liuguang Cinema Android, O=Liuguang Cinema',
            '-keyalg','RSA','-keysize','4096','-sigalg','SHA256withRSA','-validity','36500') $secret
    }
    [IO.Directory]::CreateDirectory([IO.Path]::GetDirectoryName($dest)) | Out-Null
    Invoke-ReleaseTool $java @('-jar',$jar,'sign','--ks',$store,'--ks-key-alias',$alias,
        '--ks-pass',"env:$var",'--key-pass',"env:$var",'--v1-signing-enabled','false',
        '--v2-signing-enabled','true','--v3-signing-enabled','true','--v4-signing-enabled','false',
        '--out',$dest,$unsigned) $secret
} finally { [Array]::Clear($secret,0,$secret.Length) }
$lines = & (Join-Path $PSScriptRoot 'Test-ReleaseApk.ps1') -Apk $dest -Signed -Tag $Tag -BuildTools $BuildTools
$lines
$line = @($lines -match '^Signer #1 certificate SHA-256 digest: [a-f0-9]{64}$')
if ($line.Count -ne 1) { throw 'Missing signing identity' }
$fingerprint = $line[0].Split(' ')[-1]
if ($Initialize) {
    $stream = [IO.File]::Open($signer,[IO.FileMode]::CreateNew)
    try { $stream.Write([Text.Encoding]::ASCII.GetBytes($fingerprint)) } finally { $stream.Dispose() }
} elseif ((Get-Content -LiteralPath $signer -Raw).Trim() -ne $fingerprint) {
    throw 'Certificate changed'
}
