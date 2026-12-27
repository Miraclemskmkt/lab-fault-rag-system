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

function Assert-InfraPorts {
    param(
        [Parameter(Mandatory = $true)] $EnvMap,
        [switch]$Skip
    )

    if ($Skip) {
        Write-Host '  [跳过] 端口探测（-SkipPortCheck）' -ForegroundColor Yellow
        return $true
    }

    $ports = @(
        @{ Name = 'MySQL';    Port = [int]$EnvMap['MYSQL_PORT'] },
        @{ Name = 'PG';       Port = [int]$EnvMap['PG_PORT'] },
        @{ Name = 'Redis';    Port = [int]$EnvMap['REDIS_PORT'] },
        @{ Name = 'RabbitMQ'; Port = [int]$EnvMap['RABBITMQ_PORT'] }
    )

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
    Write-Host ("  [OK] MySQL  {0}:{1}/{2}  用户 {3}" -f '127.0.0.1', $EnvMap['MYSQL_PORT'], $EnvMap['MYSQL_DATABASE'], $EnvMap['MYSQL_APP_USER'])
    Write-Host ("  [OK] PG     {0}:{1}/{2}  用户 {3}" -f '127.0.0.1', $EnvMap['PG_PORT'], $EnvMap['PG_DATABASE'], $EnvMap['PG_APP_USER'])
    Write-Host ("  [OK] Redis  {0}:{1}  口令已注入" -f '127.0.0.1', $EnvMap['REDIS_PORT'])
    Write-Host ("  [OK] Rabbit {0}:{1}  用户 {2}" -f '127.0.0.1', $EnvMap['RABBITMQ_PORT'], $EnvMap['RABBITMQ_DEFAULT_USER'])

    if ($EnvMap['REDIS_PORT'] -ne '6380') {
        Write-Host ("  [警告] REDIS_PORT={0}，不是容器版 Redis 的 6380，注意别连到 6379 的原生实例" -f $EnvMap['REDIS_PORT']) -ForegroundColor Yellow
    }
}
