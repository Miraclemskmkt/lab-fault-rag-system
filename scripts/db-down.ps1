# 停止数据库容器（保留数据卷）
# 用法：.\scripts\db-down.ps1

$ErrorActionPreference = 'Stop'

$root = Split-Path -Parent $PSScriptRoot
$deploy = Join-Path $root 'deploy'
$dockerBin = 'D:\Dev\Docker\resources\bin'

if (Test-Path $dockerBin) {
    $env:PATH = "$dockerBin;$env:PATH"
}

docker compose -f (Join-Path $deploy 'docker-compose.yml') --env-file (Join-Path $deploy '.env') down
Write-Host '数据库容器已停止，数据仍保留在 deploy\data 下。' -ForegroundColor Green
