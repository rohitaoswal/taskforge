#requires -version 5.1
<#
Session B end-to-end verification.

Starts an isolated PostgreSQL container, the API, two worker processes and a
small local HTTP target, then checks:
  - a CRON HTTP job runs every two seconds across both workers and every run
    is executed exactly once (one attempt row, one target hit),
  - a slow MANUAL job held by one worker is recovered after that worker is
    killed: the surviving worker completes attempt 2 after the lease expires,
    leaving two attempts with the first LEASE_EXPIRED,
  - there are no duplicate scheduled runs and the CRON next_run_at is a future
    aligned occurrence.

The script generates throwaway credentials in memory, passes them to child
processes through environment variables, and never prints secrets.
#>

param(
    [int]$PostgresPort = 55433,
    [int]$ApiPort = 18083,
    [int]$WorkerPort1 = 18091,
    [int]$WorkerPort2 = 18092,
    [int]$TargetPort = 18099
)

$ErrorActionPreference = 'Stop'

$repoRoot = (Resolve-Path (Join-Path $PSScriptRoot '..')).Path
$projectName = 'taskforge-verify-b-' + ([Guid]::NewGuid().ToString('N').Substring(0, 8))
$tempDir = Join-Path $env:TEMP ('taskforge-verify-b-' + [Guid]::NewGuid().ToString('N').Substring(0, 8))
$script:apiProcesses = @()
$script:workerProcesses = @()
$script:containerId = $null
$script:exitCode = 0
$script:targetTypeLoaded = $false

$envKeys = @(
    'API_PORT',
    'WORKER_PORT',
    'POSTGRES_DB',
    'POSTGRES_USER',
    'POSTGRES_PASSWORD',
    'POSTGRES_PORT',
    'TASKFORGE_DB_URL',
    'TASKFORGE_DB_USERNAME',
    'TASKFORGE_DB_PASSWORD',
    'TASKFORGE_JWT_SECRET',
    'TASKFORGE_JWT_EXPIRY_SECONDS',
    'TASKFORGE_HTTP_ALLOWED_HOSTS',
    'TASKFORGE_SCHEDULER_TICK_INTERVAL_MS',
    'TASKFORGE_SCHEDULER_BATCH_SIZE',
    'TASKFORGE_SCHEDULER_TICK_ENABLED',
    'TASKFORGE_WORKER_ENABLED',
    'TASKFORGE_WORKER_POLL_INTERVAL',
    'TASKFORGE_WORKER_CONCURRENCY',
    'TASKFORGE_WORKER_HEARTBEAT_INTERVAL',
    'TASKFORGE_WORKER_LEASE_SECONDS',
    'TASKFORGE_WORKER_REAPER_INTERVAL',
    'TASKFORGE_WORKER_REAPER_BATCH_SIZE',
    'TASKFORGE_WORKER_MAX_BACKOFF_SECONDS',
    'TASKFORGE_WORKER_VERSION'
)
$savedEnv = @{}
foreach ($key in $envKeys) {
    $savedEnv[$key] = [Environment]::GetEnvironmentVariable($key, 'Process')
}

function Write-Step([string]$message) {
    Write-Host "[verify] $message"
}

function Assert-True([bool]$condition, [string]$message) {
    if (-not $condition) {
        throw $message
    }
}

function Assert-Equal($expected, $actual, [string]$message) {
    if ("$expected" -ne "$actual") {
        throw "$message (expected [$expected], got [$actual])"
    }
}

function Invoke-Compose([string[]]$composeArgs) {
    $previousPreference = $ErrorActionPreference
    $ErrorActionPreference = 'Continue'
    try {
        $output = & docker compose -p $projectName @composeArgs 2>&1
        $exit = $LASTEXITCODE
    } finally {
        $ErrorActionPreference = $previousPreference
    }
    if ($exit -ne 0) {
        throw "docker compose failed: $($composeArgs -join ' ')"
    }
    return $output
}

function Invoke-SqlLines([string]$sql) {
    $result = & docker exec $script:containerId psql -U taskforge -d taskforge -t -A -v ON_ERROR_STOP=1 -c $sql 2>$null
    if ($LASTEXITCODE -ne 0) {
        throw 'Database assertion query failed'
    }
    return @($result | ForEach-Object { "$_".Trim() } | Where-Object { $_ -ne '' })
}

function Get-ScalarLong([string]$sql) {
    $lines = @(Invoke-SqlLines $sql)
    if ($lines.Count -ne 1) {
        throw "Expected one scalar row, got $($lines.Count)"
    }
    return [long]$lines[0]
}

function Wait-ForHealth([int]$port, [int]$timeoutSeconds) {
    $deadline = (Get-Date).AddSeconds($timeoutSeconds)
    while ((Get-Date) -lt $deadline) {
        try {
            $response = Invoke-WebRequest -Uri "http://127.0.0.1:$port/api/health" -UseBasicParsing -TimeoutSec 2
            if ($response.StatusCode -eq 200) {
                $body = $response.Content | ConvertFrom-Json
                if ($body.status -eq 'UP' -and $body.database -eq 'UP') {
                    return
                }
            }
        } catch {
            # Keep polling until the timeout.
        }
        Start-Sleep -Milliseconds 500
    }
    throw "API on port $port did not become healthy within $timeoutSeconds seconds"
}

function Wait-Until([scriptblock]$condition, [int]$timeoutSeconds, [string]$description) {
    $deadline = (Get-Date).AddSeconds($timeoutSeconds)
    while ((Get-Date) -lt $deadline) {
        if (& $condition) {
            return
        }
        Start-Sleep -Milliseconds 200
    }
    if (-not (& $condition)) {
        throw "Timed out waiting for: $description"
    }
}

function Post-Json([string]$uri, [object]$payload, [hashtable]$headers) {
    $json = $payload | ConvertTo-Json -Depth 10 -Compress
    return Invoke-RestMethod -Method Post -Uri $uri -ContentType 'application/json' -Body $json -Headers $headers
}

try {
    New-Item -ItemType Directory -Path $tempDir -Force | Out-Null

    $dockerVersion = & docker version --format '{{.Server.Version}}' 2>$null
    if ($LASTEXITCODE -ne 0 -or -not $dockerVersion) {
        throw 'Docker engine is not available'
    }

    Write-Step 'Building the API and worker boot jars'
    Push-Location $repoRoot
    try {
        & .\gradlew.bat :taskforge-api:bootJar :taskforge-worker:bootJar --no-daemon -q *> (Join-Path $tempDir 'gradle.log')
        if ($LASTEXITCODE -ne 0) {
            throw 'Gradle bootJar failed'
        }
    } finally {
        Pop-Location
    }

    $apiJar = Get-ChildItem (Join-Path $repoRoot 'taskforge-api\build\libs') -Filter 'taskforge-api-*.jar' |
        Where-Object { $_.Name -notlike '*-plain.jar' } |
        Sort-Object LastWriteTime -Descending |
        Select-Object -First 1
    $workerJar = Get-ChildItem (Join-Path $repoRoot 'taskforge-worker\build\libs') -Filter 'taskforge-worker-*.jar' |
        Where-Object { $_.Name -notlike '*-plain.jar' } |
        Sort-Object LastWriteTime -Descending |
        Select-Object -First 1
    Assert-True ($null -ne $apiJar) 'API boot jar was not produced'
    Assert-True ($null -ne $workerJar) 'Worker boot jar was not produced'

    $dbPassword = [Guid]::NewGuid().ToString('N') + [Guid]::NewGuid().ToString('N')
    $jwtSecret = [Guid]::NewGuid().ToString('N') + [Guid]::NewGuid().ToString('N') + [Guid]::NewGuid().ToString('N')
    $userPassword = 'Verify!' + [Guid]::NewGuid().ToString('N')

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
        if ($status -eq 'healthy') {
            $healthy = $true
            break
        }
        Start-Sleep -Milliseconds 500
    }
    Assert-True $healthy 'PostgreSQL did not become healthy'

    Add-Type -Path (Join-Path $PSScriptRoot 'verify-session-b-target.cs')
    $script:targetTypeLoaded = $true
    [VerifyHttpTarget]::Start($TargetPort)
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
    $env:TASKFORGE_WORKER_POLL_INTERVAL = '250ms'
    $env:TASKFORGE_WORKER_CONCURRENCY = '1'
    $env:TASKFORGE_WORKER_HEARTBEAT_INTERVAL = '1s'
    $env:TASKFORGE_WORKER_LEASE_SECONDS = '4'
    $env:TASKFORGE_WORKER_REAPER_INTERVAL = '500ms'
    $env:TASKFORGE_WORKER_REAPER_BATCH_SIZE = '20'
    $env:TASKFORGE_WORKER_MAX_BACKOFF_SECONDS = '3600'
    $env:TASKFORGE_WORKER_VERSION = 'verify-session-b'

    Write-Step "Starting API on port $ApiPort"
    $env:API_PORT = "$ApiPort"
    $api = Start-Process -FilePath 'java' `
        -ArgumentList @('-jar', $apiJar.FullName) `
        -PassThru -WindowStyle Hidden `
        -RedirectStandardOutput (Join-Path $tempDir 'api.out.log') `
        -RedirectStandardError (Join-Path $tempDir 'api.err.log')
    $script:apiProcesses += $api
    Wait-ForHealth $ApiPort 90

    Write-Step "Starting worker 1 on port $WorkerPort1"
    $env:WORKER_PORT = "$WorkerPort1"
    $worker1 = Start-Process -FilePath 'java' `
        -ArgumentList @('-jar', $workerJar.FullName) `
        -PassThru -WindowStyle Hidden `
        -RedirectStandardOutput (Join-Path $tempDir 'worker1.out.log') `
        -RedirectStandardError (Join-Path $tempDir 'worker1.err.log')
    $script:workerProcesses += $worker1

    Write-Step "Starting worker 2 on port $WorkerPort2"
    $env:WORKER_PORT = "$WorkerPort2"
    $worker2 = Start-Process -FilePath 'java' `
        -ArgumentList @('-jar', $workerJar.FullName) `
        -PassThru -WindowStyle Hidden `
        -RedirectStandardOutput (Join-Path $tempDir 'worker2.out.log') `
        -RedirectStandardError (Join-Path $tempDir 'worker2.err.log')
    $script:workerProcesses += $worker2

    Wait-Until {
        (Get-ScalarLong "SELECT COUNT(*) FROM worker WHERE stopped_at IS NULL") -ge 2
    } 90 'two workers to register'

    $base = "http://127.0.0.1:$ApiPort"
    Write-Step 'Registering and logging in'
    $null = Post-Json "$base/api/auth/register" @{ email = 'verify-b@example.com'; password = $userPassword } @{}
    $login = Post-Json "$base/api/auth/login" @{ email = 'verify-b@example.com'; password = $userPassword } @{}
    Assert-True ($null -ne $login.token -and $login.token.Length -gt 20) 'Login did not return a token'
    $headers = @{ Authorization = "Bearer $($login.token)" }

    Write-Step 'Creating a CRON HTTP job that runs every two seconds'
    $cronJob = Post-Json "$base/api/jobs" @{
        name = 'verify-b-cron'
        jobType = 'HTTP'
        params = @{ url = "http://127.0.0.1:$TargetPort/ok"; method = 'GET' }
        scheduleKind = 'CRON'
        cronExpression = '*/2 * * * * *'
        timeZone = 'UTC'
        maxAttempts = 2
        retryBackoffSeconds = 1
        timeoutSeconds = 10
    } $headers
    Assert-True ($null -ne $cronJob.id) 'CRON job was not created'

    Write-Step 'Waiting for four CRON runs to complete across both workers'
    Wait-Until {
        (Get-ScalarLong "SELECT COUNT(*) FROM job_run WHERE job_id = '$($cronJob.id)' AND state = 'SUCCEEDED'") -ge 4
    } 60 'four CRON runs to succeed'

    $cronRunCount = Get-ScalarLong "SELECT COUNT(*) FROM job_run WHERE job_id = '$($cronJob.id)'"
    $cronSucceeded = Get-ScalarLong "SELECT COUNT(*) FROM job_run WHERE job_id = '$($cronJob.id)' AND state = 'SUCCEEDED'"
    Assert-True ($cronRunCount -ge 4) 'CRON job produced too few runs'
    Assert-Equal $cronRunCount $cronSucceeded 'Every CRON run must have succeeded'
    $cronDuplicates = Get-ScalarLong "SELECT COUNT(*) FROM (SELECT scheduled_for FROM job_run WHERE job_id = '$($cronJob.id)' GROUP BY scheduled_for HAVING COUNT(*) > 1) duplicates"
    Assert-Equal 0 $cronDuplicates 'CRON job produced duplicate scheduled_for rows'
    $cronAttempts = Get-ScalarLong "SELECT COUNT(*) FROM job_run_attempt a JOIN job_run r ON r.id = a.run_id WHERE r.job_id = '$($cronJob.id)'"
    Assert-Equal $cronRunCount $cronAttempts 'Every CRON run must have exactly one attempt'
    $cronBadAttempts = Get-ScalarLong "SELECT COUNT(*) FROM job_run_attempt a JOIN job_run r ON r.id = a.run_id WHERE r.job_id = '$($cronJob.id)' AND (a.status <> 'SUCCEEDED' OR a.attempt_no <> 1)"
    Assert-Equal 0 $cronBadAttempts 'CRON attempts must be single SUCCEEDED attempts'

    $nextOk = Get-ScalarLong "SELECT COUNT(*) FROM job WHERE id = '$($cronJob.id)' AND next_run_at IS NOT NULL AND next_run_at > now() AND next_run_at > (SELECT MAX(scheduled_for) FROM job_run WHERE job_id = '$($cronJob.id)') AND MOD(EXTRACT(SECOND FROM next_run_at)::int, 2) = 0"
    Assert-Equal 1 $nextOk 'CRON next_run_at is not a future, aligned occurrence after the last run'

    Write-Step 'Disabling the CRON job and waiting for every materialized run to finish'
    $null = Post-Json "$base/api/jobs/$($cronJob.id)/disable" @{} $headers
    Wait-Until {
        (Get-ScalarLong "SELECT COUNT(*) FROM job_run WHERE job_id = '$($cronJob.id)' AND state IN ('PENDING', 'RETRY_WAIT', 'RUNNING')") -eq 0
    } 30 'all materialized CRON runs to finish'

    $cronRunCount = Get-ScalarLong "SELECT COUNT(*) FROM job_run WHERE job_id = '$($cronJob.id)'"
    $cronSucceeded = Get-ScalarLong "SELECT COUNT(*) FROM job_run WHERE job_id = '$($cronJob.id)' AND state = 'SUCCEEDED'"
    Assert-Equal $cronRunCount $cronSucceeded 'Every CRON run must have succeeded after disable'
    $cronAttempts = Get-ScalarLong "SELECT COUNT(*) FROM job_run_attempt a JOIN job_run r ON r.id = a.run_id WHERE r.job_id = '$($cronJob.id)'"
    Assert-Equal $cronRunCount $cronAttempts 'Every CRON run must have exactly one attempt after disable'
    $cronRunIds = @(Invoke-SqlLines "SELECT id FROM job_run WHERE job_id = '$($cronJob.id)' ORDER BY scheduled_for")
    foreach ($runId in $cronRunIds) {
        $hits = [VerifyHttpTarget]::HitCount($runId)
        Assert-Equal 1 $hits "CRON run $runId was executed an unexpected number of times at the target"
    }
    Write-Step "CRON verified: $cronRunCount runs, one attempt and one target hit each"

    Write-Step 'Creating a slow MANUAL job with two attempts'
    $slowJob = Post-Json "$base/api/jobs" @{
        name = 'verify-b-slow'
        jobType = 'HTTP'
        params = @{ url = "http://127.0.0.1:$TargetPort/slow"; method = 'GET' }
        scheduleKind = 'MANUAL'
        timeZone = 'UTC'
        maxAttempts = 2
        retryBackoffSeconds = 1
        timeoutSeconds = 30
    } $headers
    Assert-True ($null -ne $slowJob.id) 'Slow job was not created'

    $triggered = Post-Json "$base/api/jobs/$($slowJob.id)/trigger" @{} $headers
    $slowRunId = $triggered.id
    Assert-True ($null -ne $slowRunId) 'Slow job trigger did not return a run id'

    Write-Step 'Waiting for a worker to claim the slow run'
    $script:claimedBy = $null
    Wait-Until {
        $line = @(Invoke-SqlLines "SELECT state || '|' || COALESCE(claimed_by::text, '') FROM job_run WHERE id = '$slowRunId'")
        if ($line.Count -eq 1 -and $line[0] -like 'RUNNING|*') {
            $script:claimedBy = $line[0].Split('|')[1]
            return $true
        }
        return $false
    } 30 'slow run to become RUNNING'

    $claimedBy = $script:claimedBy
    Assert-True (-not [string]::IsNullOrWhiteSpace($claimedBy)) 'Slow run has no holder worker'

    $holderPid = [int](Get-ScalarLong "SELECT pid FROM worker WHERE worker_id = '$claimedBy'")
    $holderProcess = $script:workerProcesses | Where-Object { $_.Id -eq $holderPid } | Select-Object -First 1
    Assert-True ($null -ne $holderProcess) 'Holder worker pid did not match a started worker process'
    $survivingProcess = $script:workerProcesses | Where-Object { $_.Id -ne $holderPid } | Select-Object -First 1
    Assert-True ($null -ne $survivingProcess) 'No surviving worker process was found'

    Write-Step "Killing holder worker pid $holderPid to simulate a crash"
    Stop-Process -Id $holderPid -Force
    $null = $holderProcess.WaitForExit(5000)

    Write-Step 'Waiting for the surviving worker to recover and complete the run'
    Wait-Until {
        (Get-ScalarLong "SELECT COUNT(*) FROM job_run WHERE id = '$slowRunId' AND state = 'SUCCEEDED'") -eq 1
    } 60 'the surviving worker to complete the recovered slow run'

    $slowState = Get-ScalarLong "SELECT COUNT(*) FROM job_run WHERE id = '$slowRunId' AND state = 'SUCCEEDED' AND attempt_count = 2 AND claim_token IS NULL AND result_summary = 'HTTP 200'"
    Assert-Equal 1 $slowState 'Slow run final state is not SUCCEEDED with two attempts'

    $attemptLines = @(Invoke-SqlLines "SELECT attempt_no || '|' || status || '|' || worker_id FROM job_run_attempt WHERE run_id = '$slowRunId' ORDER BY attempt_no")
    Assert-Equal 2 $attemptLines.Count 'Slow run must have exactly two attempt rows'
    $firstParts = $attemptLines[0].Split('|')
    $secondParts = $attemptLines[1].Split('|')
    Assert-Equal '1' $firstParts[0] 'First attempt number mismatch'
    Assert-Equal 'LEASE_EXPIRED' $firstParts[1] 'First attempt must be LEASE_EXPIRED'
    Assert-Equal $claimedBy $firstParts[2] 'First attempt worker mismatch'
    Assert-Equal '2' $secondParts[0] 'Second attempt number mismatch'
    Assert-Equal 'SUCCEEDED' $secondParts[1] 'Second attempt must be SUCCEEDED'
    Assert-True ($secondParts[2] -ne $claimedBy) 'Second attempt must run on the surviving worker'

    $survivingWorkerId = @(Invoke-SqlLines "SELECT worker_id FROM worker WHERE pid = $($survivingProcess.Id) ORDER BY started_at DESC LIMIT 1")
    Assert-True ($survivingWorkerId.Count -ge 1) 'Surviving worker row was not found'
    Assert-Equal $survivingWorkerId[0] $secondParts[2] 'Second attempt did not run on the surviving worker'

    Wait-Until {
        (Get-ScalarLong "SELECT COUNT(*) FROM worker WHERE worker_id = '$claimedBy' AND stopped_at IS NOT NULL") -eq 1
    } 15 'the reaper to mark the killed worker stale'

    $slowRunHits = [VerifyHttpTarget]::HitCount($slowRunId)
    Assert-True ($slowRunHits -ge 1 -and $slowRunHits -le 2) "Slow run target hit count was unexpected ($slowRunHits)"
    $slowRunCount = Get-ScalarLong "SELECT COUNT(*) FROM job_run WHERE job_id = '$($slowJob.id)'"
    Assert-Equal 1 $slowRunCount 'One manual trigger must create exactly one run'

    $allDuplicates = Get-ScalarLong "SELECT COUNT(*) FROM (SELECT job_id, scheduled_for FROM job_run WHERE scheduled_for IS NOT NULL GROUP BY job_id, scheduled_for HAVING COUNT(*) > 1) duplicates"
    Assert-Equal 0 $allDuplicates 'Duplicate scheduled runs were found'

    foreach ($runId in $cronRunIds) {
        Assert-Equal 1 ([VerifyHttpTarget]::HitCount($runId)) "CRON run $runId gained a duplicate target hit later"
    }

    Write-Step 'PASS: no duplicate runs, exact run execution and stale-worker recovery verified'
    Write-Host "[verify] CRON runs=$cronRunCount, slow attempts=2 (LEASE_EXPIRED then SUCCEEDED), total target hits=$([VerifyHttpTarget]::TotalHits)"
} catch {
    Write-Host "[verify] FAIL: $($_.Exception.Message)"
    $script:exitCode = 1
} finally {
    if ($script:targetTypeLoaded) {
        try { [VerifyHttpTarget]::Stop() } catch { }
    }
    foreach ($process in $script:workerProcesses) {
        try {
            if ($process -and -not $process.HasExited) {
                Stop-Process -Id $process.Id -Force -ErrorAction SilentlyContinue
            }
        } catch {
            # Cleanup continues even if a process already exited.
        }
    }
    foreach ($process in $script:apiProcesses) {
        try {
            if ($process -and -not $process.HasExited) {
                Stop-Process -Id $process.Id -Force -ErrorAction SilentlyContinue
            }
        } catch {
            # Cleanup continues even if a process already exited.
        }
    }
    try {
        if ($script:containerId) {
            $previousPreference = $ErrorActionPreference
            $ErrorActionPreference = 'Continue'
            try {
                $null = & docker compose -p $projectName down -v --remove-orphans 2>$null
            } finally {
                $ErrorActionPreference = $previousPreference
            }
        }
    } catch {
        # Cleanup continues even if compose down fails.
    }
    if (Test-Path $tempDir) {
        Remove-Item -LiteralPath $tempDir -Recurse -Force -ErrorAction SilentlyContinue
    }
    foreach ($key in $envKeys) {
        $previous = $savedEnv[$key]
        if ($null -eq $previous) {
            [Environment]::SetEnvironmentVariable($key, $null, 'Process')
        } else {
            [Environment]::SetEnvironmentVariable($key, $previous, 'Process')
        }
    }
}

exit $script:exitCode
