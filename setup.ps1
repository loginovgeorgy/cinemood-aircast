<#
  setup.ps1 - one-time firewall setup for aircast (run as Administrator).

  The cube connects *in* to this PC to fetch the video, so inbound TCP on the
  serving port must be allowed. Home Wi-Fi is often a "Public" network where
  Windows blocks inbound by default. This adds a narrow rule scoped to the
  local subnet only (not the internet).

  Usage (in an elevated PowerShell):
      ./setup.ps1            # opens TCP 8900
      ./setup.ps1 -Port 9000
      ./setup.ps1 -Remove    # delete the rule
#>
param(
    [int]$Port = 8900,
    [switch]$Remove
)

$name = "aircast-inbound"

$existing = Get-NetFirewallRule -DisplayName $name -ErrorAction SilentlyContinue
if ($existing) { $existing | Remove-NetFirewallRule -ErrorAction SilentlyContinue }

if ($Remove) {
    Write-Host "Removed firewall rule '$name'." -ForegroundColor Green
    return
}

New-NetFirewallRule -DisplayName $name -Direction Inbound -Action Allow `
    -Protocol TCP -LocalPort $Port -RemoteAddress LocalSubnet -Profile Any | Out-Null

Write-Host "Added inbound rule '$name' for TCP $Port (local subnet only)." -ForegroundColor Green
