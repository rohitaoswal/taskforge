#requires -version 5.1
<#
Session A end-to-end verification.

Starts an isolated PostgreSQL container and two API instances, then checks:
  - CRON runs are materialized once per occurrence with no duplicates,
  - ONCE runs exactly once and clears next_run_at,
  - MANUAL triggers create separate runs and never change next_run_at,
  - schedule previews are authenticated and ordered.

The script generates throwaway credentials in memory, passes them to child
processes through environment variables, and never prints secrets.
#>

param(
    [int]$PostgresPort = 55432,
    [int]$ApiPort1 = 18081,
    [int]$ApiPort2 = 18082
)

$ErrorActionPreference = 'Stop'

$repoRoot = (Resolve-Path (Join-Path $PSScriptRoot '..')).Path
$projectName = 'taskforge-verify-a-' + ([Guid]::NewGuid().ToString('N').Substring(0, 8))
$tempDir = Join-Path $env:TEMP ('taskforge-verify-a-' + [Guid]::NewGuid().ToString('N').Substring(0, 8))
$script:apiProcesses = @()
$script:containerId = $null
$script:exitCode = 0

$envKeys = @(
    'API_PORT',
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
    'TASKFORGE_SCHEDULER_MISFIRE_GRACE',
    'TASKFORGE_SCHEDULER_BATCH_SIZE',
    'TASKFORGE_SCHEDULER_TICK_ENABLED'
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

function Wait-ForRunCount([string]$jobId, [int]$minimum, [int]$timeoutSeconds) {
    $deadline = (Get-Date).AddSeconds($timeoutSeconds)
    while ((Get-Date) -lt $deadline) {
        $count = Get-ScalarLong "SELECT COUNT(*) FROM job_run WHERE job_id = '$jobId'"
        if ($count -ge $minimum) {
            return $count
        }
        Start-Sleep -Milliseconds 300
    }
    throw "Job $jobId did not reach $minimum run(s) within $timeoutSeconds seconds"
}

function Post-Json([string]$uri, [object]$payload, [hashtable]$headers) {
    $json = $payload | ConvertTo-Json -Depth 10 -Compress
    return Invoke-RestMethod -Method Post -Uri $uri -ContentType 'application/json' -Body $json -Headers $headers
}

function Get-Json([string]$uri, [hashtable]$headers) {
    return Invoke-RestMethod -Method Get -Uri $uri -Headers $headers
}

function To-EpochSeconds($value) {
    if ($value -is [DateTimeOffset]) {
        return $value.ToUnixTimeSeconds()
    }
    if ($value -is [DateTime]) {
        return ([DateTimeOffset]$value.ToUniversalTime()).ToUnixTimeSeconds()
    }
    $parsed = [DateTimeOffset]::Parse("$value", [Globalization.CultureInfo]::InvariantCulture)
    return $parsed.ToUnixTimeSeconds()
}

try {
    New-Item -ItemType Directory -Path $tempDir -Force | Out-Null

    $dockerVersion = & docker version --format '{{.Server.Version}}' 2>$null
    if ($LASTEXITCODE -ne 0 -or -not $dockerVersion) {
        throw 'Docker engine is not available'
    }

    Write-Step 'Building the API boot jar'
    Push-Location $repoRoot
    try {
        & .\gradlew.bat :taskforge-api:bootJar --no-daemon -q *> (Join-Path $tempDir 'gradle.log')
        if ($LASTEXITCODE -ne 0) {
            throw 'Gradle bootJar failed'
        }
    } finally {
        Pop-Location
    }

    $jar = Get-ChildItem (Join-Path $repoRoot 'taskforge-api\build\libs') -Filter 'taskforge-api-*.jar' |
        Where-Object { $_.Name -notlike '*-plain.jar' } |
        Sort-Object LastWriteTime -Descending |
        Select-Object -First 1
    Assert-True ($null -ne $jar) 'API boot jar was not produced'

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

    $env:TASKFORGE_DB_URL = "jdbc:postgresql://127.0.0.1:$PostgresPort/taskforge"
    $env:TASKFORGE_DB_USERNAME = 'taskforge'
    $env:TASKFORGE_DB_PASSWORD = $dbPassword
    $env:TASKFORGE_JWT_SECRET = $jwtSecret
    $env:TASKFORGE_JWT_EXPIRY_SECONDS = '600'
    $env:TASKFORGE_HTTP_ALLOWED_HOSTS = 'example.com'
    $env:TASKFORGE_SCHEDULER_TICK_INTERVAL_MS = '500'
    $env:TASKFORGE_SCHEDULER_MISFIRE_GRACE = '10s'
    $env:TASKFORGE_SCHEDULER_BATCH_SIZE = '100'
    $env:TASKFORGE_SCHEDULER_TICK_ENABLED = 'true'

    Write-Step "Starting API instance 1 on port $ApiPort1"
    $env:API_PORT = "$ApiPort1"
    $api1 = Start-Process -FilePath 'java' `
        -ArgumentList @('-jar', $jar.FullName) `
        -PassThru -WindowStyle Hidden `
        -RedirectStandardOutput (Join-Path $tempDir 'api1.out.log') `
        -RedirectStandardError (Join-Path $tempDir 'api1.err.log')
    $script:apiProcesses += $api1
    Wait-ForHealth $ApiPort1 90

    Write-Step "Starting API instance 2 on port $ApiPort2"
    $env:API_PORT = "$ApiPort2"
    $api2 = Start-Process -FilePath 'java' `
        -ArgumentList @('-jar', $jar.FullName) `
        -PassThru -WindowStyle Hidden `
        -RedirectStandardOutput (Join-Path $tempDir 'api2.out.log') `
        -RedirectStandardError (Join-Path $tempDir 'api2.err.log')
    $script:apiProcesses += $api2
    Wait-ForHealth $ApiPort2 90

    $base = "http://127.0.0.1:$ApiPort1"
    Write-Step 'Registering and logging in'
    $null = Post-Json "$base/api/auth/register" @{ email = 'verify@example.com'; password = $userPassword } @{}
    $login = Post-Json "$base/api/auth/login" @{ email = 'verify@example.com'; password = $userPassword } @{}
    Assert-True ($null -ne $login.token -and $login.token.Length -gt 20) 'Login did not return a token'
    $headers = @{ Authorization = "Bearer $($login.token)" }

    Write-Step 'Creating CRON, ONCE and MANUAL jobs'
    $now = (Get-Date).ToUniversalTime()
    $evenBoundaryMs = [int](2000 - (($now.Second % 2) * 1000) - $now.Millisecond) + 150
    Start-Sleep -Milliseconds $evenBoundaryMs

    $cronJob = Post-Json "$base/api/jobs" @{
        name = 'verify-cron'
        jobType = 'REPORT'
        params = @{ reportName = 'summary' }
        scheduleKind = 'CRON'
        cronExpression = '*/2 * * * * *'
        timeZone = 'UTC'
    } $headers
    Assert-True ($null -ne $cronJob.id) 'CRON job was not created'

    $onceAt = (Get-Date).ToUniversalTime().AddSeconds(5).ToString('yyyy-MM-ddTHH:mm:ssZ')
    $onceJob = Post-Json "$base/api/jobs" @{
        name = 'verify-once'
        jobType = 'REPORT'
        params = @{ reportName = 'summary' }
        scheduleKind = 'ONCE'
        oneTimeAt = $onceAt
        timeZone = 'UTC'
    } $headers
    Assert-Equal (To-EpochSeconds $onceAt) (To-EpochSeconds $onceJob.nextRunAt) 'ONCE nextRunAt should equal oneTimeAt'

    $manualJob = Post-Json "$base/api/jobs" @{
        name = 'verify-manual'
        jobType = 'REPORT'
        params = @{ reportName = 'summary' }
        scheduleKind = 'MANUAL'
        timeZone = 'UTC'
    } $headers
    Assert-True ($null -eq $manualJob.nextRunAt) 'MANUAL job must have no nextRunAt'

    Write-Step 'Waiting for CRON materialization across both API schedulers'
    $null = Wait-ForRunCount $cronJob.id 3 30
    $cronEpochs = @(Invoke-SqlLines "SELECT FLOOR(EXTRACT(EPOCH FROM scheduled_for))::bigint FROM job_run WHERE job_id = '$($cronJob.id)' ORDER BY scheduled_for" | ForEach-Object { [long]$_ })
    Assert-True ($cronEpochs.Count -ge 3) 'CRON job did not produce enough runs'
    $cronCount = Get-ScalarLong "SELECT COUNT(*) FROM job_run WHERE job_id = '$($cronJob.id)'"
    Assert-Equal $cronCount $cronEpochs.Count 'CRON run count mismatch'
    $cronDistinct = Get-ScalarLong "SELECT COUNT(DISTINCT scheduled_for) FROM job_run WHERE job_id = '$($cronJob.id)'"
    Assert-Equal $cronEpochs.Count $cronDistinct 'CRON produced duplicate scheduled_for values'
    $firstExpected = [long](To-EpochSeconds $cronJob.nextRunAt)
    Assert-Equal $firstExpected $cronEpochs[0] 'First CRON run did not match the job nextRunAt'
    for ($i = 0; $i -lt $cronEpochs.Count; $i++) {
        $expectedEpoch = $firstExpected + ($i * 2)
        Assert-Equal $expectedEpoch $cronEpochs[$i] 'CRON occurrences are not contiguous'
    }
    $nonEven = Get-ScalarLong "SELECT COUNT(*) FROM job_run WHERE job_id = '$($cronJob.id)' AND MOD(EXTRACT(SECOND FROM scheduled_for)::int, 2) <> 0"
    Assert-Equal 0 $nonEven 'CRON run is aligned to the wrong second'
    $nextDeadline = (Get-Date).AddSeconds(6)
    $nextOk = 0
    while ((Get-Date) -lt $nextDeadline) {
        $nextOk = Get-ScalarLong "SELECT COUNT(*) FROM job WHERE id = '$($cronJob.id)' AND next_run_at IS NOT NULL AND next_run_at > now() AND next_run_at > (SELECT MAX(scheduled_for) FROM job_run WHERE job_id = '$($cronJob.id)') AND MOD(EXTRACT(SECOND FROM next_run_at)::int, 2) = 0"
        if ($nextOk -eq 1) {
            break
        }
        Start-Sleep -Milliseconds 250
    }
    Assert-Equal 1 $nextOk 'CRON next_run_at is not a future, aligned occurrence after the last run'

    Write-Step 'Checking schedule preview for the CRON job'
    $preview = Get-Json "$base/api/jobs/$($cronJob.id)/schedule-preview?count=3" $headers
    $previewCount = @($preview.nextRunTimes).Count
    Assert-Equal 3 $previewCount 'Schedule preview did not return the requested count'
    $previewEpochs = @($preview.nextRunTimes | ForEach-Object { To-EpochSeconds $_ })
    Assert-True ($previewEpochs[0] -lt $previewEpochs[1] -and $previewEpochs[1] -lt $previewEpochs[2]) 'Schedule preview is not ordered'
    Assert-True ($previewEpochs[0] -gt [DateTimeOffset]::UtcNow.ToUnixTimeSeconds()) 'Schedule preview contains a past time'

    Write-Step 'Waiting for ONCE materialization'
    $null = Wait-ForRunCount $onceJob.id 1 30
    Start-Sleep -Milliseconds 1600
    $onceCount = Get-ScalarLong "SELECT COUNT(*) FROM job_run WHERE job_id = '$($onceJob.id)'"
    Assert-Equal 1 $onceCount 'ONCE job must run exactly once'
    $onceScheduledEpoch = Get-ScalarLong "SELECT FLOOR(EXTRACT(EPOCH FROM scheduled_for))::bigint FROM job_run WHERE job_id = '$($onceJob.id)'"
    Assert-Equal (To-EpochSeconds $onceAt) $onceScheduledEpoch 'ONCE run scheduled_for mismatch'
    $onceNextCount = Get-ScalarLong "SELECT COUNT(*) FROM job WHERE id = '$($onceJob.id)' AND next_run_at IS NULL"
    Assert-Equal 1 $onceNextCount 'ONCE job next_run_at was not cleared'

    Write-Step 'Triggering the MANUAL job twice'
    $triggerOne = Post-Json "$base/api/jobs/$($manualJob.id)/trigger" @{} $headers
    $triggerTwo = Post-Json "$base/api/jobs/$($manualJob.id)/trigger" @{} $headers
    Assert-True ($triggerOne.id -ne $triggerTwo.id) 'Manual triggers returned the same run id'
    Start-Sleep -Milliseconds 700
    $manualCount = Get-ScalarLong "SELECT COUNT(*) FROM job_run WHERE job_id = '$($manualJob.id)'"
    Assert-Equal 2 $manualCount 'Manual job run count mismatch'
    $manualScheduled = Get-ScalarLong "SELECT COUNT(*) FROM job_run WHERE job_id = '$($manualJob.id)' AND scheduled_for IS NOT NULL"
    Assert-Equal 0 $manualScheduled 'Manual runs must not have scheduled_for'
    $manualType = Get-ScalarLong "SELECT COUNT(*) FROM job_run WHERE job_id = '$($manualJob.id)' AND trigger_kind = 'MANUAL'"
    Assert-Equal 2 $manualType 'Manual runs must use trigger_kind MANUAL'
    $manualNext = Get-ScalarLong "SELECT COUNT(*) FROM job WHERE id = '$($manualJob.id)' AND next_run_at IS NULL"
    Assert-Equal 1 $manualNext 'Manual job next_run_at must remain null'
    $manualPreview = Get-Json "$base/api/jobs/$($manualJob.id)/schedule-preview" $headers
    $manualPreviewCount = @($manualPreview.nextRunTimes).Count
    Assert-Equal 0 $manualPreviewCount 'Manual job preview should be empty'

    $duplicateGroups = Get-ScalarLong "SELECT COUNT(*) FROM (SELECT job_id, scheduled_for FROM job_run WHERE scheduled_for IS NOT NULL GROUP BY job_id, scheduled_for HAVING COUNT(*) > 1) duplicates"
    Assert-Equal 0 $duplicateGroups 'Duplicate scheduled runs were found across all jobs'

    Write-Step 'PASS: no duplicate runs, run counts and next_run_at are correct'
    Write-Host "[verify] CRON runs=$cronCount, ONCE runs=$onceCount, MANUAL runs=$manualCount"
} catch {
    Write-Host "[verify] FAIL: $($_.Exception.Message)"
    $script:exitCode = 1
} finally {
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
