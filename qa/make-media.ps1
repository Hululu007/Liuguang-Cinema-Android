[CmdletBinding()]
param([Parameter(Mandatory)][string]$FFmpeg,[string]$OutputDirectory = "$PSScriptRoot/../qa-private/fixtures/media",[switch]$Force)
$ErrorActionPreference = 'Stop'
. "$PSScriptRoot/FixtureCache.ps1"
$encoder = (Get-Item -LiteralPath $FFmpeg).FullName
$signature = Get-FixtureInputs $PSCommandPath $encoder
$dir = (New-Item -ItemType Directory -Force -Path $OutputDirectory).FullName
Push-Location -LiteralPath $dir
function New-MediaFixture {
    & $encoder -loglevel error -nostdin -y @args
    if ($LASTEXITCODE -ne 0) { throw 'FFmpeg failed.' }
}
try {
    $assets = 'cinema.mp4','master.m3u8','dash.mpd','silent.mp4','song.mp3','long.m3u8','v240.m3u8','v480.m3u8','v720.m3u8'
    $parts = '^(?:(?:v240|v480|v720|long)_\d+\.ts|(?:init-stream[01]|chunk-stream[01]-\d+)\.m4s)$'
    Invoke-CachedFixture -Directory $dir -Key media -Fingerprint $signature -Force:$Force `
        -RequiredFiles $assets -SegmentPattern $parts -Generate {
        $inputArgs = @('-f','lavfi','-i','testsrc2=size=1280x720:rate=24','-f','lavfi','-i','sine=frequency=440:sample_rate=48000')
        $videoArgs = @('-vf','setparams=range=limited:color_primaries=bt709:color_trc=bt709:colorspace=bt709',
            '-c:v','libx264','-preset','veryfast','-pix_fmt','yuv420p','-color_range','tv','-colorspace','bt709',
            '-color_primaries','bt709','-color_trc','bt709','-g','48','-sc_threshold','0','-threads','4')
        $audioArgs = @('-c:a','aac','-ac','2','-b:a','96k','-af','volume=0.06')
        New-MediaFixture @inputArgs -t 115 @videoArgs '-b:v' 1450k @audioArgs -movflags '+faststart' cinema.mp4
        New-MediaFixture -stream_loop 9 -i cinema.mp4 -map 0 -c copy -f hls -hls_time 4 -hls_playlist_type vod -hls_segment_filename 'long_%03d.ts' long.m3u8
        $master = @('#EXTM3U','#EXT-X-VERSION:3','#EXT-X-INDEPENDENT-SEGMENTS')
        foreach ($variant in @(@(426,240,220),@(854,480,750),@(1280,720,1900))) {
            $w,$h,$rate = $variant
            $peak = $rate * 1000 + 170000
            $master += "#EXT-X-STREAM-INF:BANDWIDTH=$peak,RESOLUTION=" + $w + 'x' + $h + ',CODECS="avc1.64001f,mp4a.40.2"'
            $master += "v$h.m3u8"
            New-MediaFixture -i cinema.mp4 -t 100 @videoArgs -s (''+$w+'x'+$h) '-profile:v' high '-level:v' '3.1' '-b:v' (''+$rate+'k') -maxrate (''+$rate+'k') -bufsize (''+($rate*2)+'k') '-c:a' copy -f hls -hls_time 2 -hls_playlist_type vod -hls_segment_filename ('v'+$h+'_%03d.ts') "v$h.m3u8"
        }
        [IO.File]::WriteAllLines("$dir/master.m3u8", $master, [Text.UTF8Encoding]::new($false))
        New-MediaFixture -i cinema.mp4 -t 28 -an -vf 'scale=640:360,format=yuv420p' '-c:v' libx264 -preset veryfast -threads 2 -movflags '+faststart' silent.mp4
        New-MediaFixture -i cinema.mp4 -t 36 -vn '-c:a' libmp3lame '-b:a' 128k song.mp3
        New-MediaFixture -i cinema.mp4 -t 24 -map 0 -c copy -f dash -seg_duration 2 -use_template 1 -use_timeline 1 dash.mpd
    }
    Get-FileHash cinema.mp4,master.m3u8,dash.mpd,silent.mp4,song.mp3 | Format-Table
}
finally { Pop-Location }
