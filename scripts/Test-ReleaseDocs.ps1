#requires -Version 7.4
[CmdletBinding()]
param()
$ErrorActionPreference = 'Stop'
$root = Split-Path $PSScriptRoot -Parent
$gradle = Get-Content -Raw -LiteralPath "$root/app/build.gradle"
$version = [regex]::Match($gradle, "(?m)^\s*versionName\s*=\s*'([0-9]+(?:\.[0-9]+){1,2})'").Groups[1].Value
if (!$version) { throw 'Check the release version in app/build.gradle' }
$source = "/releases/download/v$version/Liuguang-Cinema-Android-$version-native-sources.zip"
$docs = @(Get-Item -LiteralPath "$root/README.md","$root/CONTRIBUTING.md","$root/CHANGELOG.md","$root/THIRD_PARTY.md") +
    @(Get-ChildItem -LiteralPath "$root/app/src/main/assets/legal" -File -Filter '*.md')
$count = 0
foreach ($doc in $docs) {
    $content = [IO.File]::ReadAllText($doc.FullName)
    switch ($doc.Name) {
        'CHANGELOG.md' {
            if (($content -split '\r?\n',2)[0] -cne "# 流光影院 Android $version") { throw 'Missing current changelog entry' }
        }
        'CONTRIBUTING.md' {
            if (!$content.Contains("-Tag v$version ") -or !$content.Contains("Liuguang-Cinema-Android-$version.apk")) {
                throw 'Update the signing and upgrade examples'
            }
        }
        { $_ -in 'README.md','THIRD_PARTY.md' } {
            if (!$content.Contains($source)) { throw "Stale source archive link in $($doc.Name)" }
        }
    }
    foreach ($link in [regex]::Matches($content,'\]\((?![a-zA-Z]+:|#|/)([^)#]+)(?:#[^)]*)?\)')) {
        $path = [IO.Path]::GetFullPath([Uri]::UnescapeDataString($link.Groups[1].Value),$doc.DirectoryName)
        if (!(Test-Path -LiteralPath $path)) { throw "Broken link in $($doc.Name) $($link.Groups[1].Value)" }
        $count++
    }
}
"PASS Android $version, $($docs.Count) documents, $count local links"
