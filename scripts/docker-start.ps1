# 手动启动开发环境：拉起 Docker Desktop → 等引擎就绪 → 确保四个基础设施容器在跑
# 用法：pwsh -File .\scripts\docker-start.ps1
# 关闭时：Docker Desktop 托盘右键 Quit，或执行 docker desktop stop

$ErrorActionPreference = 'Continue'
$dockerApp = 'D:\Dev\Docker\Docker Desktop.exe'
$dockerCli = 'D:\Dev\Docker\resources\bin\docker.exe'
$deployDir = Join-Path (Split-Path -Parent $PSScriptRoot) 'deploy'

# 需要就绪的全部容器；新增基础设施时只需改这里
$services = @('lab-mysql', 'lab-pgvector', 'lab-redis', 'lab-rabbitmq')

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

Write-Host "检查基础设施容器 ..." -ForegroundColor Cyan
$exist = @(& $dockerCli ps -a --format '{{.Names}}' | Where-Object { $_ -in $services })
if ($exist.Count -eq $services.Count) {
    # 容器已存在就直接 start，不做配置比对，避免被 compose 重建
    & $dockerCli start @services | Out-Null
    $code = $LASTEXITCODE
} else {
    # 首次、容器缺失或新增服务时才用 compose 创建
    Push-Location $deployDir
    & $dockerCli compose up -d
    $code = $LASTEXITCODE
    Pop-Location
}

# 等全部 healthy；RabbitMQ 首次初始化较慢，给 180 秒
$spent = 0
while ($spent -lt 180) {
    $rows = & $dockerCli ps -a --format '{{.Names}}|{{.Status}}'
    $pending = @($rows | Where-Object {
            $name = ($_ -split '\|')[0]
            $name -in $services -and $_ -notmatch '\(healthy\)'
        })
    $present = @($rows | Where-Object { (($_ -split '\|')[0]) -in $services })
    if ($present.Count -eq $services.Count -and $pending.Count -eq 0) { break }
    Start-Sleep 3; $spent += 3
}

# 汇总结果：逐项标注是否就绪，未就绪的写明原因
$rows = & $dockerCli ps -a --format '{{.Names}}|{{.Status}}'
$notReady = @()
foreach ($svc in $services) {
    $line = $rows | Where-Object { ($_ -split '\|')[0] -eq $svc } | Select-Object -First 1
    if (-not $line) { $notReady += "$svc（容器不存在）"; continue }
    $status = ($line -split '\|')[1]
    if ($status -match '\(healthy\)') {
        Write-Host ("  {0,-14} 就绪  {1}" -f $svc, $status) -ForegroundColor Green
    } else {
        Write-Host ("  {0,-14} 未就绪  {1}" -f $svc, $status) -ForegroundColor Red
        $notReady += "$svc（$status）"
    }
}

& $dockerCli ps --format "table {{.Names}}\t{{.Status}}\t{{.Ports}}"
Write-Host ""
Write-Host "MySQL    : 127.0.0.1:3307  库 lab_fault" -ForegroundColor Yellow
Write-Host "pgvector : 127.0.0.1:5433  库 lab_vector" -ForegroundColor Yellow
Write-Host "Redis    : 127.0.0.1:6380  AOF 持久化，数据在 deploy/data/redis（6379 被原生 Redis 占用）" -ForegroundColor Yellow
Write-Host "RabbitMQ : 127.0.0.1:5673  AMQP；管理台 http://127.0.0.1:15673（5672/15672 被原生 RabbitMQ 占用）" -ForegroundColor Yellow

if ($notReady.Count -gt 0) {
    Write-Host ""
    Write-Host ("超时 {0} 秒，以下服务未就绪：" -f $spent) -ForegroundColor Red
    $notReady | ForEach-Object { Write-Host "  - $_" -ForegroundColor Red }
    Write-Host "查看日志：docker logs --tail 50 <容器名>" -ForegroundColor Yellow
    exit 1
}

Write-Host ""
Write-Host "四个基础设施容器全部就绪。" -ForegroundColor Green
exit $code
