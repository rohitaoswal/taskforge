#requires -version 5.1
<#
Session F end-to-end verification.

Builds the production frontend, starts isolated PostgreSQL, the API, one worker,
an allow-listed local HTTP target and the built frontend on a different origin,
then runs the Playwright browser journey against them. Throwaway credentials
are generated in memory and never printed.
#>

param(
    [int]$PostgresPort = 55437,
    [int]$ApiPort = 18087,
    [int]$WorkerPort = 18098,
    [int]$TargetPort = 18203,
    [int]$FrontendPort = 15173
)

$ErrorActionPreference = 'Stop'
$repoRoot = (Resolve-Path (Join-Path $PSScriptRoot '..')).Path
$frontendDir = Join-Path $repoRoot 'frontend'
$projectName = 'taskforge-verify-f-' + ([Guid]::NewGuid().ToString('N').Substring(0, 8))
$tempDir = Join-Path $env:TEMP ('taskforge-verify-f-' + [Guid]::NewGuid().ToString('N').Substring(0, 8))
$composeOverride = Join-Path $tempDir 'compose-override.yml'
$script:apiProcesses = @()
$script:workerProcesses = @()
$script:previewProcesses = @()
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
    'TASKFORGE_CORS_ALLOWED_ORIGINS', 'VITE_API_BASE_URL',
    'E2E_FRONTEND_URL', 'E2E_API_URL', 'E2E_TARGET_URL', 'E2E_SECRET', 'E2E_USER_PASSWORD'
)
$savedEnv = @{}
foreach ($key in $envKeys) {
    $savedEnv[$key] = [Environment]::GetEnvironmentVariable($key, 'Process')
}

function Write-Step([string]$message) { Write-Host "[verify-f] $message" }
function Assert-True([bool]$condition, [string]$message) { if (-not $condition) { throw $message } }
function Assert-Equal($expected, $actual, [string]$message) {
    if ("$expected" -ne "$actual") { throw "$message (expected [$expected], got [$actual])" }
}

function Invoke-Compose([string[]]$composeArgs) {
    $previous = $ErrorActionPreference
    $ErrorActionPreference = 'Continue'
    $composeFiles = @('-f', (Join-Path $repoRoot 'docker-compose.yml'))
    if (Test-Path $composeOverride) { $composeFiles += @('-f', $composeOverride) }
    try { $output = & docker compose -p $projectName @composeFiles @composeArgs 2>&1; $exit = $LASTEXITCODE }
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

function Wait-Until([scriptblock]$condition, [int]$timeoutSeconds, [string]$description) {
    $deadline = (Get-Date).AddSeconds($timeoutSeconds)
    while ((Get-Date) -lt $deadline) {
        if (& $condition) { return }
        Start-Sleep -Milliseconds 250
    }
    if (-not (& $condition)) { throw "Timed out waiting for: $description" }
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

function Wait-ForFrontend([int]$port, [int]$timeoutSeconds) {
    $deadline = (Get-Date).AddSeconds($timeoutSeconds)
    while ((Get-Date) -lt $deadline) {
        try {
            $response = Invoke-WebRequest -Uri "http://127.0.0.1:$port/" -UseBasicParsing -TimeoutSec 2
            if ($response.StatusCode -eq 200) { return }
        } catch { }
        Start-Sleep -Milliseconds 300
    }
    throw "Frontend preview on port $port did not become ready within $timeoutSeconds seconds"
}

function Invoke-Npm([string[]]$npmArgs, [string]$logName, [switch]$StreamOutput) {
    $log = Join-Path $tempDir $logName
    $outLog = "$log.out.txt"
    $errLog = "$log.err.txt"
    if ($StreamOutput) {
        $process = Start-Process -FilePath 'npm.cmd' -ArgumentList $npmArgs -NoNewWindow -Wait -PassThru
        return $process.ExitCode
    }
    $process = Start-Process -FilePath 'npm.cmd' -ArgumentList $npmArgs -NoNewWindow -Wait -PassThru `
        -RedirectStandardOutput $outLog -RedirectStandardError $errLog
    if ($process.ExitCode -ne 0) {
        if (Test-Path $errLog) { Get-Content $errLog -Tail 40 | ForEach-Object { Write-Host $_ } }
        if (Test-Path $outLog) { Get-Content $outLog -Tail 40 | ForEach-Object { Write-Host $_ } }
    }
    return $process.ExitCode
}

try {
    New-Item -ItemType Directory -Path $tempDir -Force | Out-Null
    $dockerVersion = & docker version --format '{{.Server.Version}}' 2>$null
    if ($LASTEXITCODE -ne 0 -or -not $dockerVersion) { throw 'Docker engine is not available' }
    if (-not (Get-Command npm.cmd -ErrorAction SilentlyContinue)) { throw 'npm is not installed' }
    if (-not (Test-Path (Join-Path $frontendDir 'node_modules'))) { throw 'Frontend dependencies are missing; run npm ci in frontend first' }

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
    $jobSecret = 'verify-f-secret-' + [Guid]::NewGuid().ToString('N')

    Write-Step 'Building the frontend against the test API URL'
    $env:VITE_API_BASE_URL = "http://127.0.0.1:$ApiPort"
    $buildExit = Invoke-Npm @('--prefix', 'frontend', 'run', 'build') 'frontend-build'
    if ($buildExit -ne 0) { throw 'Frontend production build failed' }
    Assert-True (Test-Path (Join-Path $frontendDir 'dist\index.html')) 'Frontend build output is missing'

    Write-Step 'Starting isolated PostgreSQL'
    $env:POSTGRES_DB = 'taskforge'
    $env:POSTGRES_USER = 'taskforge'
    $env:POSTGRES_PASSWORD = $dbPassword
    $env:POSTGRES_PORT = "$PostgresPort"
    $overrideText = @"
services:
  postgres:
    ports:
      - "127.0.0.1:${PostgresPort}:5432"
"@
    [IO.File]::WriteAllText($composeOverride, $overrideText, (New-Object Text.UTF8Encoding($false)))
    $null = Invoke-Compose @('up', '-d', 'postgres')
    $script:containerId = ((Invoke-Compose @('ps', '-q', 'postgres')) -join "`n").Trim()
    Assert-True ($script:containerId -ne '') 'PostgreSQL container did not start'
    Wait-Until {
        $status = (& docker inspect --format '{{.State.Health.Status}}' $script:containerId 2>$null)
        $status -eq 'healthy'
    } 90 'PostgreSQL to become healthy'

    Add-Type -Path (Join-Path $PSScriptRoot 'verify-session-f-servers.cs')
    $script:serversLoaded = $true
    [VerifySessionFTarget]::Start($TargetPort, $jobSecret)
    Write-Step "Local HTTP target on 127.0.0.1:$TargetPort"

    $env:TASKFORGE_DB_URL = "jdbc:postgresql://127.0.0.1:$PostgresPort/taskforge"
    $env:TASKFORGE_DB_USERNAME = 'taskforge'
    $env:TASKFORGE_DB_PASSWORD = $dbPassword
    $env:TASKFORGE_JWT_SECRET = $jwtSecret
    $env:TASKFORGE_JWT_EXPIRY_SECONDS = '600'
    $env:TASKFORGE_HTTP_ALLOWED_HOSTS = '127.0.0.1'
    $env:TASKFORGE_HTTP_ALLOW_PRIVATE_TARGETS = 'true'
    $env:TASKFORGE_CORS_ALLOWED_ORIGINS = "http://127.0.0.1:$FrontendPort"
    $env:TASKFORGE_AI_ENABLED = 'false'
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
    $env:TASKFORGE_WORKER_VERSION = 'verify-session-f'

    Write-Step 'Starting API'
    $env:API_PORT = "$ApiPort"
    $api = Start-Process -FilePath 'java' -ArgumentList @('-jar', $apiJar.FullName) -PassThru -WindowStyle Hidden `
        -RedirectStandardOutput (Join-Path $tempDir 'api.out.log') `
        -RedirectStandardError (Join-Path $tempDir 'api.err.log')
    $script:apiProcesses += $api
    Wait-ForHealth $ApiPort 90

    Write-Step "Starting worker on port $WorkerPort"
    $env:WORKER_PORT = "$WorkerPort"
    $worker = Start-Process -FilePath 'java' -ArgumentList @('-jar', $workerJar.FullName) -PassThru -WindowStyle Hidden `
        -RedirectStandardOutput (Join-Path $tempDir 'worker.out.log') `
        -RedirectStandardError (Join-Path $tempDir 'worker.err.log')
    $script:workerProcesses += $worker
    Wait-Until { (Get-ScalarLong "SELECT COUNT(*) FROM worker WHERE stopped_at IS NULL") -ge 1 } 90 'worker to register'

    Write-Step "Serving the built frontend on 127.0.0.1:$FrontendPort"
    $preview = Start-Process -FilePath 'node' -ArgumentList @(
        'node_modules/vite/bin/vite.js', 'preview', '--host', '127.0.0.1',
        '--port', "$FrontendPort", '--strictPort'
    ) -WorkingDirectory $frontendDir -PassThru -WindowStyle Hidden `
        -RedirectStandardOutput (Join-Path $tempDir 'preview.out.log') `
        -RedirectStandardError (Join-Path $tempDir 'preview.err.log')
    $script:previewProcesses += $preview
    Wait-ForFrontend $FrontendPort 60

    $browserCache = Join-Path $env:LOCALAPPDATA 'ms-playwright'
    $hasChromium = $false
    if (Test-Path $browserCache) {
        $hasChromium = @(Get-ChildItem $browserCache -Filter 'chromium-*' -Directory -ErrorAction SilentlyContinue).Count -gt 0
    }
    if (-not $hasChromium) {
        Write-Step 'Installing Playwright Chromium (one-time browser download)'
        $install = Start-Process -FilePath 'node' -ArgumentList @(
            'node_modules/@playwright/test/cli.js', 'install', 'chromium'
        ) -WorkingDirectory $frontendDir -NoNewWindow -Wait -PassThru
        if ($install.ExitCode -ne 0) { throw 'Playwright Chromium installation failed' }
    }

    $env:E2E_FRONTEND_URL = "http://127.0.0.1:$FrontendPort"
    $env:E2E_API_URL = "http://127.0.0.1:$ApiPort"
    $env:E2E_TARGET_URL = "http://127.0.0.1:$TargetPort"
    $env:E2E_SECRET = $jobSecret
    $env:E2E_USER_PASSWORD = $userPassword

    Write-Step 'Running Playwright browser journey'
    $e2eExit = Invoke-Npm @('--prefix', 'frontend', 'run', 'test:e2e') 'e2e' -StreamOutput
    if ($e2eExit -ne 0) { throw "Playwright journey failed with exit code $e2eExit" }

    Write-Step 'Checking audit data after the browser journey'
    $attemptsForDead = Get-ScalarLong "SELECT COUNT(*) FROM job_run_attempt a JOIN job_run r ON r.id = a.run_id WHERE r.state = 'DEAD'"
    Assert-True ($attemptsForDead -ge 3) 'Expected a DEAD run with three attempts'
    $leakedSecrets = Get-ScalarLong "SELECT COUNT(*) FROM run_log WHERE message LIKE '%$jobSecret%'"
    Assert-Equal 0 $leakedSecrets 'Job secret leaked into run_log'
    $reportRuns = Get-ScalarLong "SELECT COUNT(*) FROM job_run r JOIN job j ON j.id = r.job_id WHERE j.job_type = 'REPORT' AND r.state = 'SUCCEEDED' AND r.result_output LIKE 'job_id,name,job_type%'"
    Assert-True ($reportRuns -ge 1) 'Expected a succeeded REPORT run with stored CSV output'

    Write-Step 'PASS: frontend journey, report download, CORS, schedule, history, workers and logout verified'
} catch {
    Write-Host "[verify-f] FAIL: $($_.Exception.Message)"
    $script:exitCode = 1
} finally {
    if ($script:serversLoaded) {
        try { [VerifySessionFTarget]::Stop() } catch { }
    }
    foreach ($process in $script:previewProcesses) {
        try { if ($process -and -not $process.HasExited) { Stop-Process -Id $process.Id -Force -ErrorAction SilentlyContinue } } catch { }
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
            $composeFiles = @('-f', (Join-Path $repoRoot 'docker-compose.yml'))
            if (Test-Path $composeOverride) { $composeFiles += @('-f', $composeOverride) }
            try { $null = & docker compose -p $projectName @composeFiles down -v --remove-orphans 2>$null }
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
