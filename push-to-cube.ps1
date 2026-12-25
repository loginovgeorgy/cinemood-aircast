<#
  push-to-cube.ps1 - copy video files into a CINEMOOD cube's internal memory
  over the USB cable (MTP), so they appear in the cube's "My stories -> usb"
  section ("Мои истории") and play with no flash drive and no PC.

  The cube shows up in Windows as an MTP device named "CINEMOOD". Its writable
  user storage is CINEMOOD-USER\usb (internal ~12 GB). This script finds that
  folder (creating "usb" if needed), copies the file(s), and waits until each
  one is fully written before reporting success (MTP writes are async).

  Notes
  - The cube has ONE micro-USB port: while the cable is connected you cannot
    also have a flash inserted. The cube runs on battery, so after copying you
    can unplug and watch.
  - Plays ordinary H.264 (Main) + AAC MP4 best. For heavy/H.265 files, run
    prepare.ps1 first.
  - After copying, open "My stories -> usb" on the cube. If a new file does not
    show at once, unplug the cable (the cube re-scans on disconnect).

  Usage
      ./push-to-cube.ps1 "C:\Videos\movie.mp4"
      ./push-to-cube.ps1 movie1.mp4 movie2.mp4
      ./push-to-cube.ps1 "C:\Videos\cartoons"      # all videos in a folder
      ./push-to-cube.ps1 -List                      # list what is on the cube
      ./push-to-cube.ps1 -Remove "oldmovie.mp4"     # delete from cube memory
#>
[CmdletBinding()]
param(
    [Parameter(Position = 0, ValueFromRemainingArguments = $true)][string[]]$Paths,
    [switch]$List,
    [switch]$Remove
)

$VIDEO_EXT = '.mp4', '.m4v', '.mov', '.mkv', '.avi', '.webm'

function Get-CubeUsbFolder {
    $shell = New-Object -ComObject Shell.Application
    $dev = $shell.Namespace(0x11).Items() | Where-Object { $_.Name -match 'CINEMOOD' } | Select-Object -First 1
    if (-not $dev) { throw "CINEMOOD not found over USB. Connect the cable to the PC (cube powered on)." }
    $userItem = $dev.GetFolder.Items() | Where-Object { $_.Name -eq 'CINEMOOD-USER' } | Select-Object -First 1
    if (-not $userItem) { throw "CINEMOOD-USER storage not readable yet - wait a couple of seconds and retry." }
    $userF = $userItem.GetFolder
    $usbItem = $userF.Items() | Where-Object { $_.Name -eq 'usb' } | Select-Object -First 1
    if (-not $usbItem) {
        $userF.NewFolder('usb')
        Start-Sleep -Seconds 2
        $usbItem = $userF.Items() | Where-Object { $_.Name -eq 'usb' } | Select-Object -First 1
        if (-not $usbItem) { throw "Could not create the 'usb' folder in cube memory." }
    }
    return @{ Shell = $shell; Folder = $usbItem.GetFolder }
}

function Copy-One {
    param($shell, $dstFolder, [string]$path)
    $src = Get-Item -LiteralPath $path -ErrorAction SilentlyContinue
    if (-not $src) { Write-Host "  skip (no such file): $path" -ForegroundColor Yellow; return $false }
    $name = $src.Name
    $size = $src.Length
    $srcItem = $shell.Namespace($src.DirectoryName).ParseName($name)

    Write-Host ("  -> {0} ({1} MB) ..." -f $name, [math]::Round($size / 1MB, 1)) -NoNewline
    $dstFolder.CopyHere($srcItem, 0x4 -bor 0x10 -bor 0x200 -bor 0x400 -bor 0x14)

    $timeout = [int]([math]::Max(30, ($size / 1MB) * 3 + 20))
    $t0 = Get-Date
    while (((Get-Date) - $t0).TotalSeconds -lt $timeout) {
        Start-Sleep -Seconds 2
        $it = $dstFolder.Items() | Where-Object { $_.Name -eq $name } | Select-Object -First 1
        if ($it) {
            $sz = [int64]$it.ExtendedProperty('System.Size')
            if ($sz -ge $size) {
                Write-Host (" OK ({0}s)" -f [math]::Round(((Get-Date) - $t0).TotalSeconds, 0)) -ForegroundColor Green
                return $true
            }
        }
    }
    Write-Host " FAILED (timeout, not fully written)" -ForegroundColor Red
    return $false
}

try {
    $cube = Get-CubeUsbFolder
} catch {
    Write-Error $_.Exception.Message; return
}
$shell = $cube.Shell; $usb = $cube.Folder

if ($List) {
    Write-Host "On the cube (My stories -> usb):" -ForegroundColor Cyan
    $items = @($usb.Items())
    if ($items.Count -eq 0) { Write-Host "  (empty)" }
    else { $items | ForEach-Object { "  {0}  ({1} MB)" -f $_.Name, [math]::Round(([int64]$_.ExtendedProperty('System.Size')) / 1MB, 1) } }
    return
}

if (-not $Paths -or $Paths.Count -eq 0) { Write-Host "Give a file / files / folder. Example: ./push-to-cube.ps1 movie.mp4"; return }

if ($Remove) {
    foreach ($p in $Paths) {
        $it = $usb.Items() | Where-Object { $_.Name -eq (Split-Path $p -Leaf) } | Select-Object -First 1
        if ($it) { $it.InvokeVerb('delete'); Write-Host "  deleted: $($it.Name)" -ForegroundColor Green }
        else { Write-Host "  not on cube: $p" -ForegroundColor Yellow }
    }
    return
}

# Expand folders into their video files
$files = @()
foreach ($p in $Paths) {
    if (Test-Path -LiteralPath $p -PathType Container) {
        $files += Get-ChildItem -LiteralPath $p -File | Where-Object { $VIDEO_EXT -contains $_.Extension.ToLower() } | ForEach-Object { $_.FullName }
    } else {
        $files += $p
    }
}
if ($files.Count -eq 0) { Write-Host "No video files found."; return }

Write-Host ("Copying {0} file(s) into cube memory:" -f $files.Count) -ForegroundColor Cyan
$done = 0
foreach ($f in $files) { if (Copy-One $shell $usb $f) { $done++ } }
Write-Host ("Done: {0}/{1}. Check 'My stories -> usb' on the cube (unplug the cable if it does not show)." -f $done, $files.Count) -ForegroundColor Cyan
