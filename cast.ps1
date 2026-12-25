<#
  cast.ps1 - thin Windows wrapper around aircast.py.

  Usage:
      ./cast.ps1 "C:\Users\me\Videos\movie.mp4"
      ./cast.ps1 movie.mp4 -Cube 192.168.1.183

  First time only, in an elevated PowerShell:  ./setup.ps1
#>
param(
    [Parameter(Mandatory = $true, Position = 0)][string]$Video,
    [string]$Cube,
    [int]$Port = 8900
)

$py = (Get-Command python -ErrorAction SilentlyContinue).Source
if (-not $py) { $py = (Get-Command py -ErrorAction SilentlyContinue).Source }
if (-not $py) { Write-Error "Python not found. Install Python 3.8+ from python.org."; return }

$script = Join-Path $PSScriptRoot "aircast.py"
$argv = @($script, $Video, "--port", $Port)
if ($Cube) { $argv += @("--cube", $Cube) }

& $py @argv
