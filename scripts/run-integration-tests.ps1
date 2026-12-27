# 运行后端集成测试（*IT，需要四个容器在线）
#
# 与 start-backend.ps1 共用 scripts\lib\env-loader.ps1 注入环境变量，
# 因此集成测试连的就是真实容器，而不是占位配置。
#
# 用法：
#   .\scripts\run-integration-tests.ps1                 # 跑全部集成测试
#   .\scripts\run-integration-tests.ps1 -Test DatabaseConnectivityIT
#   .\scripts\run-integration-tests.ps1 -SkipPortCheck
#   .\scripts\run-integration-tests.ps1 -JavaHome D:\Dev\jdk-21 -MavenHome D:\Dev\maven-3.9
#
# 安全约定：不打印口令；surefire/failsafe 报告落在 backend\target\failsafe-reports。
#
# 工作包 6 整体审查后的三条硬约束：
#   1. 测试库名与迁移账号名先过白名单再拼 SQL，校验失败立即终止，不"警告后继续"。
#   2. 测试库准备失败直接 exit 1，不再让测试侧 assumeTrue 静默跳过。
#   3. 执行完解析 failsafe 报告，输出执行/失败/跳过数量；关键迁移测试出现跳过即失败。

[CmdletBinding()]
param(
    [string]$Test,
    [switch]$SkipPortCheck,
    [string]$JavaHome = '',
    [string]$MavenHome = ''
)

$ErrorActionPreference = 'Stop'

$root    = Split-Path -Parent $PSScriptRoot
$backend = Join-Path $root 'backend'
$envFile = Join-Path $root 'deploy\.env'

. (Join-Path $PSScriptRoot 'lib\env-loader.ps1')

# ---------------------------------------------------------------------------
# failsafe 报告汇总：执行 / 失败 / 错误 / 跳过
#
# 只看 BUILD SUCCESS 不够：failsafe 在用例被跳过时同样报成功，
# 而"迁移测试一条没跑"和"迁移测试全通过"在 Maven 输出里长得一样。
# ---------------------------------------------------------------------------
function Write-FailsafeSummary {
    param(
        [Parameter(Mandatory = $true)][string]$ReportDir,
        [string[]]$ExpectedClasses = @(),
        [string]$ExpectedTest = ''
    )

    # 报告缺失、为空、不可解析、执行 0 项，一律按失败处理：
    # "没有真正跑测试"和"测试全通过"在 Maven 输出里长得一样，只能靠报告本身区分。
    if (-not (Test-Path -LiteralPath $ReportDir)) {
        Write-Host ''
        Write-Host ("  [X] 未找到 failsafe 报告目录：{0}" -f $ReportDir) -ForegroundColor Red
        Write-Host '      本轮没有任何集成测试结果，按失败处理。' -ForegroundColor Yellow
        return $false
    }

    $files = Get-ChildItem -LiteralPath $ReportDir -Filter 'TEST-*.xml' -ErrorAction SilentlyContinue
    if (-not $files) {
        Write-Host ''
        Write-Host '  [X] failsafe 报告目录为空：本轮没有产生任何集成测试结果' -ForegroundColor Red
        return $false
    }

    $rows = @()
    $parseErrors = @()
    foreach ($f in $files) {
        try {
            [xml]$doc = Get-Content -LiteralPath $f.FullName -Raw
            $suite = $doc.testsuite
            if (-not $suite) { continue }
            $rows += [pscustomobject]@{
                Class    = [string]$suite.name
                Tests    = [int]$suite.tests
                Failures = [int]$suite.failures
                Errors   = [int]$suite.errors
                Skipped  = [int]$suite.skipped
                Time     = [string]$suite.time
            }
        }
        catch {
            $parseErrors += ("{0}：{1}" -f $f.Name, $_.Exception.Message)
        }
    }

    # 任何一份报告解析失败，本轮报告就是残缺的：损坏的那份里可能正是一个失败或跳过的类。
    # 不能因为"其余报告都绿、名单也能匹配上"就判通过——那等于默认丢掉的那份是好的。
    if ($parseErrors.Count -gt 0) {
        Write-Host ''
        Write-Host ("  [X] {0} 份 failsafe 报告无法解析：本轮报告不完整，按失败处理" -f $parseErrors.Count) -ForegroundColor Red
        foreach ($e in $parseErrors) { Write-Host ("      {0}" -f $e) -ForegroundColor Red }
        return $false
    }

    if ($rows.Count -eq 0) {
        Write-Host ''
        Write-Host '  [X] 报告文件存在，但没有任何一个能解析出测试结果' -ForegroundColor Red
        foreach ($e in $parseErrors) { Write-Host ("      {0}" -f $e) -ForegroundColor DarkGray }
        return $false
    }

    Write-Host ''
    Write-Host '=== 集成测试结果 ===' -ForegroundColor Cyan
    $rows | Sort-Object Class |
        Format-Table -AutoSize -Property @(
            @{ Label = '测试类'; Expression = { $_.Class -replace '^com\.gzu\.labfault\.', '' } },
            @{ Label = '执行';   Expression = { $_.Tests } },
            @{ Label = '失败';   Expression = { $_.Failures } },
            @{ Label = '错误';   Expression = { $_.Errors } },
            @{ Label = '跳过';   Expression = { $_.Skipped } },
            @{ Label = '耗时s';  Expression = { $_.Time } }
        ) | Out-Host

    $total   = [int](($rows | Measure-Object -Property Tests -Sum).Sum)
    $failed  = [int](($rows | Measure-Object -Property Failures -Sum).Sum) +
               [int](($rows | Measure-Object -Property Errors -Sum).Sum)
    $skipped = [int](($rows | Measure-Object -Property Skipped -Sum).Sum)

    Write-Host ("  合计：执行 {0}，失败/错误 {1}，跳过 {2}" -f $total, $failed, $skipped) -ForegroundColor Cyan

    if ($total -le 0) {
        Write-Host '  [X] 本轮执行数为 0：报告存在不等于测试跑过，按失败处理' -ForegroundColor Red
        return $false
    }

    # 全局判定：任何一个类出现失败/错误或跳过，本轮都不允许被判为通过。
    # 不能只依赖 mvn 的退出码——汇总函数必须能独立判断报告内容。
    if ($failed -gt 0) {
        Write-Host ("  [X] 本轮失败/错误合计 {0} 项：测试结果不允许被判为通过" -f $failed) -ForegroundColor Red
        return $false
    }
    if ($skipped -gt 0) {
        Write-Host ("  [X] 本轮有 {0} 项被跳过：跳过不等于通过，按失败处理" -f $skipped) -ForegroundColor Red
        return $false
    }

    # 单类运行只核对指定的那一个类；全量运行核对全部预期类。
    # 两种情况都要求：报告存在、执行项 > 0（失败/错误/跳过已在上面的全局判定拦掉）。
    $targets = if ($ExpectedTest) { @($ExpectedTest) } else { $ExpectedClasses }

    # 全量运行时，报告里出现预期名单之外的类，说明名单可能没跟上新增测试类
    if (-not $ExpectedTest -and $ExpectedClasses.Count -gt 0) {
        $extra = @()
        foreach ($row in $rows) {
            $known = $false
            foreach ($name in $ExpectedClasses) {
                if ($row.Class -eq $name -or $row.Class.EndsWith('.' + $name)) { $known = $true; break }
            }
            if (-not $known) { $extra += $row.Class }
        }
        if ($extra.Count -gt 0) {
            Write-Host '  [提示] 报告中出现预期名单之外的测试类（名单可能需要更新）：' -ForegroundColor Yellow
            foreach ($x in $extra) { Write-Host ("      {0}" -f $x) -ForegroundColor Yellow }
        }
    }
    # 全量运行却没给预期名单，等于没有验收基准，不能默认通过
    if ($targets.Count -eq 0) {
        Write-Host '  [X] 全量运行未提供预期测试类名单：无法确认哪些测试应当执行，按失败处理' -ForegroundColor Red
        return $false
    }

    $problems = @()
    foreach ($name in $targets) {
        $matched = @($rows | Where-Object { $_.Class -eq $name -or $_.Class.EndsWith('.' + $name) })
        if ($matched.Count -eq 0) {
            $problems += ("{0}：本轮没有产生报告" -f $name)
            continue
        }
        $executedInClass = [int](($matched | Measure-Object -Property Tests -Sum).Sum)
        if ($executedInClass -le 0) {
            $problems += ("{0}：报告存在但执行 0 项" -f $name)
        }
    }

    if ($problems.Count -gt 0) {
        Write-Host ''
        Write-Host '  [X] 预期测试类未真正执行，按验收口径判定失败：' -ForegroundColor Red
        foreach ($p in $problems) { Write-Host ("      {0}" -f $p) -ForegroundColor Red }
        return $false
    }
    return $true
}

$requiredKeys = @(
    # 只在准备迁移测试库时用（docker exec 以 root 建库并授权），
    # 但同样属于"缺了就必须现在报错"的前置项：等到 Docker 那一步才发现，
    # 报出来的是建库失败，看不出是 .env 少了一个变量。
    'MYSQL_ROOT_PASSWORD',
    'MYSQL_PORT', 'MYSQL_DATABASE', 'MYSQL_APP_USER', 'MYSQL_APP_PASSWORD',
    'PG_PORT', 'PG_DATABASE', 'PG_APP_USER', 'PG_APP_PASSWORD',
    'REDIS_PORT', 'REDIS_PASSWORD',
    'RABBITMQ_PORT', 'RABBITMQ_DEFAULT_USER', 'RABBITMQ_DEFAULT_PASS'
) + (Get-MigrationEnvKeys)

Write-Host ''
Write-Host '=== 集成测试前检查 ===' -ForegroundColor Cyan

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

if (-not (Assert-InfraPorts -EnvMap $envMap -Skip:$SkipPortCheck -Ports $portConfig)) { exit 1 }

# ---------------------------------------------------------------------------
# 迁移测试库准备
#
# FlywayMigrationIT 需要一个可反复清空的独立库。lab_migrate 没有建库权限
# （也不该有），所以用 root 在容器内建库，再授权给它。只建空库 + 授权，
# 不建任何表；测试自己在库里建临时表并在每个用例前清空。
#
# 这里任何一步失败都直接中止：测试侧已不再把环境问题转成跳过，
# 若放行，FlywayMigrationIT 会以连接失败的形式报错，掩盖真正的准备问题。
# ---------------------------------------------------------------------------
$needsTestDatabase = (-not $Test) -or ($Test -match 'FlywayMigrationIT')

if ($needsTestDatabase) {
    $itDb = if ($envMap['MYSQL_IT_DATABASE']) { $envMap['MYSQL_IT_DATABASE'] } else { 'lab_it_flyway' }

    # 先校验，后拼 SQL。数据库名与账号名属于不同上下文，分别校验。
    try {
        Assert-SqlIdentifier -Value $itDb -Kind Database | Out-Null
        Assert-SqlIdentifier -Value $envMap['MYSQL_MIGRATE_USER'] -Kind Account | Out-Null
        Assert-TestDatabaseIsolation -TestDatabase $itDb -BusinessDatabase $envMap['MYSQL_DATABASE'] | Out-Null
    }
    catch {
        Write-Host ''
        Write-Host ("  [X] 测试库配置校验失败：{0}" -f $_.Exception.Message) -ForegroundColor Red
        Write-Host '      已中止，未创建、未授权、未清理任何库。' -ForegroundColor Yellow
        exit 1
    }

    $env:MYSQL_IT_DATABASE = $itDb

    if (-not (Get-Command docker -ErrorAction SilentlyContinue)) {
        Write-Host ''
        Write-Host '  [X] 未找到 docker 命令，无法准备迁移测试库。集成测试中止（不再静默跳过）。' -ForegroundColor Red
        exit 1
    }

    $previousPwd = $env:MYSQL_PWD
    $env:MYSQL_PWD = $envMap['MYSQL_ROOT_PASSWORD']
    $output = $null
    $code = 1
    try {
        $ddl = "CREATE DATABASE IF NOT EXISTS $itDb CHARACTER SET utf8mb4 COLLATE utf8mb4_0900_ai_ci; " +
               "GRANT SELECT,INSERT,UPDATE,DELETE,CREATE,DROP,REFERENCES,INDEX,ALTER ON $itDb.* " +
               "TO '$($envMap['MYSQL_MIGRATE_USER'])'@'%';"
        $output = & docker exec -e MYSQL_PWD lab-mysql mysql -uroot -N -B -e $ddl 2>&1
        $code = $LASTEXITCODE
    }
    finally {
        $env:MYSQL_PWD = $previousPwd
    }

    if ($code -ne 0) {
        Write-Host ''
        Write-Host ("  [X] 创建 / 授权迁移测试库 {0} 失败（退出码 {1}）。集成测试中止。" -f $itDb, $code) -ForegroundColor Red
        $output | Select-Object -First 5 | ForEach-Object {
            Write-Host ("      {0}" -f $_) -ForegroundColor DarkGray
        }
        exit 1
    }

    Write-Host ("  [OK] 迁移测试库 {0} 就绪（与 {1} 完全隔离，仅测试使用）" -f $itDb, $envMap['MYSQL_DATABASE']) -ForegroundColor Green
}

$mvnArgs = @('-Pit', 'verify')
if ($Test) {
    $mvnArgs += "-Dit.test=$Test"
}

# 清掉上一次的报告：否则 -Test 只跑单个类时，汇总会把历史结果一起算进去
$reportDir = Join-Path $backend 'target\failsafe-reports'
if (Test-Path -LiteralPath $reportDir) {
    Remove-Item -LiteralPath $reportDir -Recurse -Force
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

# ---------------------------------------------------------------------------
# 报告汇总：BUILD SUCCESS 不等于关键用例真的跑过
# ---------------------------------------------------------------------------
# 全量运行时必须出现的测试类名单。新增 IT 类时只改这里，
# 不要用"报告数量 ≥ N"这类会随测试类增减而过期的判断。
$expectedIntegrationTests = @(
    'DatabaseConnectivityIT',
    'FlywayMigrationIT',
    'MigrationHealthIT',
    'RabbitConnectivityIT',
    'RedisConnectivityIT',
    'VerifyDeviceCrudIT',
    'VerifyTableSupportDropIT'
)
$reportOk = Write-FailsafeSummary -ReportDir $reportDir -ExpectedClasses $expectedIntegrationTests -ExpectedTest $Test

if ($code -ne 0) { exit $code }
if (-not $reportOk) { exit 1 }
exit 0
