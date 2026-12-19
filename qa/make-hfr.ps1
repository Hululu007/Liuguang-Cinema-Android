[CmdletBinding()]
param([Parameter(Mandatory)][string]$FFmpeg, [string]$OutputDirectory="$PSScriptRoot/../qa-private/fixtures/hfr", [switch]$Force)
$ErrorActionPreference='Stop'
. "$PSScriptRoot/FixtureCache.ps1"
$encoder=(Get-Item -LiteralPath $FFmpeg).FullName
$dir=(New-Item -ItemType Directory -Force -Path $OutputDirectory).FullName
$fingerprint=Get-FixtureInputs $PSCommandPath $encoder
$tier=@(
    @(854,480,30,750,'3.1','1f'),
    @(1280,720,60,2200,'3.2','20'),
    @(1920,1080,60,4800,'4.2','2a'),
    @(2560,1440,120,10000,'5.2','34')
)
function New-HfrAsset {
    & $encoder -loglevel error -nostdin -y @args
    if ($LASTEXITCODE) { throw "FFmpeg failed generating HFR media." }
}
Push-Location -LiteralPath $dir
try {
    Invoke-CachedFixture -Directory $dir -Key hfr -Fingerprint $fingerprint -Force:$Force `
        -RequiredFiles @('hfr.m3u8','v480.m3u8','v720.m3u8','v1080.m3u8','v1440.m3u8') -SegmentPattern '^v(480|720|1080|1440)_\d{3}\.ts$' -Generate {
        $master=@('#EXTM3U','#EXT-X-VERSION:6','#EXT-X-INDEPENDENT-SEGMENTS')
        foreach ($spec in $tier) {
            $width,$height,$fps,$kbps,$level,$hex=$spec
            $size="$width"+'x'+$height
            $temp=Join-Path $dir ("hfr-"+[Guid]::NewGuid().ToString('N')+".mp4")
            try {
                # A short, repeatable moving chart. Audio is generated continuously
                # during muxing to avoid discontinuities at the video loop points.
                New-HfrAsset -f lavfi -i "testsrc2=size=$size`:rate=$fps" -t 8 -an `
                    '-c:v' libx264 -preset veryfast '-profile:v' high '-level:v' $level -pix_fmt yuv420p -threads 4 `
                    -color_range tv -colorspace bt709 -color_primaries bt709 -color_trc bt709 `
                    -g ($fps*2) -keyint_min ($fps*2) -sc_threshold 0 -bf 0 '-b:v' ("$kbps"+'k') `
                    -maxrate ("$kbps"+'k') -bufsize (''+($kbps*2)+'k') $temp
                New-HfrAsset -stream_loop 5 -i $temp -f lavfi -i 'sine=frequency=440:sample_rate=48000' -t 48 `
                    -map '0:v' -map '1:a' '-c:v' copy '-c:a' aac -ac 2 '-b:a' 128k -f hls -hls_time 2 `
                    -hls_flags independent_segments -hls_playlist_type vod -hls_segment_filename "v$($height)_%03d.ts" "v$height.m3u8"
                $segments=@(Get-Content -LiteralPath "v$height.m3u8" | Where-Object { $_ -match '^v\d+_\d+\.ts$' })
                if ($segments.Count -ne 24) { throw "Incomplete $height stream" }
                $lengths=$segments | ForEach-Object { (Get-Item -LiteralPath $_).Length } | Measure-Object -Average -Maximum
                $peak=[long]($lengths.Maximum*4)
                $mean=[long]($lengths.Average*4)
                $master += "#EXT-X-STREAM-INF:BANDWIDTH=$peak,AVERAGE-BANDWIDTH=$mean,RESOLUTION=$size,FRAME-RATE=$fps.000," +
                    'CODECS="avc1.6400' + $hex + ',mp4a.40.2"'
                $master += "v$height.m3u8"
            } finally {
                if (Test-Path -LiteralPath $temp) { Remove-Item -LiteralPath $temp -Force }
            }
        }
        [IO.File]::WriteAllLines("$dir/hfr.m3u8",$master,[Text.UTF8Encoding]::new($false))
    }
} finally { Pop-Location }
