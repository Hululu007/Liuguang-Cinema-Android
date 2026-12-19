[CmdletBinding()]
param([Parameter(Mandatory)][string]$FFmpeg,[string]$OutputDirectory="$PSScriptRoot/../qa-private/fixtures/picture",
    [switch]$AlternateCodecs,[switch]$Calibration,[switch]$Force)
$ErrorActionPreference='Stop'
. "$PSScriptRoot/FixtureCache.ps1"
$encoder=(Get-Item -LiteralPath $FFmpeg).FullName
$signature = Get-FixtureInputs $PSCommandPath $encoder
$dir=(New-Item -ItemType Directory -Path $OutputDirectory -Force).FullName

# Generate only synthetic charts, no third-party media. PQ/HLG transfer conversion uses
# zscale on a known Rec.709 test signal. Do not label either chart as Dolby Vision.
function New-PictureSample([string]$Name,[string]$InputPattern,[int]$Seconds,[string[]]$Options) {
    $output = Join-Path $dir "$Name.mp4"
    $parameters = Get-FixtureDigest (@($signature,$Name,$InputPattern,"$Seconds") + $Options)
    Invoke-CachedFixture -Directory $dir -Key $Name -Fingerprint $parameters -Force:$Force `
        -RequiredFiles "$Name.mp4" -Generate {
        & $encoder -hide_banner -loglevel error -nostdin -y -f lavfi -i $InputPattern -t $Seconds -an @Options -movflags '+faststart' $output
        if ($LASTEXITCODE) { throw "Picture sample failed for $Name" }
    }
    Get-Item -LiteralPath $output | Select-Object Name,Length
}
$base='testsrc2=size=1280x720:rate=24'
$avc=@('-c:v','libx264','-threads','4','-pix_fmt','yuv420p','-preset','veryfast','-colorspace','bt709',
    '-color_primaries','bt709','-color_trc','bt709','-color_range','tv')
if ($Calibration) {
    # Two bands with a neutral ramp and varied colors including warm skin-like swatches.
    $swatches='050505','181818','343434','505050','808080','b0b0b0','dedede','ffffff',
              '563e32','ac735c','dea886','cf4e43','53a963','4f79c6','ebc343','8591ad'
    $chart='color=black:s=1024x576:r=24'
    for ($n=0;$n -lt $swatches.Length;$n++) {
        $x=128*($n%8)
        $y=288*[int][Math]::Floor($n/8)
        $chart+=",drawbox=x=${x}:y=${y}:w=128:h=288:c=0x$($swatches[$n]):t=fill"
    }
    New-PictureSample 'refSDR' $chart 8 ($avc + @('-crf','12','-g','24'))
    $base=$chart
} elseif (!$AlternateCodecs) {
    New-PictureSample 'detail' 'testsrc=size=720x480:rate=24,trim=end_frame=1,loop=loop=-1:size=1:start=0' 10 ($avc + @('-vf','gblur=sigma=1.2,format=yuv420p','-crf','12','-g','24'))
    # Keep three non-reference B frames between anchors to detect unintended 31 fps pruning.
    New-PictureSample 'motion60' 'testsrc2=size=960x540:rate=60' 12 ($avc + @('-b:v','4M','-g','120','-bf','3','-x264-params','b-adapt=0:b-pyramid=none:scenecut=0'))
    New-PictureSample 'uhd60' 'testsrc2=size=3840x2160:rate=60' 12 ($avc + @('-b:v','60M','-maxrate','75M','-bufsize','55M','-g','60','-level:v','5.2'))
}
foreach ($transfer in 'smpte2084','arib-std-b67') {
    $filter="zscale=primariesin=bt709:matrixin=bt709:transferin=bt709:rangein=limited:primaries=bt2020:transfer=${transfer}:matrix=bt2020nc:range=limited:npl=203,format=yuv420p10le"
    $params="pools=3:frame-threads=2:log-level=error:keyint=24"
    $name = 'hlg'
    if ($transfer -eq 'smpte2084') {
        $params += ':hdr10=1:master-display=G(13250,34500)B(7500,3000)R(34000,16000)WP(15635,16450)L(10000000,50):max-cll=1000,400'
        $name = 'pq'
    }
    $colors=@('-color_range','tv','-color_primaries','bt2020','-colorspace','bt2020nc','-color_trc',$transfer)
    if ($Calibration) {
        New-PictureSample "ref${name}8" $base 8 ($colors + @('-vf',$filter.Replace('yuv420p10le','yuv420p'),
            '-c:v','libx264','-threads','4','-g','24','-preset','veryfast','-crf','9'))
        New-PictureSample "ref${name}VP9" $base 8 ($colors + @('-threads','4','-g','24','-vf',$filter,'-c:v','libvpx-vp9',
            '-row-mt','1','-deadline','realtime','-cpu-used','6','-profile:v','2','-b:v','2M'))
        New-PictureSample "ref${name}" $base 8 ($colors + @('-threads','4','-g','24','-vf',$filter,'-c:v','libaom-av1',
            '-row-mt','1','-cpu-used','8','-crf','13','-b:v','0'))
    } elseif ($AlternateCodecs) {
        # Optional probes for emulators without a working Main10 decoder. The AVC
        # clip exercises the transfer function only, it is not a 10-bit signal.
        $opts=@('-threads','4','-g','24')
        New-PictureSample "${name}8" $base 10 ($colors + $opts + @('-vf',$filter.Replace('yuv420p10le','yuv420p'),
            '-c:v','libx264','-preset','veryfast','-crf','15'))
        New-PictureSample "${name}VP9" $base 10 ($colors + $opts + @('-vf',$filter,'-c:v','libvpx-vp9','-row-mt','1',
            '-deadline','realtime','-cpu-used','6','-profile:v','2','-b:v','4M'))
        New-PictureSample "${name}AV1" $base 10 ($colors + $opts + @('-vf',$filter,'-c:v','libaom-av1','-row-mt','1',
            '-cpu-used','8','-crf','24','-b:v','0'))
    } else {
        New-PictureSample $name $base 10 ($colors + @('-vf',$filter,'-c:v','libx265','-preset','ultrafast',
            '-tag:v','hvc1','-crf','19','-x265-params',$params))
    }
}
