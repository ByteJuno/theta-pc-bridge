param(
    [int]$TunnelPort = 18584,
    [int]$AdbPort = 18583,
    [int]$WebPort = 18585,
    [switch]$Stop
)

$ErrorActionPreference = "Stop"
$scriptDir = Split-Path -Parent $MyInvocation.MyCommand.Path
$stateDir = Join-Path $scriptDir ".state"
New-Item -ItemType Directory -Force $stateDir | Out-Null
$pidFile = Join-Path $stateDir "bridge.pid"
$outLog = Join-Path $stateDir "bridge.out.log"
$errLog = Join-Path $stateDir "bridge.err.log"

if (Test-Path $pidFile) {
    $oldPid = (Get-Content $pidFile -ErrorAction SilentlyContinue | Select-Object -First 1).Trim()
    if ($oldPid -match '^\d+$') {
        $proc = Get-Process -Id ([int]$oldPid) -ErrorAction SilentlyContinue
        if ($proc) {
            Stop-Process -Id $proc.Id -Force -ErrorAction SilentlyContinue
            Start-Sleep -Milliseconds 300
        }
    }
    Remove-Item -Force $pidFile -ErrorAction SilentlyContinue
}

if ($Stop) {
    Write-Host "Theta PC Bridge stopped." -ForegroundColor Yellow
    exit 0
}

$py = (Get-Command python -ErrorAction Stop).Source
$serverScript = Join-Path $scriptDir "bridge_server.py"
$argsList = @(
    $serverScript,
    "--tunnel-port", $TunnelPort,
    "--adb-port", $AdbPort,
    "--web-port", $WebPort
)

$p = Start-Process -FilePath $py -ArgumentList $argsList -WorkingDirectory $scriptDir -WindowStyle Hidden -RedirectStandardOutput $outLog -RedirectStandardError $errLog -PassThru
Set-Content -Path $pidFile -Value $p.Id -Encoding ASCII
Write-Host "Theta PC Bridge started in background (PID=$($p.Id))." -ForegroundColor Green
Write-Host "Dashboard: http://127.0.0.1:$WebPort"
Write-Host "Local ADB: 127.0.0.1:$AdbPort"
Write-Host "Logs     : $outLog"
