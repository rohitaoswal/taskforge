#requires -version 5.1
<#
Session E end-to-end verification.

Starts isolated PostgreSQL, the API, one worker, a local HTTP target and a stub
Ollama /api/chat server. It verifies disabled-by-default behavior, stored AI
diagnosis, secret-safe prompts and scheduler independence when Ollama is down.
Throwaway credentials are generated in memory and never printed.
#>

param(
    [int]$PostgresPort = 55436,
    [int]$ApiPort = 18086,
    [int]$WorkerPort = 18097,
    [int]$TargetPort = 18201,
    [int]$StubPort = 18202
)

$ErrorActionPreference = 'Stop'
$repoRoot = (Resolve-Path (Join-Path $PSScriptRoot '..')).Path
$projectName = 'taskforge-verify-e-' + ([Guid]::NewGuid().ToString('N').Substring(0, 8))
$tempDir = Join-Path $env:TEMP ('taskforge-verify-e-' + [Guid]::NewGuid().ToString('N').Substring(0, 8))
$script:apiProcesses = @()
$script:workerProcesses = @()
$script:containerId = $null
$script:exitCode = 0
$script:serversLoaded = $false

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

function Write-Step([string]$message) { Write-Host "[verify] $message" }
function Assert-True([bool]$condition, [string]$message) { if (-not $condition) { throw $message } }
function Assert-Equal($expected, $actual, [string]$message) {
    if ("$expected" -ne "$actual") { throw "$message (expected [$expected], got [$actual])" }
}
function Assert-NoSecret([string]$text, [string]$secret, [string]$label) {
    if ($null -ne $text -and $text.Contains($secret)) { throw "$label leaked a test secret" }
}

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
        Start-Sleep -Milliseconds 200
    }
    if (-not (& $condition)) { throw "Timed out waiting for: $description" }
}

function Post-Json([string]$uri, [object]$payload, [hashtable]$headers) {
    $json = $payload | ConvertTo-Json -Depth 10 -Compress
    return Invoke-RestMethod -Method Post -Uri $uri -ContentType 'application/json' -Body $json -Headers $headers
}

function Get-Json([string]$uri, [hashtable]$headers) {
    return (Invoke-WebRequest -Method Get -Uri $uri -Headers $headers -UseBasicParsing -TimeoutSec 10).Content | ConvertFrom-Json
}

function Invoke-Trigger([string]$base, [string]$jobId, [hashtable]$headers) {
    $run = Post-Json "$base/api/jobs/$jobId/trigger" @{} $headers
    Assert-True ($null -ne $run.id) 'Trigger did not return a run id'
    return $run
}

function Invoke-ExpectError(
    [string]$uri, [object]$payload, [hashtable]$headers, [int[]]$expectedStatuses) {
    $parameters = @{ Method = 'Post'; Uri = $uri; Headers = $headers; UseBasicParsing = $true; TimeoutSec = 20 }
    if ($null -ne $payload) {
        $parameters.ContentType = 'application/json'
        $parameters.Body = ($payload | ConvertTo-Json -Depth 10 -Compress)
    }
    try {
        $null = Invoke-WebRequest @parameters
        throw "Expected HTTP $($expectedStatuses -join '/') but the request succeeded"
    } catch {
        if ($_.Exception -is [System.Net.WebException]) {
            $response = $_.Exception.Response
            $code = [int]$response.StatusCode
            $reader = New-Object System.IO.StreamReader($response.GetResponseStream())
            $raw = $reader.ReadToEnd()
            if ($expectedStatuses -notcontains $code) {
                throw "Expected HTTP $($expectedStatuses -join '/'), got $code"
            }
            return ($raw | ConvertFrom-Json)
        }
        throw
    }
}

function Start-Api([string]$aiEnabled) {
    $env:TASKFORGE_AI_ENABLED = $aiEnabled
    $api = Start-Process -FilePath 'java' -ArgumentList @('-jar', $apiJar.FullName) -PassThru -WindowStyle Hidden `
        -RedirectStandardOutput (Join-Path $tempDir "api-$aiEnabled.out.log") `
        -RedirectStandardError (Join-Path $tempDir "api-$aiEnabled.err.log")
    $script:apiProcesses += $api
    Wait-ForHealth $ApiPort 90
    return $api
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
    $jobSecretToken = 'Bearer verify-e-token-' + [Guid]::NewGuid().ToString('N')
    $jobSecretPassword = 'verify-e-password-' + [Guid]::NewGuid().ToString('N')
    $stubTextMarker = 'Likely cause: the target returned HTTP 500'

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
    $script:serversLoaded = $true
    [VerifySessionETarget]::Start($TargetPort)
    [VerifySessionEOllamaStub]::Start($StubPort)
    Write-Step "Local target on 127.0.0.1:$TargetPort and Ollama stub on 127.0.0.1:$StubPort"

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
    $env:TASKFORGE_WORKER_VERSION = 'verify-session-e'
    $env:TASKFORGE_AI_BASE_URL = "http://127.0.0.1:$StubPort"
    $env:TASKFORGE_AI_MODEL = 'stub-model'
    $env:TASKFORGE_AI_TIMEOUT = '5s'
    $env:TASKFORGE_AI_COOLDOWN = '0s'
    $env:TASKFORGE_AI_MAX_INPUT_BYTES = '8192'
    $env:TASKFORGE_AI_MAX_OUTPUT_CHARS = '4000'
    $env:TASKFORGE_AI_MAX_LOG_LINES = '100'

    Write-Step 'Starting API with AI disabled (default)'
    $env:API_PORT = "$ApiPort"
    $api = Start-Api 'false'

    $base = "http://127.0.0.1:$ApiPort"
    $null = Post-Json "$base/api/auth/register" @{ email = 'verify-e@example.com'; password = $userPassword } @{}
    $login = Post-Json "$base/api/auth/login" @{ email = 'verify-e@example.com'; password = $userPassword } @{}
    $headers = @{ Authorization = "Bearer $($login.token)" }

    Write-Step "Starting worker on port $WorkerPort"
    $env:WORKER_PORT = "$WorkerPort"
    $worker = Start-Process -FilePath 'java' -ArgumentList @('-jar', $workerJar.FullName) -PassThru -WindowStyle Hidden `
        -RedirectStandardOutput (Join-Path $tempDir 'worker.out.log') `
        -RedirectStandardError (Join-Path $tempDir 'worker.err.log')
    $script:workerProcesses += $worker
    Wait-Until { (Get-ScalarLong "SELECT COUNT(*) FROM worker WHERE stopped_at IS NULL") -ge 1 } 90 'worker to register'

    Write-Step 'Creating an always-failing job and waiting for DEAD'
    $failJob = Post-Json "$base/api/jobs" @{
        name = 'verify-e-failing'; jobType = 'HTTP'
        params = @{
            url = "http://127.0.0.1:$TargetPort/fail500"
            method = 'POST'
            body = 'payload'
            password = $jobSecretPassword
            headers = @{ Authorization = $jobSecretToken; 'X-Api-Key' = $jobSecretPassword }
        }
        scheduleKind = 'MANUAL'; timeZone = 'UTC'; maxAttempts = 2; retryBackoffSeconds = 1; timeoutSeconds = 5
    } $headers
    $failRun = Invoke-Trigger $base $failJob.id $headers
    Wait-Until { (Get-Json "$base/api/runs/$($failRun.id)" $headers).state -eq 'DEAD' } 45 'failing job to become DEAD'

    Write-Step 'Checking diagnosis endpoint reports not enabled while AI is off'
    $disabled = Invoke-ExpectError "$base/api/runs/$($failRun.id)/diagnosis" @{} $headers @(503)
    Assert-Equal 'AI_DIAGNOSIS_DISABLED' $disabled.code 'Disabled diagnosis error code'
    Assert-Equal 'AI diagnosis is not enabled' $disabled.message 'Disabled diagnosis message'
    Assert-Equal 0 ([VerifySessionEOllamaStub]::RequestCount) 'Disabled AI must not call the model'
    Write-Host '[verify] AI disabled by default: not-enabled response, model calls=0'

    Write-Step 'Restarting API with AI enabled against the local Ollama stub'
    Stop-Process -Id $api.Id -Force
    $null = $api.WaitForExit(10000)
    $null = Start-Api 'true'

    $diagnosis = Post-Json "$base/api/runs/$($failRun.id)/diagnosis" @{} $headers
    Assert-Equal 'SUCCEEDED' $diagnosis.status 'Diagnosis must succeed with the stub'
    Assert-True ($diagnosis.diagnosisText.Contains($stubTextMarker)) 'Diagnosis did not contain the stub text'
    Assert-True ([VerifySessionEOllamaStub]::RequestCount -ge 1) 'Ollama stub did not receive a chat request'
    $captured = [VerifySessionEOllamaStub]::LastRequest
    Assert-True ($captured.Contains('<untrusted_run_data>')) 'Prompt did not delimit untrusted run data'
    Assert-True (-not $captured.Contains('Likely cause: the target returned HTTP 500')) 'Stub echoed into its own request unexpectedly'
    Assert-NoSecret $captured $jobSecretToken 'Ollama request (job Authorization value)'
    Assert-NoSecret $captured $jobSecretPassword 'Ollama request (job password)'
    Assert-NoSecret $captured $login.token 'Ollama request (API JWT)'
    Assert-NoSecret $captured $userPassword 'Ollama request (user password)'
    Write-Host "[verify] Stub diagnosis=SUCCEEDED; prompt secrets=0; request bytes=$($captured.Length)"

    Write-Step 'Stopping Ollama stub and checking clean failure while CRON still runs'
    [VerifySessionEOllamaStub]::Stop()

    $secondFailJob = Post-Json "$base/api/jobs" @{
        name = 'verify-e-failing-2'; jobType = 'HTTP'
        params = @{ url = "http://127.0.0.1:$TargetPort/fail500"; method = 'GET' }
        scheduleKind = 'MANUAL'; timeZone = 'UTC'; maxAttempts = 1; retryBackoffSeconds = 1; timeoutSeconds = 5
    } $headers
    $secondRun = Invoke-Trigger $base $secondFailJob.id $headers
    Wait-Until { (Get-Json "$base/api/runs/$($secondRun.id)" $headers).state -eq 'DEAD' } 30 'second failing job to become DEAD'
    $failedDiagnosis = Invoke-ExpectError "$base/api/runs/$($secondRun.id)/diagnosis" @{} $headers @(502, 504)
    Assert-True ($failedDiagnosis.code -eq 'DIAGNOSIS_FAILED' -or $failedDiagnosis.code -eq 'DIAGNOSIS_TIMEOUT') 'Ollama outage did not return a clean diagnosis error'

    $cronJob = Post-Json "$base/api/jobs" @{
        name = 'verify-e-cron'; jobType = 'HTTP'
        params = @{ url = "http://127.0.0.1:$TargetPort/ok"; method = 'GET' }
        scheduleKind = 'CRON'; cronExpression = '*/2 * * * * *'; timeZone = 'UTC'
        maxAttempts = 1; retryBackoffSeconds = 1; timeoutSeconds = 5
    } $headers
    Wait-Until {
        $runs = Get-Json "$base/api/jobs/$($cronJob.id)/runs?size=20" $headers
        @($runs.content | Where-Object { $_.state -eq 'SUCCEEDED' }).Count -ge 1
    } 30 'CRON job to run while AI is unavailable'
    $cronRuns = Get-Json "$base/api/jobs/$($cronJob.id)/runs?size=20" $headers
    $scheduledValues = @($cronRuns.content | ForEach-Object { $_.scheduledFor })
    $uniqueScheduled = @($scheduledValues | Select-Object -Unique)
    Assert-Equal $scheduledValues.Count $uniqueScheduled.Count 'CRON materialized duplicate scheduled_for instants'
    Write-Host "[verify] Ollama down: diagnosis error=$($failedDiagnosis.code); CRON succeeded runs=$($scheduledValues.Count)"

    Write-Step 'PASS: AI disabled/enabled, redaction, outage and scheduler independence verified'
} catch {
    Write-Host "[verify] FAIL: $($_.Exception.Message)"
    $script:exitCode = 1
} finally {
    if ($script:serversLoaded) {
        try { [VerifySessionEOllamaStub]::Stop() } catch { }
        try { [VerifySessionETarget]::Stop() } catch { }
    }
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
            try { $null = & docker compose -p $projectName down -v --remove-orphans 2>$null }
            finally { $ErrorActionPreference = $previous }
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
