[CmdletBinding()]
param([Parameter(Mandatory)][string]$FFmpeg,[string]$OutputDirectory = "$PSScriptRoot/../qa-private/fixtures/link")
$ErrorActionPreference='Stop'
. "$PSScriptRoot/FixtureCache.ps1"
$encoder=(Get-Item -LiteralPath $FFmpeg).FullName
$signature=Get-FixtureInputs $PSCommandPath $encoder
$dir=(New-Item -ItemType Directory -Force -Path $OutputDirectory).FullName
$sample=Join-Path $dir 'relay.mp4'
Invoke-CachedFixture -Directory $dir -Key relay -Fingerprint $signature -RequiredFiles 'relay.mp4' -Generate {
    & $encoder -loglevel error -nostdin -y -f lavfi -i 'testsrc2=size=426x240:rate=24' -f lavfi -i 'sine=frequency=440:sample_rate=48000' `
        -t 52.2 -c:v libx264 -pix_fmt yuv420p -preset veryfast -g 48 -sc_threshold 0 -b:v 256k -threads 2 `
        -c:a aac -ac 2 -b:a 96k -af 'volume=0.06' -movflags '+faststart' $sample
    if ($LASTEXITCODE) { throw 'Media fixture encoding failed.' }
}
Get-FileHash -LiteralPath $sample
