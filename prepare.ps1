<#
  prepare.ps1 - re-encode a heavy/incompatible video into a cube-friendly MP4.

  The CINEMOOD cube has a weak Allwinner A33 (ARMv7) and a 480p display. It
  plays ordinary H.264 (Main profile) + AAC MP4 fine, but chokes on H.265/HEVC,
  10-bit, very high profiles/levels, or high bitrates. This transcodes such a
  file to a safe baseline: H.264 Main, 8-bit, <=480p, modest bitrate, AAC, with
  the moov atom moved to the front (faststart) for smooth streaming.

  Needs ffmpeg (install once:  winget install Gyan.FFmpeg).

  Usage:
      ./prepare.ps1 "C:\in\movie.mkv"
      ./prepare.ps1 "C:\in\movie.mkv" -Out "C:\out\movie_cube.mp4"
#>
param(
    [Parameter(Mandatory = $true)][string]$In,
    [string]$Out,
    [int]$MaxHeight = 480,
    [string]$Bitrate = "1800k"
)

$ff = (Get-Command ffmpeg -ErrorAction SilentlyContinue).Source
if (-not $ff) {
    $ff = Get-ChildItem "$env:LOCALAPPDATA\Microsoft\WinGet\Packages" -Recurse -Filter ffmpeg.exe -ErrorAction SilentlyContinue |
          Select-Object -First 1 -ExpandProperty FullName
}
if (-not $ff) { Write-Error "ffmpeg not found. Install it:  winget install Gyan.FFmpeg"; return }

if (-not (Test-Path $In)) { Write-Error "Input not found: $In"; return }
if (-not $Out) {
    $dir = Split-Path $In -Parent
    $base = [IO.Path]::GetFileNameWithoutExtension($In)
    $Out = Join-Path $dir "$base`_cube.mp4"
}

Write-Host "Transcoding -> $Out" -ForegroundColor Cyan
& $ff -y -i $In `
    -c:v libx264 -profile:v main -level 3.1 -pix_fmt yuv420p `
    -vf "scale=-2:'min($MaxHeight,ih)'" -b:v $Bitrate -maxrate $Bitrate -bufsize 3600k `
    -c:a aac -b:a 160k -ac 2 `
    -movflags +faststart `
    $Out

if ($LASTEXITCODE -eq 0) { Write-Host "Done: $Out" -ForegroundColor Green }
else { Write-Error "ffmpeg failed (exit $LASTEXITCODE)." }
