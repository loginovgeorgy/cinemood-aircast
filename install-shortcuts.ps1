<#
  install-shortcuts.ps1 - one-time setup for quick launching.

  Creates two shortcuts in your "Send To" menu and on your Desktop:
    - "Cast to CINEMOOD"  -> stream a video to the cube (AirPlay)
    - "Save to CINEMOOD"  -> copy video(s) into the cube's memory (USB)

  After running this, just RIGHT-CLICK a video file -> Send to ->
  Cast/Save to CINEMOOD. Or drag video files onto the Desktop icons.

  Run it once, in a normal (non-admin) PowerShell:
      ./install-shortcuts.ps1
      ./install-shortcuts.ps1 -Remove     # remove the shortcuts

  (Run it in your OWN terminal, not from inside another tool, so the
  shortcuts land in your real Send To / Desktop folders.)
#>
param([switch]$Remove)

$root  = $PSScriptRoot
$castCmd = Join-Path $root "launch\cast.cmd"
$pushCmd = Join-Path $root "launch\push.cmd"

$ws = New-Object -ComObject WScript.Shell
$sendTo  = $ws.SpecialFolders.Item("SendTo")
$desktop = $ws.SpecialFolders.Item("Desktop")

$targets = @(
    @{ Name = "Cast to CINEMOOD.lnk"; Cmd = $castCmd; Desc = "Stream this video to the CINEMOOD cube (PC stays on)" },
    @{ Name = "Save to CINEMOOD.lnk"; Cmd = $pushCmd; Desc = "Copy video(s) into the CINEMOOD cube memory (watch later with no PC)" }
)

foreach ($folder in @($sendTo, $desktop)) {
    foreach ($t in $targets) {
        $lnkPath = Join-Path $folder $t.Name
        if ($Remove) {
            if (Test-Path $lnkPath) { Remove-Item $lnkPath -Force; Write-Host "removed: $lnkPath" -ForegroundColor Yellow }
            continue
        }
        $lnk = $ws.CreateShortcut($lnkPath)
        $lnk.TargetPath = $t.Cmd
        $lnk.WorkingDirectory = (Split-Path $t.Cmd)
        $lnk.Description = $t.Desc
        $lnk.IconLocation = "shell32.dll,277"   # a little TV/monitor icon
        $lnk.Save()
        Write-Host "created: $lnkPath" -ForegroundColor Green
    }
}

if (-not $Remove) {
    Write-Host ""
    Write-Host "Done. Now RIGHT-CLICK a video -> Send to -> Cast/Save to CINEMOOD," -ForegroundColor Cyan
    Write-Host "or drag video files onto the Desktop icons." -ForegroundColor Cyan
    Write-Host "First time only: run ./setup.ps1 (as admin) once for the firewall." -ForegroundColor DarkGray
}
