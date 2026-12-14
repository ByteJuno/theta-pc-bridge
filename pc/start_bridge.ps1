param(
    [int]$TunnelPort = 18584,
    [int]$AdbPort = 18583,
    [int]$WebPort = 18585,
    [switch]$RotateToken
)

$ErrorActionPreference = "Stop"
$scriptDir = Split-Path -Parent $MyInvocation.MyCommand.Path
$argsList = @(
    (Join-Path $scriptDir "bridge_server.py"),
    "--tunnel-port", $TunnelPort,
    "--adb-port", $AdbPort,
    "--web-port", $WebPort
)
if ($RotateToken) {
    $argsList += "--rotate-token"
}

Write-Host "Starting Theta PC Bridge..." -ForegroundColor Cyan
python @argsList
