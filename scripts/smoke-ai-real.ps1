#requires -version 5.1
<#
Manual real-model smoke check for AI diagnosis.

Not part of CI or the Gradle test suite. Starts isolated PostgreSQL, the API,
one worker and a local failing HTTP target, points the API at local Ollama and
prints the resulting diagnosis. Throwaway credentials are generated in memory
and never printed.
#>

param(
    [string]$Model = 'gemma2:2b',
    [int]$DiagnosisTimeoutSeconds = 60,
    [int]$PostgresPort = 55437,
    [int]$ApiPort = 18087,
    [int]$WorkerPort = 18098,
    [int]$TargetPort = 18211,
    [string]$OllamaBaseUrl = 'http://127.0.0.1:11434',
    [switch]$KeepTemp
)

$ErrorActionPreference = 'Stop'
$repoRoot = (Resolve-Path (Join-Path $PSScriptRoot '..')).Path
$projectName = 'taskforge-smoke-ai-' + ([Guid]::NewGuid().ToString('N').Substring(0, 8))
$tempDir = Join-Path $env:TEMP ('taskforge-smoke-ai-' + [Guid]::NewGuid().ToString('N').Substring(0, 8))
$script:apiProcesses = @()
$script:workerProcesses = @()
$script:containerId = $null
$script:exitCode = 0
$script:targetLoaded = $false
$script:ollamaProcess = $null

$envKeys = @(
    'API_PORT', 'WORKER_PORT', 'POSTGRES_DB', 'POSTGRES_USER', 'POSTGRES_PASSWORD',
    'POSTGRES_PORT', 'TASKFORGE_DB_URL', 'TASKFORGE_DB_USERNAME', 'TASKFORGE_DB_PASSWORD',
    'TASKFORGE_JWT_SECRET', 'TASKFORGE_JWT_EXPIRY_SECONDS', 'TASKFORGE_HTTP_ALLOWED_HOSTS',
    'TASKFORGE_SCHEDULER_TICK_INTERVAL_MS', 'TASKFORGE_SCHEDULER_BATCH_SIZE',
    'TASKFORGE_SCHEDULER_TICK_ENABLED', 'TASKFORGE_WORKER_ENABLED',
    'TASKFORGE_WORKER_POLL_INTERVAL', 'TASKFORGE_WORKER_CONCURRENCY',
    'TASKFORGE_WORKER_HEARTBEAT_INTERVAL', 'TASKFORGE_WORKER_LEASE_SECONDS',
    'TASKFORGE_WORKER_REAPER_INTERVAL', 'TASKFORGE_WORKER_REAPER_BATCH_SIZE',
    'TASKFORGE_WORKER_MAX_BACKOFF_SECONDS', 'TASKFORGE_WORKER_VERSION',
    'TASKFORGE_HTTP_ALLOW_PRIVATE_TARGETS', 'TASKFORGE_WORKER_MAX_ABANDONED_THREADS',
    'TASKFORGE_WORKER_HEARTBEAT_STALE_AFTER', 'TASKFORGE_AI_ENABLED',
    'TASKFORGE_AI_BASE_URL', 'TASKFORGE_AI_MODEL', 'TASKFORGE_AI_TIMEOUT',
    'TASKFORGE_AI_COOLDOWN', 'TASKFORGE_AI_MAX_INPUT_BYTES',
    'TASKFORGE_AI_MAX_OUTPUT_CHARS', 'TASKFORGE_AI_MAX_LOG_LINES'
)
$savedEnv = @{}
foreach ($key in $envKeys) {
    $savedEnv[$key] = [Environment]::GetEnvironmentVariable($key, 'Process')
}

function Write-Step([string]$message) { Write-Host "[smoke] $message" }
function Assert-True([bool]$condition, [string]$message) { if (-not $condition) { throw $message } }

function Invoke-Compose([string[]]$composeArgs) {
    $previous = $ErrorActionPreference
    $ErrorActionPreference = 'Continue'
    try { $output = & docker compose -p $projectName @composeArgs 2>&1; $exit = $LASTEXITCODE }
    finally { $ErrorActionPreference = $previous }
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
        Start-Sleep -Milliseconds 250
    }
    if (-not (& $condition)) { throw "Timed out waiting for: $description" }
}

function Post-Json([string]$uri, [object]$payload, [hashtable]$headers, [int]$timeoutSeconds = 120) {
    $json = $payload | ConvertTo-Json -Depth 10 -Compress
    return Invoke-RestMethod -Method Post -Uri $uri -ContentType 'application/json' -Body $json -Headers $headers -TimeoutSec $timeoutSeconds
}

function Get-Json([string]$uri, [hashtable]$headers) {
    return (Invoke-WebRequest -Method Get -Uri $uri -Headers $headers -UseBasicParsing -TimeoutSec 10).Content | ConvertFrom-Json
}

function Ensure-Ollama {
    try {
        $response = Invoke-WebRequest -Uri "$OllamaBaseUrl/api/tags" -UseBasicParsing -TimeoutSec 3
        if ($response.StatusCode -eq 200) { return }
    } catch { }

    Write-Step 'Ollama service is not running; attempting to start it'
    $ollamaCommand = Get-Command ollama -ErrorAction SilentlyContinue
    if ($null -eq $ollamaCommand) { throw 'Ollama is not installed or not on PATH' }
    $script:ollamaProcess = Start-Process -FilePath $ollamaCommand.Source -ArgumentList @('serve') -PassThru -WindowStyle Hidden
    Wait-Until {
        try {
            (Invoke-WebRequest -Uri "$OllamaBaseUrl/api/tags" -UseBasicParsing -TimeoutSec 2).StatusCode -eq 200
        } catch { $false }
    } 30 'local Ollama service to become ready'
}

try {
    New-Item -ItemType Directory -Path $tempDir -Force | Out-Null
    $dockerVersion = & docker version --format '{{.Server.Version}}' 2>$null
    if ($LASTEXITCODE -ne 0 -or -not $dockerVersion) { throw 'Docker engine is not available' }
    Ensure-Ollama

    $installed = (& ollama list 2>$null | Out-String)
    if ($installed -notmatch [regex]::Escape($Model)) {
        throw "Ollama model '$Model' is not installed"
    }

    Write-Step "Building API and worker boot jars for model $Model"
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
    $fakeSecret = 'fake-secret-' + [Guid]::NewGuid().ToString('N')
    $maxOutputChars = 2000

    Write-Step 'Starting isolated PostgreSQL'
    $env:POSTGRES_DB = 'taskforge'
    $env:POSTGRES_USER = 'taskforge'
    $env:POSTGRES_PASSWORD = $dbPassword
    $env:POSTGRES_PORT = "$PostgresPort"
    $null = Invoke-Compose @('up', '-d', 'postgres')
    $script:containerId = ((Invoke-Compose @('ps', '-q', 'postgres')) -join "`n").Trim()
    Assert-True ($script:containerId -ne '') 'PostgreSQL container did not start'
    Wait-Until {
        $status = (& docker inspect --format '{{.State.Health.Status}}' $script:containerId 2>$null)
        $status -eq 'healthy'
    } 90 'PostgreSQL to become healthy'

    Add-Type -Path (Join-Path $PSScriptRoot 'verify-session-e-servers.cs')
    $script:targetLoaded = $true
    [VerifySessionETarget]::Start($TargetPort)
    Write-Step "Local failing HTTP target listening on 127.0.0.1:$TargetPort"

    $env:TASKFORGE_DB_URL = "jdbc:postgresql://127.0.0.1:$PostgresPort/taskforge"
    $env:TASKFORGE_DB_USERNAME = 'taskforge'
    $env:TASKFORGE_DB_PASSWORD = $dbPassword
    $env:TASKFORGE_JWT_SECRET = $jwtSecret
    $env:TASKFORGE_JWT_EXPIRY_SECONDS = '600'
    $env:TASKFORGE_HTTP_ALLOWED_HOSTS = '127.0.0.1'
    $env:TASKFORGE_HTTP_ALLOW_PRIVATE_TARGETS = 'true'
    $env:TASKFORGE_SCHEDULER_TICK_INTERVAL_MS = '500'
    $env:TASKFORGE_SCHEDULER_BATCH_SIZE = '100'
    $env:TASKFORGE_SCHEDULER_TICK_ENABLED = 'true'
    $env:TASKFORGE_WORKER_ENABLED = 'true'
    $env:TASKFORGE_WORKER_POLL_INTERVAL = '200ms'
    $env:TASKFORGE_WORKER_CONCURRENCY = '2'
    $env:TASKFORGE_WORKER_HEARTBEAT_INTERVAL = '1s'
    $env:TASKFORGE_WORKER_HEARTBEAT_STALE_AFTER = '3s'
    $env:TASKFORGE_WORKER_LEASE_SECONDS = '5'
    $env:TASKFORGE_WORKER_REAPER_INTERVAL = '500ms'
    $env:TASKFORGE_WORKER_REAPER_BATCH_SIZE = '20'
    $env:TASKFORGE_WORKER_MAX_BACKOFF_SECONDS = '2'
    $env:TASKFORGE_WORKER_MAX_ABANDONED_THREADS = '4'
    $env:TASKFORGE_WORKER_VERSION = 'smoke-ai-real'
    $env:TASKFORGE_AI_ENABLED = 'true'
    $env:TASKFORGE_AI_BASE_URL = $OllamaBaseUrl
    $env:TASKFORGE_AI_MODEL = $Model
    $env:TASKFORGE_AI_TIMEOUT = "$($DiagnosisTimeoutSeconds)s"
    $env:TASKFORGE_AI_COOLDOWN = '0s'
    $env:TASKFORGE_AI_MAX_INPUT_BYTES = '8192'
    $env:TASKFORGE_AI_MAX_OUTPUT_CHARS = "$maxOutputChars"
    $env:TASKFORGE_AI_MAX_LOG_LINES = '100'

    Write-Step "Starting API on port $ApiPort with AI enabled (timeout ${DiagnosisTimeoutSeconds}s)"
    $env:API_PORT = "$ApiPort"
    $api = Start-Process -FilePath 'java' -ArgumentList @('-jar', $apiJar.FullName) -PassThru -WindowStyle Hidden `
        -RedirectStandardOutput (Join-Path $tempDir 'api.out.log') -RedirectStandardError (Join-Path $tempDir 'api.err.log')
    $script:apiProcesses += $api
    Wait-ForHealth $ApiPort 90

    Write-Step "Starting worker on port $WorkerPort"
    $env:WORKER_PORT = "$WorkerPort"
    $worker = Start-Process -FilePath 'java' -ArgumentList @('-jar', $workerJar.FullName) -PassThru -WindowStyle Hidden `
        -RedirectStandardOutput (Join-Path $tempDir 'worker.out.log') -RedirectStandardError (Join-Path $tempDir 'worker.err.log')
    $script:workerProcesses += $worker
    Wait-Until { (Get-ScalarLong "SELECT COUNT(*) FROM worker WHERE stopped_at IS NULL") -ge 1 } 90 'worker to register'

    $base = "http://127.0.0.1:$ApiPort"
    $null = Post-Json "$base/api/auth/register" @{ email = 'smoke-ai@example.com'; password = $userPassword } @{}
    $login = Post-Json "$base/api/auth/login" @{ email = 'smoke-ai@example.com'; password = $userPassword } @{}
    $headers = @{ Authorization = "Bearer $($login.token)" }

    $failJob = Post-Json "$base/api/jobs" @{
        name = 'smoke-ai-failing'; jobType = 'HTTP'
        params = @{
            url = "http://127.0.0.1:$TargetPort/fail500"
            method = 'POST'
            body = 'checkout payload for smoke test'
            password = $fakeSecret
            headers = @{ Authorization = "Bearer $fakeSecret"; 'X-Api-Key' = $fakeSecret }
        }
        scheduleKind = 'MANUAL'; timeZone = 'UTC'; maxAttempts = 2; retryBackoffSeconds = 1; timeoutSeconds = 5
    } $headers
    $run = Post-Json "$base/api/jobs/$($failJob.id)/trigger" @{} $headers
    Wait-Until { (Get-Json "$base/api/runs/$($run.id)" $headers).state -eq 'DEAD' } 45 'failing job to become DEAD'

    Write-Step 'Requesting real-model diagnosis'
    $stopwatch = [System.Diagnostics.Stopwatch]::StartNew()
    $diagnosis = Post-Json "$base/api/runs/$($run.id)/diagnosis" @{} $headers ($DiagnosisTimeoutSeconds + 30)
    $stopwatch.Stop()
    $elapsed = [Math]::Round($stopwatch.Elapsed.TotalSeconds, 2)

    Assert-True ($diagnosis.status -eq 'SUCCEEDED') 'Real-model diagnosis did not succeed'
    Assert-True ($null -ne $diagnosis.diagnosisText -and $diagnosis.diagnosisText.Trim().Length -gt 0) 'Diagnosis was empty'
    Assert-True ($diagnosis.diagnosisText.Length -le $maxOutputChars) 'Diagnosis exceeded the output size cap'
    Assert-True (-not $diagnosis.diagnosisText.Contains($fakeSecret)) 'Fake job secret appeared in the diagnosis'
    Assert-True ($elapsed -lt $DiagnosisTimeoutSeconds) "Diagnosis took $elapsed seconds, exceeding the configured timeout"

    Write-Host "[smoke] model=$Model elapsed_seconds=$elapsed chars=$($diagnosis.diagnosisText.Length) secret_absent=true"
    Write-Host '----- DIAGNOSIS BEGIN -----'
    Write-Host $diagnosis.diagnosisText
    Write-Host '----- DIAGNOSIS END -----'
} catch {
    Write-Host "[smoke] FAIL: $($_.Exception.Message)"
    $script:exitCode = 1
} finally {
    if ($script:targetLoaded) { try { [VerifySessionETarget]::Stop() } catch { } }
    foreach ($process in $script:workerProcesses) {
        try { if ($process -and -not $process.HasExited) { Stop-Process -Id $process.Id -Force -ErrorAction SilentlyContinue } } catch { }
    }
    foreach ($process in $script:apiProcesses) {
        try { if ($process -and -not $process.HasExited) { Stop-Process -Id $process.Id -Force -ErrorAction SilentlyContinue } } catch { }
    }
    if ($script:ollamaProcess -and -not $script:ollamaProcess.HasExited) {
        try { Stop-Process -Id $script:ollamaProcess.Id -Force -ErrorAction SilentlyContinue } catch { }
    }
    try {
        if ($script:containerId) {
            $previous = $ErrorActionPreference
            $ErrorActionPreference = 'Continue'
            try { $null = & docker compose -p $projectName down -v --remove-orphans 2>$null }
            finally { $ErrorActionPreference = $previous }
        }
    } catch { }
    if ($KeepTemp) {
        Write-Host "[smoke] kept temporary logs in $tempDir"
    } elseif (Test-Path $tempDir) {
        Remove-Item -LiteralPath $tempDir -Recurse -Force -ErrorAction SilentlyContinue
    }
    foreach ($key in $envKeys) {
        $previous = $savedEnv[$key]
        if ($null -eq $previous) { [Environment]::SetEnvironmentVariable($key, $null, 'Process') }
        else { [Environment]::SetEnvironmentVariable($key, $previous, 'Process') }
    }
}

exit $script:exitCode
