# deploy/.env 加载与端口探测的公共函数库
# 被 scripts/start-backend.ps1 与 scripts/run-integration-tests.ps1 共同引用（点源）
# 约定：任何函数都不打印、不返回口令原文

function Read-DotEnvFile {
    param([string]$Path)

    if (-not (Test-Path -LiteralPath $Path)) {
        throw "未找到环境变量文件：$Path`n请先复制 deploy\.env.example 为 deploy\.env，并填入真实口令。"
    }

    $map = [ordered]@{}
    $lineNo = 0
    foreach ($raw in Get-Content -LiteralPath $Path) {
        $lineNo++
        $line = $raw.Trim()
        if ($line.Length -eq 0) { continue }
        if ($line.StartsWith('#')) { continue }
        if ($line.StartsWith(';')) { continue }
        if ($line -match '^export\s+(.+)$') { $line = $Matches[1].Trim() }

        $idx = $line.IndexOf('=')
        if ($idx -lt 1) {
            Write-Warning ("deploy\.env 第 {0} 行不含等号，已跳过" -f $lineNo)
            continue
        }

        $key = $line.Substring(0, $idx).Trim()
        $val = $line.Substring($idx + 1).Trim()

        # 按第一个等号切分，值里再出现等号不会被截断；成对引号会被去掉
        if ($val.Length -ge 2) {
            $first = $val.Substring(0, 1)
            $last  = $val.Substring($val.Length - 1, 1)
            if (($first -eq '"' -and $last -eq '"') -or ($first -eq "'" -and $last -eq "'")) {
                $val = $val.Substring(1, $val.Length - 2)
            }
        }

        $map[$key] = $val
    }
    return $map
}

function Assert-RequiredEnv {
    param(
        [Parameter(Mandatory = $true)] $EnvMap,
        [Parameter(Mandatory = $true)] [string[]]$Keys
    )

    $missing = @()
    foreach ($k in $Keys) {
        if (-not $EnvMap.Contains($k) -or [string]::IsNullOrWhiteSpace($EnvMap[$k])) {
            $missing += $k
        }
    }
    if ($missing.Count -gt 0) {
        Write-Host ''
        Write-Host '缺少以下必需变量，已停止：' -ForegroundColor Red
        $missing | ForEach-Object { Write-Host "  - $_" -ForegroundColor Red }
        Write-Host '请在 deploy\.env 中补齐后重试（参照 deploy\.env.example）。' -ForegroundColor Yellow
        return $false
    }
    return $true
}

function Set-DotEnvEnvironment {
    param([Parameter(Mandatory = $true)] $EnvMap)

    foreach ($k in $EnvMap.Keys) {
        Set-Item -Path ("Env:" + $k) -Value $EnvMap[$k]
    }
}

function Test-TcpPort {
    param(
        [string]$TargetHost,
        [int]$Port,
        [int]$TimeoutMs = 800
    )
    $client = New-Object System.Net.Sockets.TcpClient
    try {
        $async = $client.BeginConnect($TargetHost, $Port, $null, $null)
        if (-not $async.AsyncWaitHandle.WaitOne($TimeoutMs)) { return $false }
        $client.EndConnect($async)
        return $true
    }
    catch {
        return $false
    }
    finally {
        $client.Close()
    }
}

# 端口先按字符串校验、再转整数：直接 [int] 转换遇到 "abc" 抛的是 .NET 类型转换异常，
# 看不出是哪个变量配错了，也不在脚本自己的错误口径里。
function Assert-Ports {
    param([Parameter(Mandatory = $true)] $EnvMap)

    $spec = @(
        @{ Name = 'MySQL';    Key = 'MYSQL_PORT' },
        @{ Name = 'PG';       Key = 'PG_PORT' },
        @{ Name = 'Redis';    Key = 'REDIS_PORT' },
        @{ Name = 'RabbitMQ'; Key = 'RABBITMQ_PORT' }
    )

    $bad = @()
    $ports = @()
    foreach ($s in $spec) {
        $raw = [string]$EnvMap[$s.Key]
        # 只接受 1-5 位纯数字：排除空值、空白、负号、小数点、单位后缀
        if ($raw -notmatch '\A[0-9]{1,5}\z') {
            $bad += ("{0}={1}（不是纯数字）" -f $s.Key, $raw)
            continue
        }
        $n = [int]$raw
        if ($n -lt 1 -or $n -gt 65535) {
            $bad += ("{0}={1}（超出 1-65535 的合法端口范围）" -f $s.Key, $raw)
            continue
        }
        $ports += @{ Name = $s.Name; Port = $n }
    }

    if ($bad.Count -gt 0) {
        Write-Host ''
        Write-Host '以下端口配置不合法，已停止：' -ForegroundColor Red
        $bad | ForEach-Object { Write-Host ("  - {0}" -f $_) -ForegroundColor Red }
        Write-Host '端口必须是 1-65535 的纯数字，不要加引号、空格或单位。' -ForegroundColor Yellow
        return $null
    }
    return $ports
}

function Assert-InfraPorts {
    param(
        [Parameter(Mandatory = $true)] $EnvMap,
        [switch]$Skip,
        # 可传入已由 Assert-Ports 校验过的端口表：配置校验要先于摘要输出时，
        # 调用方会先校验一次，这里就不再重复校验
        $Ports = $null
    )

    if ($Skip) {
        Write-Host '  [跳过] 端口探测（-SkipPortCheck）' -ForegroundColor Yellow
        return $true
    }

    $ports = if ($null -ne $Ports) { $Ports } else { Assert-Ports -EnvMap $EnvMap }
    if ($null -eq $ports) { return $false }

    $down = @()
    foreach ($p in $ports) {
        if (Test-TcpPort -TargetHost '127.0.0.1' -Port $p.Port) {
            Write-Host ("  [OK] {0,-8} 127.0.0.1:{1} 可连接" -f $p.Name, $p.Port) -ForegroundColor Green
        }
        else {
            Write-Host ("  [--] {0,-8} 127.0.0.1:{1} 未监听" -f $p.Name, $p.Port) -ForegroundColor Red
            $down += ("{0}({1})" -f $p.Name, $p.Port)
        }
    }

    if ($down.Count -gt 0) {
        Write-Host ''
        Write-Host ("以下容器未就绪：{0}" -f ($down -join '、')) -ForegroundColor Red
        Write-Host '请先运行 .\scripts\docker-start.ps1（并确认 Docker Desktop 已启动）。' -ForegroundColor Yellow
        return $false
    }
    return $true
}

function Write-InfraSummary {
    param([Parameter(Mandatory = $true)] $EnvMap)

    Write-Host ("  [OK] 已从 deploy\.env 注入 {0} 个变量（口令不回显）" -f $EnvMap.Count) -ForegroundColor Green
    Write-Host ("  [OK] MySQL 运行 {0}:{1}/{2}  用户 {3}" -f '127.0.0.1', $EnvMap['MYSQL_PORT'], $EnvMap['MYSQL_DATABASE'], $EnvMap['MYSQL_APP_USER'])
    Write-Host ("  [OK] MySQL 迁移 {0}:{1}/{2}  用户 {3}" -f '127.0.0.1', $EnvMap['MYSQL_PORT'], $EnvMap['MYSQL_DATABASE'], $EnvMap['MYSQL_MIGRATE_USER'])
    Write-Host ("  [OK] PG    运行 {0}:{1}/{2}  用户 {3}" -f '127.0.0.1', $EnvMap['PG_PORT'], $EnvMap['PG_DATABASE'], $EnvMap['PG_APP_USER'])
    Write-Host ("  [OK] PG    迁移 {0}:{1}/{2}  用户 {3}  schema labfault" -f '127.0.0.1', $EnvMap['PG_PORT'], $EnvMap['PG_DATABASE'], $EnvMap['PG_MIGRATE_USER'])
    Write-Host ("  [OK] Redis  {0}:{1}  口令已注入" -f '127.0.0.1', $EnvMap['REDIS_PORT'])
    Write-Host ("  [OK] Rabbit {0}:{1}  用户 {2}" -f '127.0.0.1', $EnvMap['RABBITMQ_PORT'], $EnvMap['RABBITMQ_DEFAULT_USER'])

    if ($EnvMap['REDIS_PORT'] -ne '6380') {
        Write-Host ("  [警告] REDIS_PORT={0}，不是容器版 Redis 的 6380，注意别连到 6379 的原生实例" -f $EnvMap['REDIS_PORT']) -ForegroundColor Yellow
    }
}

# ---------------------------------------------------------------------------
# 工具链解析：Java 与 Maven
#
# 优先级：显式参数 > 环境变量（JAVA_HOME / MAVEN_HOME / M2_HOME）> PATH。
# 找不到就返回 $null，由调用方给出明确提示，不在脚本里写死某台机器的绝对路径。
# ---------------------------------------------------------------------------

function Resolve-JavaHome {
    param([string]$Preferred)

    $candidates = @()
    if (-not [string]::IsNullOrWhiteSpace($Preferred)) { $candidates += $Preferred }
    if (-not [string]::IsNullOrWhiteSpace($env:JAVA_HOME)) { $candidates += $env:JAVA_HOME }

    foreach ($c in $candidates) {
        $java = Join-Path $c 'bin\java.exe'
        $javac = Join-Path $c 'bin\javac.exe'
        # 同时要求 java 与 javac：只要 JRE 或 System32 下的 java shim 不算合格 JDK
        if ((Test-Path -LiteralPath $java) -and (Test-Path -LiteralPath $javac)) {
            return (Resolve-Path -LiteralPath $c).Path
        }
    }

    # PATH 兜底：从 java.exe 位置反推 home，再用 javac 存在性过滤掉 System32 的 shim
    # 变量名不能叫 $home：PowerShell 变量名大小写不敏感，$HOME 是只读内置变量，赋值会直接报错
    $cmd = Get-Command java.exe -ErrorAction SilentlyContinue
    if ($cmd -and $cmd.Source) {
        $derivedHome = Split-Path -Parent (Split-Path -Parent $cmd.Source)
        if ((Test-Path -LiteralPath (Join-Path $derivedHome 'bin\java.exe')) -and
            (Test-Path -LiteralPath (Join-Path $derivedHome 'bin\javac.exe'))) {
            return $derivedHome
        }
    }
    return $null
}

function Resolve-MavenExecutable {
    param([string]$Preferred)

    $candidates = @()
    if (-not [string]::IsNullOrWhiteSpace($Preferred)) {
        # 允许传目录（自动补 bin\mvn.cmd）或直接传 mvn.cmd 路径
        if (Test-Path -LiteralPath $Preferred -PathType Container) {
            $candidates += (Join-Path $Preferred 'bin\mvn.cmd')
        }
        else {
            $candidates += $Preferred
        }
    }
    if (-not [string]::IsNullOrWhiteSpace($env:MAVEN_HOME)) {
        $candidates += (Join-Path $env:MAVEN_HOME 'bin\mvn.cmd')
    }
    if (-not [string]::IsNullOrWhiteSpace($env:M2_HOME)) {
        $candidates += (Join-Path $env:M2_HOME 'bin\mvn.cmd')
    }

    foreach ($c in $candidates) {
        if (Test-Path -LiteralPath $c) { return (Resolve-Path -LiteralPath $c).Path }
    }

    $cmd = Get-Command mvn.cmd -ErrorAction SilentlyContinue
    if (-not $cmd) { $cmd = Get-Command mvn -ErrorAction SilentlyContinue }
    if ($cmd -and $cmd.Source) { return $cmd.Source }
    return $null
}

function Assert-Toolchain {
    param(
        [string]$JavaHome,
        [string]$MavenHome
    )

    $resolvedJava = Resolve-JavaHome -Preferred $JavaHome
    $resolvedMvn = Resolve-MavenExecutable -Preferred $MavenHome

    $ok = $true
    if (-not $resolvedJava) {
        Write-Host '  [X] 未找到可用 JDK（需要 bin\java.exe 与 bin\javac.exe 同时存在）' -ForegroundColor Red
        Write-Host '      解决办法：设置环境变量 JAVA_HOME，或用 -JavaHome 指定，例如 -JavaHome D:\Dev\jdk-21' -ForegroundColor Yellow
        $ok = $false
    }
    if (-not $resolvedMvn) {
        Write-Host '  [X] 未找到 Maven（mvn.cmd）' -ForegroundColor Red
        Write-Host '      解决办法：设置环境变量 MAVEN_HOME，把 bin 加入 PATH，或用 -MavenHome 指定，例如 -MavenHome D:\Dev\maven-3.9' -ForegroundColor Yellow
        $ok = $false
    }
    if (-not $ok) { return $null }

    # 只影响当前进程，不写用户环境变量
    $env:JAVA_HOME = $resolvedJava

    $javaVersion = (& (Join-Path $resolvedJava 'bin\java.exe') -version 2>&1 | Select-Object -First 1)
    Write-Host ("  [OK] JDK    {0}" -f $resolvedJava) -ForegroundColor Green
    Write-Host ("       {0}" -f $javaVersion)
    Write-Host ("  [OK] Maven  {0}" -f $resolvedMvn) -ForegroundColor Green

    return [pscustomobject]@{
        JavaHome = $resolvedJava
        Maven    = $resolvedMvn
    }
}

# 迁移相关的必需变量：与运行账号分开校验，缺迁移账号时不该像“数据库连不上”那样报错
function Get-MigrationEnvKeys {
    return @(
        'MYSQL_MIGRATE_USER', 'MYSQL_MIGRATE_PASSWORD',
        'PG_MIGRATE_USER', 'PG_MIGRATE_PASSWORD'
    )
}
# ---------------------------------------------------------------------------
# SQL 标识符校验（工作包 6 整体审查 P1-2）
#
# 拼进 SQL 的值不能当普通字符串处理：
#   - 数据库名、账号名属于标识符 / 账号上下文，不是字符串字面量，
#     加引号不能代替校验（名字里的反引号、单引号会直接改变语句语义）。
#   - 数据库名与账号名的长度上限不同，必须分别校验，不能共用一个规则。
# 校验失败一律抛出异常，由调用方立即终止，不尝试继续执行。
# ---------------------------------------------------------------------------

function Assert-SqlIdentifier {
    param(
        [Parameter(Mandatory = $true)][string]$Value,
        [Parameter(Mandatory = $true)][ValidateSet('Database', 'Account')][string]$Kind
    )

    switch ($Kind) {
        'Database' {
            if ($Value -notmatch '\A[A-Za-z0-9_]{1,64}\z') {
                throw ('数据库名不合法：只允许字母、数字、下划线，长度 1-64（实际长度 {0}）' -f $Value.Length)
            }
        }
        'Account' {
            if ($Value -notmatch '\A[A-Za-z0-9_]{1,32}\z') {
                throw ('MySQL 账号名不合法：只允许字母、数字、下划线，长度 1-32（实际长度 {0}）' -f $Value.Length)
            }
        }
        default {
            throw ('未知的标识符类别：{0}' -f $Kind)
        }
    }
    return $Value
}

function Assert-TestDatabaseIsolation {
    param(
        [Parameter(Mandatory = $true)][string]$TestDatabase,
        [Parameter(Mandatory = $true)][string]$BusinessDatabase
    )

    if ($TestDatabase -notmatch '\A[A-Za-z0-9_]{1,64}\z') {
        throw ('测试库名不合法：只允许字母、数字、下划线，长度 1-64（实际长度 {0}）' -f $TestDatabase.Length)
    }
    if ([string]::IsNullOrWhiteSpace($BusinessDatabase)) {
        throw '无法确认业务库名（MYSQL_DATABASE 为空），不能证明测试库与业务库相互隔离'
    }
    # 业务库名不做自动 Trim：配置里带首尾空白本身就是异常状态。
    # 与 Java 侧 TestDatabaseGuard.testDatabaseViolation() 保持同一口径。
    if ($BusinessDatabase -ne $BusinessDatabase.Trim()) {
        throw '业务库名首尾含空白字符（MYSQL_DATABASE 配置异常），无法可靠确认隔离，拒绝执行'
    }
    # 先判同名再判前缀：库名写成 lab_fault 时，最该报的是"这是业务库"，而不是"缺前缀"
    if ($TestDatabase.Equals($BusinessDatabase, [System.StringComparison]::OrdinalIgnoreCase)) {
        throw '测试库与业务库同名，拒绝执行任何建库、授权或清理动作'
    }
    if (-not $TestDatabase.ToLowerInvariant().StartsWith('lab_it_')) {
        throw '测试库名必须以 lab_it_ 开头（当前值不符合专用测试库命名规则）'
    }
    return $true
}
