# 启动前端开发服务器（Vite，5173）
# 用法：.\scripts\start-frontend.ps1

$ErrorActionPreference = 'Stop'

$root = Split-Path -Parent $PSScriptRoot
$frontend = Join-Path $root 'frontend'

if (-not (Test-Path (Join-Path $frontend 'node_modules'))) {
    Write-Host '首次运行，正在安装依赖...' -ForegroundColor Yellow
    Push-Location $frontend
    npm install --no-audit --no-fund
    Pop-Location
}

Write-Host '启动前端 http://localhost:5173' -ForegroundColor Cyan
Push-Location $frontend
try {
    npm run dev
}
finally {
    Pop-Location
}
