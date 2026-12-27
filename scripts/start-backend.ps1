# 启动后端（Spring Boot 4.1.4，8080）
#
# 职责：
#   1. 解析 JDK 与 Maven（-JavaHome/-MavenHome > JAVA_HOME/MAVEN_HOME > PATH）
#   2. 读取 deploy/.env，把配置注入当前进程环境变量（不落盘、不回显口令）
#   3. 校验必需变量是否齐全（含两套迁移账号），缺一项就明确报错退出
#   4. 探测四个基础设施端口是否在监听，避免 Spring Boot 启动到一半才失败
#   5. 激活 local profile（SQL 打印、健康详情等开发期配置），启动 spring-boot:run
#   6. 把 Maven 的退出码原样返回给调用方，便于脚本/CI 判定启动是否成功
#
# 首次启动会自动执行 Flyway 两个实例（MySQL 用 lab_migrate，PG 用 lab_vector_migrate）。
# 任一迁移失败，Spring 容器启动失败，脚本返回非 0。
#
# 用法：
#   .\scripts\start-backend.ps1
#   .\scripts\start-backend.ps1 -SkipPortCheck
#   .\scripts\start-backend.ps1 -Profile prod          # 不激活 local，用安全默认配置
#   .\scripts\start-backend.ps1 -JavaHome D:\Dev\jdk-21 -MavenHome D:\Dev\maven-3.9
#   .\scripts\start-backend.ps1 -- --server.port=8081
#
# 退出码约定：
#   0    正常退出
#   130  Ctrl+C 中断
#   其他  Maven / Spring Boot 自身的失败码（编译错误、端口占用、Flyway 迁移失败等）
#
# 安全约定：本脚本任何情况下都不打印口令原文，也不写日志文件。
# 环境变量解析逻辑在 scripts\lib\env-loader.ps1，集成测试脚本共用同一份。

[CmdletBinding()]
param(
    [switch]$SkipPortCheck,
    # 默认 local：只有该 profile 会打开 SQL 打印与健康检查详情
    [string]$Profile = 'local',
    # 留空则依次回退到 JAVA_HOME 与 PATH
    [string]$JavaHome = '',
    # 留空则依次回退到 MAVEN_HOME / M2_HOME 与 PATH
    [string]$MavenHome = '',
    [Parameter(ValueFromRemainingArguments = $true)]
    [string[]]$ExtraArgs
)

$ErrorActionPreference = 'Stop'

$root    = Split-Path -Parent $PSScriptRoot
$backend = Join-Path $root 'backend'
$envFile = Join-Path $root 'deploy\.env'

. (Join-Path $PSScriptRoot 'lib\env-loader.ps1')

$requiredKeys = @(
    'MYSQL_PORT', 'MYSQL_DATABASE', 'MYSQL_APP_USER', 'MYSQL_APP_PASSWORD',
    'PG_PORT', 'PG_DATABASE', 'PG_APP_USER', 'PG_APP_PASSWORD',
    'REDIS_PORT', 'REDIS_PASSWORD',
    'RABBITMQ_PORT', 'RABBITMQ_DEFAULT_USER', 'RABBITMQ_DEFAULT_PASS'
) + (Get-MigrationEnvKeys)

Write-Host ''
Write-Host '=== 后端启动前检查 ===' -ForegroundColor Cyan

$toolchain = Assert-Toolchain -JavaHome $JavaHome -MavenHome $MavenHome
if (-not $toolchain) { exit 1 }
$mvn = $toolchain.Maven

$envMap = Read-DotEnvFile -Path $envFile
if (-not (Assert-RequiredEnv -EnvMap $envMap -Keys $requiredKeys)) { exit 1 }

Set-DotEnvEnvironment -EnvMap $envMap

# 端口格式与范围先校验，再打印摘要：摘要里的端口必须已经通过校验，
# 不能先打出 [OK] 127.0.0.1:abc 再报错。
# TCP 连通性探测仍留在摘要之后——"配置合法"与"服务可用"是两个独立结论。
$portConfig = Assert-Ports -EnvMap $envMap
if ($null -eq $portConfig) { exit 1 }

Write-InfraSummary -EnvMap $envMap

if ($Profile) {
    $env:SPRING_PROFILES_ACTIVE = $Profile
    Write-Host ("  [OK] Spring profile = {0}（仅 local 打印 SQL 与健康详情）" -f $Profile) -ForegroundColor Green
}

if (-not (Assert-InfraPorts -EnvMap $envMap -Skip:$SkipPortCheck -Ports $portConfig)) {
    Write-Host '如仅需启动 Web 层调试，可加 -SkipPortCheck 跳过本项检查。' -ForegroundColor Yellow
    exit 1
}

Write-Host ''
Write-Host '启动后端 http://localhost:8080  （Ctrl+C 停止）' -ForegroundColor Cyan
Write-Host ''

$mvnExit = 1
Push-Location $backend
try {
    if ($ExtraArgs -and $ExtraArgs.Count -gt 0) {
        & $mvn spring-boot:run @ExtraArgs
    }
    else {
        & $mvn spring-boot:run
    }
    $mvnExit = $LASTEXITCODE
}
catch [System.Management.Automation.PipelineStoppedException] {
    # 用户按 Ctrl+C：Maven 随同被中断，按 128 + SIGINT 约定返回 130
    $mvnExit = 130
    Write-Host ''
    Write-Host '已按 Ctrl+C 中断后端。' -ForegroundColor Yellow
}
finally {
    Pop-Location
}

# 显式把 Maven 的退出码交给调用方：脚本被其他脚本或 CI 调用时才能判断启动是否成功
exit $mvnExit
