# 手动启动开发环境：拉起 Docker Desktop → 等引擎就绪 → 确保数据库容器在跑
# 用法：pwsh -File .\scripts\docker-start.ps1
# 关闭时：Docker Desktop 托盘右键 Quit，或执行 docker desktop stop

$ErrorActionPreference = 'Continue'
$dockerApp = 'D:\Dev\Docker\Docker Desktop.exe'
$dockerCli = 'D:\Dev\Docker\resources\bin\docker.exe'
$deployDir = Join-Path (Split-Path -Parent $PSScriptRoot) 'deploy'

if (-not (Test-Path $dockerApp)) { Write-Host "找不到 Docker Desktop：$dockerApp" -ForegroundColor Red; exit 1 }

function Test-Engine {
    try {
        $v = & $dockerCli info --format '{{.ServerVersion}}' 2>$null
        if ($LASTEXITCODE -eq 0 -and $v) { return "$v".Trim() }
    } catch { }
    return $null
}

$ver = Test-Engine
if ($ver) {
    Write-Host "Docker 引擎已在运行（$ver），跳过启动" -ForegroundColor Green
} else {
    Write-Host "启动 Docker Desktop ..." -ForegroundColor Cyan
    Start-Process -FilePath $dockerApp
    $spent = 0
    while ($spent -lt 180) {
        Start-Sleep 3; $spent += 3
        $ver = Test-Engine
        if ($ver) { Write-Host "引擎就绪（$ver），用时约 $spent 秒" -ForegroundColor Green; break }
    }
    if (-not $ver) { Write-Host "等待 180 秒仍未就绪，请检查 Docker Desktop 界面" -ForegroundColor Red; exit 1 }
}

Write-Host "检查数据库容器 ..." -ForegroundColor Cyan
$exist = @(& $dockerCli ps -a --format '{{.Names}}' | Where-Object { $_ -in 'lab-mysql','lab-pgvector' })
if ($exist.Count -eq 2) {
    # 容器已存在就直接 start，不做配置比对，避免被 compose 重建
    & $dockerCli start lab-mysql lab-pgvector | Out-Null
    $code = $LASTEXITCODE
} else {
    # 首次或容器缺失时才用 compose 创建
    Push-Location $deployDir
    & $dockerCli compose up -d
    $code = $LASTEXITCODE
    Pop-Location
}

# 等 healthy（MySQL 首次启动可能十几秒）
$spent = 0
while ($spent -lt 90) {
    $rows = & $dockerCli ps --format '{{.Names}}|{{.Status}}'
    $pending = @($rows | Where-Object { $_ -match 'lab-mysql|lab-pgvector' -and $_ -notmatch 'healthy' })
    $running = @($rows | Where-Object { $_ -match 'lab-mysql|lab-pgvector' })
    if ($running.Count -eq 2 -and $pending.Count -eq 0) { break }
    Start-Sleep 3; $spent += 3
}
& $dockerCli ps --format "table {{.Names}}\t{{.Status}}\t{{.Ports}}"

Write-Host ""
Write-Host "MySQL    : 127.0.0.1:3307  库 lab_fault" -ForegroundColor Yellow
Write-Host "pgvector : 127.0.0.1:5433  库 lab_vector" -ForegroundColor Yellow
exit $code
