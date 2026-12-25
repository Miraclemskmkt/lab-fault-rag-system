# 启动数据库（MySQL 8.4 + PostgreSQL/pgvector）
# 用法：.\scripts\db-up.ps1

$ErrorActionPreference = 'Stop'

$root = Split-Path -Parent $PSScriptRoot
$deploy = Join-Path $root 'deploy'
$dockerBin = 'D:\Dev\Docker\resources\bin'

if (Test-Path $dockerBin) {
    $env:PATH = "$dockerBin;$env:PATH"
}

Write-Host '正在启动数据库容器...' -ForegroundColor Cyan
docker compose -f (Join-Path $deploy 'docker-compose.yml') --env-file (Join-Path $deploy '.env') up -d

Write-Host ''
Write-Host '当前容器状态：' -ForegroundColor Cyan
docker compose -f (Join-Path $deploy 'docker-compose.yml') --env-file (Join-Path $deploy '.env') ps
