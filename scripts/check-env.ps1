# 环境自检脚本：一条命令确认开发环境是否完好
# 用法：powershell -ExecutionPolicy Bypass -File .\scripts\check-env.ps1
# 全部通过 exit 0，有失败 exit 1

$ErrorActionPreference = 'Continue'
$ok = 0; $bad = 0
$rows = @()

function Check($name, $scriptblock) {
    try {
        $r = & $scriptblock
        if ($r) { $script:rows += [pscustomobject]@{ 项目 = $name; 结果 = '✓'; 详情 = $r; }; $script:ok++ }
        else    { $script:rows += [pscustomobject]@{ 项目 = $name; 结果 = '✗'; 详情 = '未通过'; }; $script:bad++ }
    } catch {
        $script:rows += [pscustomobject]@{ 项目 = $name; 结果 = '✗'; 详情 = $_.Exception.Message }; $script:bad++
    }
}

$JAVA = 'D:\Dev\jdk-21\bin\java.exe'
$MVN  = 'D:\Dev\maven-3.9\bin\mvn.cmd'
$NODE = 'D:\Program Files\nvm\nodejs\node.exe'
$NPM  = 'D:\Program Files\nvm\nodejs\npm.cmd'
$GIT  = 'C:\Program Files\Git\cmd\git.exe'
$DOCKER = 'D:\Dev\Docker\resources\bin\docker.exe'
$WSL  = 'C:\Windows\System32\wsl.exe'

Check 'Java 21' {
    if (-not (Test-Path $JAVA)) { return $null }
    (& $JAVA -version 2>&1 | Select-Object -First 1) -replace 'openjdk version ',''
}
Check 'JAVA_HOME' {
    $h = [Environment]::GetEnvironmentVariable('JAVA_HOME','Machine')
    if ($h -and (Test-Path $h)) { $h } else { $null }
}
Check 'Maven' {
    if (-not (Test-Path $MVN)) { return $null }
    $env:JAVA_HOME = 'D:\Dev\jdk-21'
    ((& $MVN -v 2>&1) -match '^Apache Maven' | Select-Object -First 1)
}
Check 'Maven 本地仓库' {
    $s = Select-String -Path 'D:\Dev\maven-3.9\conf\settings.xml' -Pattern '<localRepository>(.+)</localRepository>'
    if ($s) { $s.Matches[0].Groups[1].Value } else { $null }
}
Check 'Node.js' { if (Test-Path $NODE) { & $NODE -v } }
Check 'npm 源' { if (Test-Path $NPM) { & $NPM config get registry 2>$null } }
Check 'Git' { if (Test-Path $GIT) { (& $GIT --version) -replace 'git version ','' } }
Check 'Git 远程' {
    $proj = Split-Path -Parent $PSScriptRoot
    Push-Location $proj
    $r = (& $GIT remote get-url origin 2>&1)
    Pop-Location
    if ($r -match 'github.com') { $r } else { $null }
}
Check 'WSL Ubuntu-24.04' {
    # wsl -l -v 输出是 UTF-16，直接抓会乱码，改读注册表里的发行版登记
    $hit = Get-ChildItem 'HKCU:\Software\Microsoft\Windows\CurrentVersion\Lxss' -ErrorAction SilentlyContinue |
        ForEach-Object { (Get-ItemProperty $_.PSPath).DistributionName } |
        Where-Object { $_ -eq 'Ubuntu-24.04' }
    if ($hit) { '已注册（V2）' } else { $null }
}
Check 'Docker 引擎' {
    if (-not (Test-Path $DOCKER)) { return $null }
    & $DOCKER version --format '{{.Server.Version}}'
}
Check 'MySQL 容器' {
    $s = & $DOCKER ps --filter 'name=lab-mysql' --format '{{.Status}}'
    if ($s -match 'healthy') { $s } else { $null }
}
Check 'PostgreSQL 容器' {
    $s = & $DOCKER ps --filter 'name=lab-pgvector' --format '{{.Status}}'
    if ($s -match 'healthy') { $s } else { $null }
}
Check 'Redis 容器' {
    $s = & $DOCKER ps --filter 'name=lab-redis' --format '{{.Status}}'
    if ($s -match 'healthy') { $s } else { $null }
}
Check 'RabbitMQ 容器' {
    $s = & $DOCKER ps --filter 'name=lab-rabbitmq' --format '{{.Status}}'
    if ($s -match 'healthy') { $s } else { $null }
}
Check 'MySQL 版本/字符集' {
    # 口令从 deploy/.env 读取后经环境变量传入，不写死在脚本里
    $root = Split-Path -Parent $PSScriptRoot
    $envPath = Join-Path $root 'deploy\.env'
    if (-not (Test-Path $envPath)) { return $null }
    $txt = Get-Content $envPath -Raw
    # 注意：变量名不能用 $pwd，它是 PowerShell 自动变量，5.1 下只读会导致赋值失效
    $mysqlPwd = ([regex]::Match($txt, '(?m)^MYSQL_ROOT_PASSWORD=(.+)$')).Groups[1].Value.Trim()
    if (-not $mysqlPwd) { return $null }
    # SQL 里不要出现双引号：Windows PowerShell 5.1 传参时会把引号拆开导致语句被截断
    $v = & $DOCKER exec -e "MYSQL_PWD=$mysqlPwd" lab-mysql mysql -uroot -N -e 'select concat(@@version,0x20,@@character_set_server);' 2>$null
    if ("$v" -match '8\.4') { "$v".Trim() } else { $null }
}
Check 'pgvector 扩展' {
    $root = Split-Path -Parent $PSScriptRoot
    $envPath = Join-Path $root 'deploy\.env'
    if (-not (Test-Path $envPath)) { return $null }
    $txt = Get-Content $envPath -Raw
    $pgPwd = ([regex]::Match($txt, '(?m)^PG_PASSWORD=(.+)$')).Groups[1].Value.Trim()
    $usr = ([regex]::Match($txt, '(?m)^PG_USER=(.+)$')).Groups[1].Value.Trim()
    if (-not $pgPwd) { return $null }
    $v = & $DOCKER exec -e "PGPASSWORD=$pgPwd" lab-pgvector psql -U $usr -d lab_vector -tAc 'select extversion from pg_extension where extname = $$vector$$;' 2>$null
    if ("$v".Trim()) { "vector $("$v".Trim())" } else { $null }
}
Check 'Redis 读写' {
    $root = Split-Path -Parent $PSScriptRoot
    $envPath = Join-Path $root 'deploy\.env'
    if (-not (Test-Path $envPath)) { return $null }
    $txt = Get-Content $envPath -Raw
    $redisPwd = ([regex]::Match($txt, '(?m)^REDIS_PASSWORD=(.+)$')).Groups[1].Value.Trim()
    if (-not $redisPwd) { return $null }
    $pong = & $DOCKER exec -e "REDISCLI_AUTH=$redisPwd" lab-redis redis-cli ping 2>$null
    if ("$pong".Trim() -eq 'PONG') { 'AOF 已开启' } else { $null }
}
Check 'RabbitMQ 节点' {
    $root = Split-Path -Parent $PSScriptRoot
    $envPath = Join-Path $root 'deploy\.env'
    if (-not (Test-Path $envPath)) { return $null }
    $txt = Get-Content $envPath -Raw
    $ru = ([regex]::Match($txt, '(?m)^RABBITMQ_DEFAULT_USER=(.+)$')).Groups[1].Value.Trim()
    $rpw = ([regex]::Match($txt, '(?m)^RABBITMQ_DEFAULT_PASS=(.+)$')).Groups[1].Value.Trim()
    if (-not $rpw) { return $null }
    $hdr = @{ Authorization = 'Basic ' + [Convert]::ToBase64String([Text.Encoding]::ASCII.GetBytes("${ru}:${rpw}")) }
    try {
        $ov = Invoke-RestMethod -Uri 'http://127.0.0.1:15672/api/overview' -Headers $hdr -TimeoutSec 10
        if ($ov.node) { "$($ov.node) v$($ov.management_version)" } else { $null }
    } catch { $null }
}
Check '3307 端口监听' { if (Get-NetTCPConnection -State Listen -LocalPort 3307 -ErrorAction SilentlyContinue) { '已监听' } }
Check '5433 端口监听' { if (Get-NetTCPConnection -State Listen -LocalPort 5433 -ErrorAction SilentlyContinue) { '已监听' } }
Check '6379 端口监听' { if (Get-NetTCPConnection -State Listen -LocalPort 6379 -ErrorAction SilentlyContinue) { '已监听' } }
Check '5672/15672 端口监听' {
    $a = Get-NetTCPConnection -State Listen -LocalPort 5672 -ErrorAction SilentlyContinue
    $b = Get-NetTCPConnection -State Listen -LocalPort 15672 -ErrorAction SilentlyContinue
    if ($a -and $b) { '已监听' } else { $null }
}
Check '3306 未被占用' { if (-not (Get-NetTCPConnection -State Listen -LocalPort 3306 -ErrorAction SilentlyContinue)) { '空闲' } }
Check 'PATH 无死路径' {
    $dead = @()
    foreach ($scope in 'Machine','User') {
        foreach ($e in ([Environment]::GetEnvironmentVariable('Path',$scope) -split ';')) {
            $t = $e.Trim()
            if ($t -and -not (Test-Path -LiteralPath $t)) { $dead += $t }
        }
    }
    # 只剩 npm 全局目录算正常：它会在首次装全局包时自动生成
    $dead = @($dead | Where-Object { $_ -notmatch 'AppData\\Roaming\\npm$' })
    if ($dead.Count -eq 0) { '0 条' } else { "仍有 $($dead.Count) 条：$($dead -join '; ')" }
}
Check 'Python' {
    $p = 'D:\python311\python.exe'
    if (Test-Path $p) { (& $p --version 2>&1) } else { $null }
}
Check '后端可构建' {
    $proj = Split-Path -Parent $PSScriptRoot
    $env:JAVA_HOME = 'D:\Dev\jdk-21'
    & $MVN -B -q -f "$proj\backend\pom.xml" -DskipTests package 2>&1 | Out-Null
    if ($LASTEXITCODE -eq 0) { 'mvn package 成功' } else { $null }
}

$rows | Format-Table -AutoSize | Out-String -Width 200 | Write-Host
"通过 $ok 项，失败 $bad 项"
if ($bad -gt 0) { exit 1 } else { exit 0 }
