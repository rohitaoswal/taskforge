#requires -version 5.1
<#
Session C end-to-end verification.

Starts an isolated PostgreSQL container, the API, two workers and a local HTTP
target, then checks retries, timeouts, run history/logs and secret redaction
through the real API. Throwaway credentials are generated in memory, passed
through child-process environment variables and never printed.
#>

param(
    [int]$PostgresPort = 55434,
    [int]$ApiPort = 18084,
    [int]$WorkerPort1 = 18093,
    [int]$WorkerPort2 = 18094,
    [int]$TargetPort = 18100
)

$ErrorActionPreference = 'Stop'
$repoRoot = (Resolve-Path (Join-Path $PSScriptRoot '..')).Path
$projectName = 'taskforge-verify-c-' + ([Guid]::NewGuid().ToString('N').Substring(0, 8))
$tempDir = Join-Path $env:TEMP ('taskforge-verify-c-' + [Guid]::NewGuid().ToString('N').Substring(0, 8))
$script:apiProcesses = @()
$script:workerProcesses = @()
$script:containerId = $null
$script:exitCode = 0
$script:targetTypeLoaded = $false

$envKeys = @(
    'API_PORT', 'WORKER_PORT', 'POSTGRES_DB', 'POSTGRES_USER', 'POSTGRES_PASSWORD',
    'POSTGRES_PORT', 'TASKFORGE_DB_URL', 'TASKFORGE_DB_USERNAME', 'TASKFORGE_DB_PASSWORD',
    'TASKFORGE_JWT_SECRET', 'TASKFORGE_JWT_EXPIRY_SECONDS', 'TASKFORGE_HTTP_ALLOWED_HOSTS',
    'TASKFORGE_SCHEDULER_TICK_INTERVAL_MS', 'TASKFORGE_SCHEDULER_BATCH_SIZE',
    'TASKFORGE_SCHEDULER_TICK_ENABLED', 'TASKFORGE_WORKER_ENABLED',
    'TASKFORGE_WORKER_POLL_INTERVAL', 'TASKFORGE_WORKER_CONCURRENCY',
    'TASKFORGE_WORKER_HEARTBEAT_INTERVAL', 'TASKFORGE_WORKER_LEASE_SECONDS',
    'TASKFORGE_WORKER_REAPER_INTERVAL', 'TASKFORGE_WORKER_REAPER_BATCH_SIZE',
    'TASKFORGE_WORKER_MAX_BACKOFF_SECONDS', 'TASKFORGE_WORKER_VERSION'
)
$savedEnv = @{}
foreach ($key in $envKeys) {
    $savedEnv[$key] = [Environment]::GetEnvironmentVariable($key, 'Process')
}

function Write-Step([string]$message) { Write-Host "[verify] $message" }

function Assert-True([bool]$condition, [string]$message) {
    if (-not $condition) { throw $message }
}

function Assert-Equal($expected, $actual, [string]$message) {
    if ("$expected" -ne "$actual") {
        throw "$message (expected [$expected], got [$actual])"
    }
}

function Assert-NoSecret([string]$text, [string]$secret, [string]$label) {
    if ($null -ne $text -and $text.Contains($secret)) {
        throw "$label leaked a test secret"
    }
}

function Invoke-Compose([string[]]$composeArgs) {
    $previous = $ErrorActionPreference
    $ErrorActionPreference = 'Continue'
    try {
        $output = & docker compose -p $projectName @composeArgs 2>&1
        $exit = $LASTEXITCODE
    } finally {
        $ErrorActionPreference = $previous
    }
    if ($exit -ne 0) { throw "docker compose failed: $($composeArgs -join ' ')" }
    return $output
}

function Invoke-SqlLines([string]$sql) {
    $result = & docker exec $script:containerId psql -U taskforge -d taskforge -t -A -v ON_ERROR_STOP=1 -c $sql 2>$null
    if ($LASTEXITCODE -ne 0) { throw 'Database assertion query failed' }
    return @($result | ForEach-Object { "$_".Trim() } | Where-Object { $_ -ne '' })
}

function Get-ScalarLong([string]$sql) {
    $lines = @(Invoke-SqlLines $sql)
    if ($lines.Count -ne 1) { throw "Expected one scalar row, got $($lines.Count)" }
    return [long]$lines[0]
}

function Wait-ForHealth([int]$port, [int]$timeoutSeconds) {
    $deadline = (Get-Date).AddSeconds($timeoutSeconds)
    while ((Get-Date) -lt $deadline) {
        try {
            $response = Invoke-WebRequest -Uri "http://127.0.0.1:$port/api/health" -UseBasicParsing -TimeoutSec 2
            if ($response.StatusCode -eq 200) {
                $body = $response.Content | ConvertFrom-Json
                if ($body.status -eq 'UP' -and $body.database -eq 'UP') { return }
            }
        } catch { }
        Start-Sleep -Milliseconds 500
    }
    throw "API on port $port did not become healthy within $timeoutSeconds seconds"
}

function Wait-Until([scriptblock]$condition, [int]$timeoutSeconds, [string]$description) {
    $deadline = (Get-Date).AddSeconds($timeoutSeconds)
    while ((Get-Date) -lt $deadline) {
        if (& $condition) { return }
        Start-Sleep -Milliseconds 200
    }
    if (-not (& $condition)) { throw "Timed out waiting for: $description" }
}

function Post-Json([string]$uri, [object]$payload, [hashtable]$headers) {
    $json = $payload | ConvertTo-Json -Depth 10 -Compress
    return Invoke-RestMethod -Method Post -Uri $uri -ContentType 'application/json' -Body $json -Headers $headers
}

function Get-Raw([string]$uri, [hashtable]$headers) {
    return (Invoke-WebRequest -Method Get -Uri $uri -Headers $headers -UseBasicParsing -TimeoutSec 10).Content
}

function Get-Json([string]$uri, [hashtable]$headers) {
    return (Get-Raw $uri $headers | ConvertFrom-Json)
}

function Invoke-Trigger([string]$base, [string]$jobId, [hashtable]$headers) {
    $run = Post-Json "$base/api/jobs/$jobId/trigger" @{} $headers
    Assert-True ($null -ne $run.id) 'Trigger did not return a run id'
    return $run
}

try {
    New-Item -ItemType Directory -Path $tempDir -Force | Out-Null
    $dockerVersion = & docker version --format '{{.Server.Version}}' 2>$null
    if ($LASTEXITCODE -ne 0 -or -not $dockerVersion) { throw 'Docker engine is not available' }

    Write-Step 'Building API and worker boot jars'
    Push-Location $repoRoot
    try {
        & .\gradlew.bat :taskforge-api:bootJar :taskforge-worker:bootJar --no-daemon -q *> (Join-Path $tempDir 'gradle.log')
        if ($LASTEXITCODE -ne 0) { throw 'Gradle bootJar failed' }
    } finally { Pop-Location }

    $apiJar = Get-ChildItem (Join-Path $repoRoot 'taskforge-api\build\libs') -Filter 'taskforge-api-*.jar' |
        Where-Object { $_.Name -notlike '*-plain.jar' } | Sort-Object LastWriteTime -Descending | Select-Object -First 1
    $workerJar = Get-ChildItem (Join-Path $repoRoot 'taskforge-worker\build\libs') -Filter 'taskforge-worker-*.jar' |
        Where-Object { $_.Name -notlike '*-plain.jar' } | Sort-Object LastWriteTime -Descending | Select-Object -First 1
    Assert-True ($null -ne $apiJar) 'API boot jar was not produced'
    Assert-True ($null -ne $workerJar) 'Worker boot jar was not produced'

    $dbPassword = [Guid]::NewGuid().ToString('N') + [Guid]::NewGuid().ToString('N')
    $jwtSecret = [Guid]::NewGuid().ToString('N') + [Guid]::NewGuid().ToString('N') + [Guid]::NewGuid().ToString('N')
    $userPassword = 'Verify!' + [Guid]::NewGuid().ToString('N')
    $secretToken = 'verify-auth-' + [Guid]::NewGuid().ToString('N')
    $secretAuthorization = "Bearer $secretToken"
    $secretPassword = 'verify-pass-' + [Guid]::NewGuid().ToString('N')

    Write-Step 'Starting isolated PostgreSQL'
    $env:POSTGRES_DB = 'taskforge'
    $env:POSTGRES_USER = 'taskforge'
    $env:POSTGRES_PASSWORD = $dbPassword
    $env:POSTGRES_PORT = "$PostgresPort"
    $null = Invoke-Compose @('up', '-d', 'postgres')
    $script:containerId = ((Invoke-Compose @('ps', '-q', 'postgres')) -join "`n").Trim()
    Assert-True ($script:containerId -ne '') 'PostgreSQL container did not start'

    $deadline = (Get-Date).AddSeconds(90)
    $healthy = $false
    while ((Get-Date) -lt $deadline) {
        $status = (& docker inspect --format '{{.State.Health.Status}}' $script:containerId 2>$null)
        if ($status -eq 'healthy') { $healthy = $true; break }
        Start-Sleep -Milliseconds 500
    }
    Assert-True $healthy 'PostgreSQL did not become healthy'

    Add-Type -Path (Join-Path $PSScriptRoot 'verify-session-c-target.cs')
    $script:targetTypeLoaded = $true
    [VerifySessionCTarget]::Start($TargetPort)
    Write-Step "Local HTTP target listening on 127.0.0.1:$TargetPort"

    $env:TASKFORGE_DB_URL = "jdbc:postgresql://127.0.0.1:$PostgresPort/taskforge"
    $env:TASKFORGE_DB_USERNAME = 'taskforge'
    $env:TASKFORGE_DB_PASSWORD = $dbPassword
    $env:TASKFORGE_JWT_SECRET = $jwtSecret
    $env:TASKFORGE_JWT_EXPIRY_SECONDS = '600'
    $env:TASKFORGE_HTTP_ALLOWED_HOSTS = '127.0.0.1'
    $env:TASKFORGE_SCHEDULER_TICK_INTERVAL_MS = '500'
    $env:TASKFORGE_SCHEDULER_BATCH_SIZE = '100'
    $env:TASKFORGE_SCHEDULER_TICK_ENABLED = 'true'
    $env:TASKFORGE_WORKER_ENABLED = 'true'
    $env:TASKFORGE_WORKER_POLL_INTERVAL = '200ms'
    $env:TASKFORGE_WORKER_CONCURRENCY = '2'
    $env:TASKFORGE_WORKER_HEARTBEAT_INTERVAL = '1s'
    $env:TASKFORGE_WORKER_LEASE_SECONDS = '6'
    $env:TASKFORGE_WORKER_REAPER_INTERVAL = '500ms'
    $env:TASKFORGE_WORKER_REAPER_BATCH_SIZE = '20'
    $env:TASKFORGE_WORKER_MAX_BACKOFF_SECONDS = '60'
    $env:TASKFORGE_WORKER_VERSION = 'verify-session-c'

    Write-Step "Starting API on port $ApiPort"
    $env:API_PORT = "$ApiPort"
    $api = Start-Process -FilePath 'java' -ArgumentList @('-jar', $apiJar.FullName) -PassThru -WindowStyle Hidden `
        -RedirectStandardOutput (Join-Path $tempDir 'api.out.log') -RedirectStandardError (Join-Path $tempDir 'api.err.log')
    $script:apiProcesses += $api
    Wait-ForHealth $ApiPort 90

    foreach ($workerPort in @($WorkerPort1, $WorkerPort2)) {
        Write-Step "Starting worker on port $workerPort"
        $env:WORKER_PORT = "$workerPort"
        $worker = Start-Process -FilePath 'java' -ArgumentList @('-jar', $workerJar.FullName) -PassThru -WindowStyle Hidden `
            -RedirectStandardOutput (Join-Path $tempDir "worker-$workerPort.out.log") `
            -RedirectStandardError (Join-Path $tempDir "worker-$workerPort.err.log")
        $script:workerProcesses += $worker
    }
    Wait-Until { (Get-ScalarLong "SELECT COUNT(*) FROM worker WHERE stopped_at IS NULL") -ge 2 } 90 'two workers to register'

    $base = "http://127.0.0.1:$ApiPort"
    $null = Post-Json "$base/api/auth/register" @{ email = 'verify-c@example.com'; password = $userPassword } @{}
    $login = Post-Json "$base/api/auth/login" @{ email = 'verify-c@example.com'; password = $userPassword } @{}
    $headers = @{ Authorization = "Bearer $($login.token)" }

    Write-Step 'Checking retries: always-failing job should end DEAD after 3 attempts'
    $failJob = Post-Json "$base/api/jobs" @{
        name = 'verify-c-fail500'; jobType = 'HTTP'
        params = @{ url = "http://127.0.0.1:$TargetPort/fail500"; method = 'GET' }
        scheduleKind = 'MANUAL'; timeZone = 'UTC'; maxAttempts = 3; retryBackoffSeconds = 1; timeoutSeconds = 5
    } $headers
    $failRun = Invoke-Trigger $base $failJob.id $headers
    Wait-Until { (Get-Json "$base/api/runs/$($failRun.id)" $headers).state -eq 'DEAD' } 40 'always-failing run to end DEAD'
    $failDetail = Get-Json "$base/api/runs/$($failRun.id)" $headers
    Assert-Equal 'DEAD' $failDetail.state 'Always-failing run final state mismatch'
    Assert-Equal 3 $failDetail.attemptCount 'Always-failing run attempt count mismatch'
    Assert-Equal 3 $failDetail.attempts.Count 'Always-failing run attempt rows mismatch'
    for ($index = 0; $index -lt 3; $index++) {
        Assert-Equal ($index + 1) $failDetail.attempts[$index].attemptNo 'Attempt number mismatch'
        Assert-Equal 'FAILED' $failDetail.attempts[$index].status 'Retryable HTTP 500 attempt must be FAILED'
        Assert-True (-not [string]::IsNullOrWhiteSpace($failDetail.attempts[$index].workerId)) 'Attempt has no worker id'
        Assert-True ($null -ne $failDetail.attempts[$index].finishedAt) 'Attempt has no finished timestamp'
    }

    Write-Step 'Checking timeout watchdog while a normal job completes meanwhile'
    $hangJob = Post-Json "$base/api/jobs" @{
        name = 'verify-c-hang'; jobType = 'HTTP'
        params = @{ url = "http://127.0.0.1:$TargetPort/hang"; method = 'GET' }
        scheduleKind = 'MANUAL'; timeZone = 'UTC'; maxAttempts = 1; retryBackoffSeconds = 1; timeoutSeconds = 4
    } $headers
    $normalJob = Post-Json "$base/api/jobs" @{
        name = 'verify-c-ok'; jobType = 'HTTP'
        params = @{ url = "http://127.0.0.1:$TargetPort/ok"; method = 'GET' }
        scheduleKind = 'MANUAL'; timeZone = 'UTC'; maxAttempts = 1; retryBackoffSeconds = 1; timeoutSeconds = 4
    } $headers
    $hangRun = Invoke-Trigger $base $hangJob.id $headers
    Wait-Until { (Get-Json "$base/api/runs/$($hangRun.id)" $headers).state -eq 'RUNNING' } 15 'hanging run to become RUNNING'
    $normalRun = Invoke-Trigger $base $normalJob.id $headers
    Wait-Until { (Get-Json "$base/api/runs/$($normalRun.id)" $headers).state -eq 'SUCCEEDED' } 20 'normal run to succeed during hanging run'
    $normalDetail = Get-Json "$base/api/runs/$($normalRun.id)" $headers
    Wait-Until { (Get-Json "$base/api/runs/$($hangRun.id)" $headers).state -eq 'DEAD' } 25 'hanging run to time out and end DEAD'
    $hangDetail = Get-Json "$base/api/runs/$($hangRun.id)" $headers
    Assert-Equal 'TIMED_OUT' $hangDetail.attempts[0].status 'Hanging attempt must end TIMED_OUT'
    Assert-True ([DateTimeOffset]$normalDetail.finishedAt -lt [DateTimeOffset]$hangDetail.finishedAt) 'Normal job did not finish while hanging job was still running'

    Write-Step 'Checking fail-twice-then-succeed reaches SUCCEEDED on attempt 3'
    $flakyJob = Post-Json "$base/api/jobs" @{
        name = 'verify-c-flaky'; jobType = 'HTTP'
        params = @{ url = "http://127.0.0.1:$TargetPort/flaky"; method = 'GET' }
        scheduleKind = 'MANUAL'; timeZone = 'UTC'; maxAttempts = 3; retryBackoffSeconds = 1; timeoutSeconds = 5
    } $headers
    $flakyRun = Invoke-Trigger $base $flakyJob.id $headers
    Wait-Until { (Get-Json "$base/api/runs/$($flakyRun.id)" $headers).state -eq 'SUCCEEDED' } 35 'flaky run to succeed on attempt 3'
    $flakyDetail = Get-Json "$base/api/runs/$($flakyRun.id)" $headers
    Assert-Equal 3 $flakyDetail.attempts.Count 'Flaky run must have three attempts'
    Assert-Equal 'FAILED' $flakyDetail.attempts[0].status 'Flaky attempt 1 must be FAILED'
    Assert-Equal 'FAILED' $flakyDetail.attempts[1].status 'Flaky attempt 2 must be FAILED'
    Assert-Equal 'SUCCEEDED' $flakyDetail.attempts[2].status 'Flaky attempt 3 must be SUCCEEDED'
    Assert-Equal 3 ([VerifySessionCTarget]::HitCount($flakyRun.id)) 'Flaky run target hit count mismatch'

    Write-Step 'Checking secrets are redacted in API responses and run_log'
    $secretJob = Post-Json "$base/api/jobs" @{
        name = 'verify-c-secrets'; jobType = 'HTTP'
        params = @{
            url = "http://127.0.0.1:$TargetPort/ok"; method = 'GET'
            headers = @{ Authorization = $secretAuthorization }
            password = $secretPassword
        }
        scheduleKind = 'MANUAL'; timeZone = 'UTC'; maxAttempts = 1; retryBackoffSeconds = 1; timeoutSeconds = 5
    } $headers
    $secretRun = Invoke-Trigger $base $secretJob.id $headers
    Wait-Until { (Get-Json "$base/api/runs/$($secretRun.id)" $headers).state -eq 'SUCCEEDED' } 20 'secret-bearing run to succeed'
    $secretJobRaw = Get-Raw "$base/api/jobs/$($secretJob.id)" $headers
    $secretRunsRaw = Get-Raw "$base/api/jobs/$($secretJob.id)/runs?size=1000" $headers
    $secretDetailRaw = Get-Raw "$base/api/runs/$($secretRun.id)" $headers
    $secretLogsRaw = Get-Raw "$base/api/runs/$($secretRun.id)/logs?size=1000" $headers
    foreach ($pair in @(
        @('job response', $secretJobRaw), @('run history response', $secretRunsRaw),
        @('run detail response', $secretDetailRaw), @('run logs response', $secretLogsRaw)
    )) {
        Assert-NoSecret $pair[1] $secretToken "$($pair[0]) (authorization token)"
        Assert-NoSecret $pair[1] $secretPassword "$($pair[0]) (password)"
    }
    $dbLeaks = Get-ScalarLong "SELECT COUNT(*) FROM run_log WHERE message LIKE '%$secretToken%' OR message LIKE '%$secretPassword%'"
    Assert-Equal 0 $dbLeaks 'run_log contains a test secret'

    Write-Step 'Checking run history ordering, filters, paging, detail and ordered logs'
    $secondNormalRun = Invoke-Trigger $base $normalJob.id $headers
    Wait-Until { (Get-Json "$base/api/runs/$($secondNormalRun.id)" $headers).state -eq 'SUCCEEDED' } 20 'second normal run to succeed'
    $normalHistory = Get-Json "$base/api/jobs/$($normalJob.id)/runs?size=1000" $headers
    Assert-Equal 100 $normalHistory.size 'Page-size cap mismatch'
    Assert-Equal 2 $normalHistory.totalElements 'Normal job history count mismatch'
    Assert-Equal $secondNormalRun.id $normalHistory.content[0].id 'Run history is not newest first'
    Assert-Equal $normalRun.id $normalHistory.content[1].id 'Run history second item mismatch'
    $succeededOnly = Get-Json "$base/api/jobs/$($normalJob.id)/runs?state=SUCCEEDED" $headers
    Assert-Equal 2 $succeededOnly.totalElements 'Run history state filter mismatch'
    $deadOnly = Get-Json "$base/api/jobs/$($failJob.id)/runs?state=DEAD" $headers
    Assert-Equal 1 $deadOnly.totalElements 'DEAD state filter mismatch'

    Wait-Until { (Get-Json "$base/api/runs/$($normalRun.id)/logs?size=100" $headers).totalElements -ge 3 } 5 'at least three ordered logs'
    $logPageOne = Get-Json "$base/api/runs/$($normalRun.id)/logs?page=0&size=2" $headers
    $logPageTwo = Get-Json "$base/api/runs/$($normalRun.id)/logs?page=1&size=2" $headers
    Assert-Equal 2 $logPageOne.content.Count 'First log page size mismatch'
    Assert-True ($logPageOne.content[0].id -lt $logPageOne.content[1].id) 'Logs are not ordered ascending'
    Assert-True ($logPageTwo.content.Count -ge 1) 'Second log page is empty'
    Assert-True ($logPageOne.content[1].id -lt $logPageTwo.content[0].id) 'Log paging order is wrong'

    Write-Step 'PASS: retries, timeout watchdog, run history/logs and redaction verified'
    Write-Host "[verify] always-failing attempts=3 DEAD; timed-out attempt=TIMED_OUT with normal job completed meanwhile; flaky attempts=3 SUCCEEDED; plus history, filters, ordered logs and zero secret leaks"
} catch {
    Write-Host "[verify] FAIL: $($_.Exception.Message)"
    $script:exitCode = 1
} finally {
    if ($script:targetTypeLoaded) { try { [VerifySessionCTarget]::Stop() } catch { } }
    foreach ($process in $script:workerProcesses) {
        try { if ($process -and -not $process.HasExited) { Stop-Process -Id $process.Id -Force -ErrorAction SilentlyContinue } } catch { }
    }
    foreach ($process in $script:apiProcesses) {
        try { if ($process -and -not $process.HasExited) { Stop-Process -Id $process.Id -Force -ErrorAction SilentlyContinue } } catch { }
    }
    try {
        if ($script:containerId) {
            $previous = $ErrorActionPreference
            $ErrorActionPreference = 'Continue'
            try { $null = & docker compose -p $projectName down -v --remove-orphans 2>$null } finally { $ErrorActionPreference = $previous }
        }
    } catch { }
    if (Test-Path $tempDir) { Remove-Item -LiteralPath $tempDir -Recurse -Force -ErrorAction SilentlyContinue }
    foreach ($key in $envKeys) {
        $previous = $savedEnv[$key]
        if ($null -eq $previous) { [Environment]::SetEnvironmentVariable($key, $null, 'Process') }
        else { [Environment]::SetEnvironmentVariable($key, $previous, 'Process') }
    }
}

exit $script:exitCode
