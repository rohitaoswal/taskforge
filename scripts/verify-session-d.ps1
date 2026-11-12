#requires -version 5.1
<#
Session D end-to-end verification.

Starts isolated PostgreSQL and Mailpit containers, the API, two workers and a local HTTP
target, then checks the SSRF policy, Idempotency-Key, EMAIL, REPORT and workers endpoint
through the real API. Throwaway credentials are generated in memory, passed
through child-process environment variables and never printed.
#>

param(
    [int]$PostgresPort = 55435,
    [int]$MailpitSmtpPort = 18102,
    [int]$MailpitHttpPort = 18103,
    [int]$ApiPort = 18085,
    [int]$WorkerPort1 = 18095,
    [int]$WorkerPort2 = 18096,
    [int]$TargetPort = 18101
)

$ErrorActionPreference = 'Stop'
$repoRoot = (Resolve-Path (Join-Path $PSScriptRoot '..')).Path
$projectName = 'taskforge-verify-d-' + ([Guid]::NewGuid().ToString('N').Substring(0, 8))
$tempDir = Join-Path $env:TEMP ('taskforge-verify-d-' + [Guid]::NewGuid().ToString('N').Substring(0, 8))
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
    'TASKFORGE_WORKER_MAX_BACKOFF_SECONDS', 'TASKFORGE_WORKER_VERSION',
    'TASKFORGE_HTTP_ALLOW_PRIVATE_TARGETS', 'TASKFORGE_WORKER_MAX_ABANDONED_THREADS',
    'TASKFORGE_WORKER_HEARTBEAT_INTERVAL_SECONDS',
    'TASKFORGE_SMTP_HOST', 'TASKFORGE_SMTP_PORT', 'TASKFORGE_SMTP_USERNAME',
    'TASKFORGE_SMTP_PASSWORD', 'TASKFORGE_MAIL_FROM'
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
    $smtpUser = 'mailpit-user-' + [Guid]::NewGuid().ToString('N')
    $smtpPassword = 'mailpit-password-' + [Guid]::NewGuid().ToString('N')

    Write-Step 'Starting isolated PostgreSQL and Mailpit'
    $env:POSTGRES_DB = 'taskforge'
    $env:POSTGRES_USER = 'taskforge'
    $env:POSTGRES_PASSWORD = $dbPassword
    $env:POSTGRES_PORT = "$PostgresPort"
    $null = Invoke-Compose @('up', '-d', 'postgres')
    $script:containerId = ((Invoke-Compose @('ps', '-q', 'postgres')) -join "`n").Trim()
    Assert-True ($script:containerId -ne '') 'PostgreSQL container did not start'

    $mailpitName = $projectName + '-mailpit'
    $null = & docker run -d --name $mailpitName -p "$($MailpitSmtpPort):1025" -p "$($MailpitHttpPort):8025" `
        -e MP_SMTP_AUTH_ACCEPT_ANY=1 -e MP_SMTP_AUTH_ALLOW_INSECURE=1 axllent/mailpit:v1.28.0 2>$null
    Assert-True ($LASTEXITCODE -eq 0) 'Mailpit container did not start'

    $deadline = (Get-Date).AddSeconds(90)
    $healthy = $false
    while ((Get-Date) -lt $deadline) {
        $status = (& docker inspect --format '{{.State.Health.Status}}' $script:containerId 2>$null)
        if ($status -eq 'healthy') { $healthy = $true; break }
        Start-Sleep -Milliseconds 500
    }
    Assert-True $healthy 'PostgreSQL did not become healthy'
    Wait-Until {
        try { (Invoke-WebRequest -Uri "http://127.0.0.1:$MailpitHttpPort/api/v1/info" -UseBasicParsing -TimeoutSec 2).StatusCode -eq 200 } catch { $false }
    } 60 'Mailpit to become ready'

    Add-Type -Path (Join-Path $PSScriptRoot 'verify-session-d-target.cs')
    $script:targetTypeLoaded = $true
    [VerifySessionDTarget]::Start($TargetPort)
    Write-Step "Local HTTP target listening on 127.0.0.1:$TargetPort"

    $env:TASKFORGE_DB_URL = "jdbc:postgresql://127.0.0.1:$PostgresPort/taskforge"
    $env:TASKFORGE_DB_USERNAME = 'taskforge'
    $env:TASKFORGE_DB_PASSWORD = $dbPassword
    $env:TASKFORGE_JWT_SECRET = $jwtSecret
    $env:TASKFORGE_JWT_EXPIRY_SECONDS = '600'
    $env:TASKFORGE_HTTP_ALLOWED_HOSTS = '127.0.0.1'
    $env:TASKFORGE_HTTP_ALLOW_PRIVATE_TARGETS = 'false'
    $env:TASKFORGE_SCHEDULER_TICK_INTERVAL_MS = '500'
    $env:TASKFORGE_SCHEDULER_BATCH_SIZE = '100'
    $env:TASKFORGE_SCHEDULER_TICK_ENABLED = 'true'
    $env:TASKFORGE_WORKER_ENABLED = 'true'
    $env:TASKFORGE_WORKER_POLL_INTERVAL = '200ms'
    $env:TASKFORGE_WORKER_CONCURRENCY = '2'
    $env:TASKFORGE_WORKER_HEARTBEAT_INTERVAL = '1s'
    $env:TASKFORGE_WORKER_HEARTBEAT_INTERVAL_SECONDS = '1'
    $env:TASKFORGE_WORKER_LEASE_SECONDS = '5'
    $env:TASKFORGE_WORKER_REAPER_INTERVAL = '500ms'
    $env:TASKFORGE_WORKER_REAPER_BATCH_SIZE = '20'
    $env:TASKFORGE_WORKER_MAX_BACKOFF_SECONDS = '2'
    $env:TASKFORGE_WORKER_MAX_ABANDONED_THREADS = '4'
    $env:TASKFORGE_WORKER_VERSION = 'verify-session-d'
    $env:TASKFORGE_SMTP_HOST = '127.0.0.1'
    $env:TASKFORGE_SMTP_PORT = "$MailpitSmtpPort"
    $env:TASKFORGE_SMTP_USERNAME = $smtpUser
    $env:TASKFORGE_SMTP_PASSWORD = $smtpPassword
    $env:TASKFORGE_MAIL_FROM = 'taskforge@example.com'

    Write-Step "Starting API on port $ApiPort (private targets denied for save-time checks)"
    $env:API_PORT = "$ApiPort"
    $api = Start-Process -FilePath 'java' -ArgumentList @('-jar', $apiJar.FullName) -PassThru -WindowStyle Hidden `
        -RedirectStandardOutput (Join-Path $tempDir 'api-1.out.log') -RedirectStandardError (Join-Path $tempDir 'api-1.err.log')
    $script:apiProcesses += $api
    Wait-ForHealth $ApiPort 90

    $base = "http://127.0.0.1:$ApiPort"
    $null = Post-Json "$base/api/auth/register" @{ email = 'verify-d@example.com'; password = $userPassword } @{}
    $login = Post-Json "$base/api/auth/login" @{ email = 'verify-d@example.com'; password = $userPassword } @{}
    $headers = @{ Authorization = "Bearer $($login.token)" }

    Write-Step 'Checking save-time SSRF and allow-list rejection'
    $rejected = 0
    foreach ($url in @(
        "http://127.0.0.1:$TargetPort/ok",
        'http://169.254.169.254/latest/meta-data/',
        'http://unlisted.example.com/hook',
        'ftp://127.0.0.1/file'
    )) {
        $failed = $false
        try {
            $null = Post-Json "$base/api/jobs" @{
                name = 'reject-' + [Guid]::NewGuid().ToString('N').Substring(0, 8)
                jobType = 'HTTP'; params = @{ url = $url }
                scheduleKind = 'MANUAL'; timeZone = 'UTC'; maxAttempts = 1; retryBackoffSeconds = 1; timeoutSeconds = 5
            } $headers
        } catch { $failed = $true }
        Assert-True $failed "SSRF policy accepted forbidden URL $url"
        $rejected++
    }
    Write-Host "[verify] rejected forbidden HTTP targets=$rejected"

    Write-Step 'Restarting API with private targets allowed for local execution checks only'
    Stop-Process -Id $api.Id -Force
    $null = $api.WaitForExit(10000)
    $env:TASKFORGE_HTTP_ALLOW_PRIVATE_TARGETS = 'true'
    $api = Start-Process -FilePath 'java' -ArgumentList @('-jar', $apiJar.FullName) -PassThru -WindowStyle Hidden `
        -RedirectStandardOutput (Join-Path $tempDir 'api-2.out.log') -RedirectStandardError (Join-Path $tempDir 'api-2.err.log')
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

    Write-Step 'Checking Idempotency-Key on every retry attempt'
    $failJob = Post-Json "$base/api/jobs" @{
        name = 'verify-d-idempotency'; jobType = 'HTTP'
        params = @{ url = "http://127.0.0.1:$TargetPort/fail500"; method = 'POST'; body = 'payload' }
        scheduleKind = 'MANUAL'; timeZone = 'UTC'; maxAttempts = 3; retryBackoffSeconds = 1; timeoutSeconds = 5
    } $headers
    $failRun = Invoke-Trigger $base $failJob.id $headers
    Wait-Until { (Get-Json "$base/api/runs/$($failRun.id)" $headers).state -eq 'DEAD' } 45 'always-failing job to end DEAD'
    $hits = [VerifySessionDTarget]::IdempotencyHitCount($failRun.id)
    Assert-Equal 3 $hits 'Every failed attempt must send Idempotency-Key equal to the run id'
    $failDetail = Get-Json "$base/api/runs/$($failRun.id)" $headers
    Assert-Equal 3 $failDetail.attempts.Count 'Always-failing job must have three attempts'
    Write-Host '[verify] idempotency attempts=3 DEAD'

    Write-Step 'Checking EMAIL delivers exactly one Mailpit message with no credential leak'
    $emailMarker = 'verify-d-email-' + [Guid]::NewGuid().ToString('N').Substring(0, 8)
    $emailJob = Post-Json "$base/api/jobs" @{
        name = 'verify-d-email'; jobType = 'EMAIL'
        params = @{
            to = 'verify-d@example.com'
            subject = "TaskForge $emailMarker"
            body = 'Session D Mailpit verification body'
        }
        scheduleKind = 'MANUAL'; timeZone = 'UTC'; maxAttempts = 1; retryBackoffSeconds = 1; timeoutSeconds = 10
    } $headers
    $emailRun = Invoke-Trigger $base $emailJob.id $headers
    Wait-Until { (Get-Json "$base/api/runs/$($emailRun.id)" $headers).state -eq 'SUCCEEDED' } 30 'EMAIL run to succeed'
    Wait-Until {
        try {
            $messages = Invoke-RestMethod -Uri "http://127.0.0.1:$MailpitHttpPort/api/v1/messages" -TimeoutSec 3
            $messages.total -eq 1
        } catch { $false }
    } 30 'Mailpit to receive exactly one message'
    $messageResponse = Invoke-WebRequest -Uri "http://127.0.0.1:$MailpitHttpPort/api/v1/messages" -UseBasicParsing -TimeoutSec 5
    $allMessages = $messageResponse.Content
    Assert-True ($allMessages.Contains($emailMarker)) 'Mailpit subject marker was not found'
    Assert-NoSecret $allMessages $smtpPassword 'Mailpit message (SMTP password)'
    $parsedMessages = $allMessages | ConvertFrom-Json
    Assert-Equal 1 $parsedMessages.total 'Expected exactly one Mailpit message'
    # Mailpit records the SMTP AUTH username in its own "Username" metadata field on each
    # message. Remove only that Mailpit field, then assert the actual mailbox content
    # (subject, recipients, text) contains neither credential.
    foreach ($mailMessage in @($parsedMessages.messages)) {
        $mailMessage.PSObject.Properties.Remove('Username')
    }
    $mailboxContent = $parsedMessages | ConvertTo-Json -Depth 20 -Compress
    Assert-NoSecret $mailboxContent $smtpUser 'Mailpit message content (SMTP username)'
    Assert-NoSecret $mailboxContent $smtpPassword 'Mailpit message content (SMTP password)'
    $messageId = @($parsedMessages.messages)[0].ID
    Assert-True (-not [string]::IsNullOrWhiteSpace($messageId)) 'Mailpit message id was missing'
    $messageDetail = Get-Raw "http://127.0.0.1:$MailpitHttpPort/api/v1/message/$messageId" @{}
    $detailObject = $messageDetail | ConvertFrom-Json
    Assert-True ($detailObject.Subject.Contains($emailMarker)) 'Mailpit message detail was missing the subject marker'
    Assert-True ($detailObject.Text.Contains('Session D Mailpit verification body')) 'Mailpit message detail was missing the body'
    $detailObject.PSObject.Properties.Remove('Username')
    $detailContent = $detailObject | ConvertTo-Json -Depth 20 -Compress
    Assert-NoSecret $detailContent $smtpUser 'Mailpit message detail content (SMTP username)'
    Assert-NoSecret $detailContent $smtpPassword 'Mailpit message detail content (SMTP password)'
    $emailRunDetail = Get-Raw "$base/api/runs/$($emailRun.id)" $headers
    Assert-NoSecret $emailRunDetail $smtpUser 'EMAIL run detail response (SMTP username)'
    Assert-NoSecret $emailRunDetail $smtpPassword 'EMAIL run detail response (SMTP password)'
    $emailLogs = Get-Raw "$base/api/runs/$($emailRun.id)/logs?size=100" $headers
    Assert-NoSecret $emailLogs $smtpUser 'EMAIL logs response (SMTP username)'
    Assert-NoSecret $emailLogs $smtpPassword 'EMAIL logs response (SMTP password)'
    $dbMailLeaks = Get-ScalarLong "SELECT COUNT(*) FROM run_log WHERE message LIKE '%$smtpPassword%' OR message LIKE '%$smtpUser%'"
    Assert-Equal 0 $dbMailLeaks 'run_log leaked SMTP credentials'
    Write-Host '[verify] Mailpit messages=1'

    Write-Step 'Checking REPORT succeeds and produces identical output on re-execution'
    $reportJob = Post-Json "$base/api/jobs" @{
        name = 'verify-d-report'; jobType = 'REPORT'
        params = @{ reportName = 'jobs-summary' }
        scheduleKind = 'MANUAL'; timeZone = 'UTC'; maxAttempts = 1; retryBackoffSeconds = 1; timeoutSeconds = 10
    } $headers
    $reportRun1 = Invoke-Trigger $base $reportJob.id $headers
    Wait-Until { (Get-Json "$base/api/runs/$($reportRun1.id)" $headers).state -eq 'SUCCEEDED' } 30 'first REPORT run to succeed'
    $reportRun2 = Invoke-Trigger $base $reportJob.id $headers
    Wait-Until { (Get-Json "$base/api/runs/$($reportRun2.id)" $headers).state -eq 'SUCCEEDED' } 30 'second REPORT run to succeed'
    $report1 = Get-Json "$base/api/runs/$($reportRun1.id)" $headers
    $report2 = Get-Json "$base/api/runs/$($reportRun2.id)" $headers
    Assert-Equal $report1.resultOutput $report2.resultOutput 'REPORT output was not byte-identical'
    Assert-True ($report1.resultOutput.StartsWith('job_id,name,job_type')) 'REPORT output missing CSV header'
    Write-Host '[verify] REPORT output identical across 2 runs'

    Write-Step 'Checking /api/workers shows both live, then one stale after kill'
    $workers = Get-Json "$base/api/workers?size=100" $headers
    Assert-True ($workers.totalElements -ge 2) 'Expected at least two workers'
    $liveCount = @($workers.content | Where-Object { $_.status -eq 'LIVE' }).Count
    Assert-True ($liveCount -ge 2) "Expected two live workers, got $liveCount"
    $victim = $script:workerProcesses[0]
    Stop-Process -Id $victim.Id -Force
    $null = $victim.WaitForExit(10000)
    Wait-Until {
        $later = Get-Json "$base/api/workers?size=100" $headers
        @($later.content | Where-Object { $_.status -eq 'STALE' -or $_.status -eq 'STOPPED' }).Count -ge 1
    } 30 'killed worker to become stale'

    Write-Step 'PASS: SSRF policy, idempotency, EMAIL, REPORT and workers endpoint verified'
    Write-Host '[verify] save-time rejection=4/4; idempotency attempts=3; Mailpit messages=1; REPORT identical; workers live=2 then stale=1'
} catch {
    Write-Host "[verify] FAIL: $($_.Exception.Message)"
    $script:exitCode = 1
} finally {
    if ($script:targetTypeLoaded) { try { [VerifySessionDTarget]::Stop() } catch { } }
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
        if ($mailpitName) { $null = & docker rm -f $mailpitName 2>$null }
    } catch { }
    if (Test-Path $tempDir) { Remove-Item -LiteralPath $tempDir -Recurse -Force -ErrorAction SilentlyContinue }
    foreach ($key in $envKeys) {
        $previous = $savedEnv[$key]
        if ($null -eq $previous) { [Environment]::SetEnvironmentVariable($key, $null, 'Process') }
        else { [Environment]::SetEnvironmentVariable($key, $previous, 'Process') }
    }
}

exit $script:exitCode
