# 启动后端（Spring Boot，8080）
# 用法：.\scripts\start-backend.ps1

$ErrorActionPreference = 'Stop'

$root = Split-Path -Parent $PSScriptRoot
$backend = Join-Path $root 'backend'
$env:JAVA_HOME = 'D:\Dev\jdk-21'
$mvn = 'D:\Dev\maven-3.9\bin\mvn.cmd'

Write-Host '启动后端 http://localhost:8080' -ForegroundColor Cyan
Push-Location $backend
try {
    & $mvn spring-boot:run
}
finally {
    Pop-Location
}
