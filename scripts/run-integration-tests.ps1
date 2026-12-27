# 运行后端集成测试（*IT，需要四个容器在线）
#
# 与 start-backend.ps1 共用 scripts\lib\env-loader.ps1 注入环境变量，
# 因此集成测试连的就是真实容器，而不是占位配置。
#
# 用法：
#   .\scripts\run-integration-tests.ps1                 # 跑全部集成测试
#   .\scripts\run-integration-tests.ps1 -Test DatabaseConnectivityIT
#   .\scripts\run-integration-tests.ps1 -SkipPortCheck
#
# 安全约定：不打印口令；surefire/failsafe 报告落在 backend\target\failsafe-reports。

[CmdletBinding()]
param(
    [string]$Test,
    [switch]$SkipPortCheck
)

$ErrorActionPreference = 'Stop'

$root    = Split-Path -Parent $PSScriptRoot
$backend = Join-Path $root 'backend'
$envFile = Join-Path $root 'deploy\.env'
$mvn     = 'D:\Dev\maven-3.9\bin\mvn.cmd'
$env:JAVA_HOME = 'D:\Dev\jdk-21'

. (Join-Path $PSScriptRoot 'lib\env-loader.ps1')

$requiredKeys = @(
    'MYSQL_PORT', 'MYSQL_DATABASE', 'MYSQL_APP_USER', 'MYSQL_APP_PASSWORD',
    'PG_PORT', 'PG_DATABASE', 'PG_APP_USER', 'PG_APP_PASSWORD',
    'REDIS_PORT', 'REDIS_PASSWORD',
    'RABBITMQ_PORT', 'RABBITMQ_DEFAULT_USER', 'RABBITMQ_DEFAULT_PASS'
)

Write-Host ''
Write-Host '=== 集成测试前检查 ===' -ForegroundColor Cyan

$envMap = Read-DotEnvFile -Path $envFile
if (-not (Assert-RequiredEnv -EnvMap $envMap -Keys $requiredKeys)) { exit 1 }

Set-DotEnvEnvironment -EnvMap $envMap
Write-InfraSummary -EnvMap $envMap

if (-not (Assert-InfraPorts -EnvMap $envMap -Skip:$SkipPortCheck)) { exit 1 }

$mvnArgs = @('-Pit', 'verify')
if ($Test) {
    $mvnArgs += "-Dit.test=$Test"
}

Write-Host ''
Write-Host ("执行：mvn " + ($mvnArgs -join ' ')) -ForegroundColor Cyan
Write-Host ''

Push-Location $backend
try {
    & $mvn @mvnArgs
    $code = $LASTEXITCODE
}
finally {
    Pop-Location
}

exit $code
