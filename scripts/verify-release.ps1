#requires -version 7.0
<#
TaskForge release verification.

Builds and starts the complete Docker Compose deployment twice:
  1. Default Compose configuration for SSRF, frontend, SPA, runtime config and CORS checks.
  2. Demo override for scheduled execution, retry exhaustion and real worker crash recovery.

All secrets are generated in memory or a temporary env file outside the repository and are
never printed. Every stack uses a unique Compose project name and is removed in finally.
#>

param(
    [int]$TimeoutSeconds = 300,
    [switch]$SkipBuild
)

$ErrorActionPreference = 'Stop'
$repoRoot = (Resolve-Path (Join-Path $PSScriptRoot '..')).Path
$frontendDir = Join-Path $repoRoot 'frontend'
$defaultCompose = Join-Path $repoRoot 'docker-compose.yml'
$demoCompose = Join-Path $repoRoot 'docker-compose.demo.yml'
$runId = [Guid]::NewGuid().ToString('N').Substring(0, 8)
$defaultProject = "tf-verify-default-$runId"
$demoProject = "tf-verify-demo-$runId"
$buildProject = "tf-verify-build-$runId"
$tempDir = Join-Path $env:TEMP ("taskforge-verify-release-$runId")
New-Item -ItemType Directory -Path $tempDir -Force | Out-Null

$script:exitCode = 0
$script:sensitiveValues = New-Object System.Collections.Generic.List[string]
$script:activeStacks = New-Object System.Collections.Generic.List[object]
$script:savedEnvironment = @{}
$script:reacquireSeconds = $null
$script:completionSeconds = $null

function Add-Sensitive([string]$value) {
    if ($value) { $script:sensitiveValues.Add($value) | Out-Null }
}

function Protect-Text([string]$text) {
    if ($null -eq $text) { return '' }
    $protected = $text
    foreach ($secret in $script:sensitiveValues) {
        if ($secret) { $protected = $protected.Replace($secret, '[REDACTED]') }
    }
    $protected = [regex]::Replace($protected, '(?i)Bearer\s+[A-Za-z0-9._~+/=-]+', 'Bearer [REDACTED]')
    $protected = [regex]::Replace($protected, 'eyJ[A-Za-z0-9_-]+\.[A-Za-z0-9_-]+\.[A-Za-z0-9_-]+', '[REDACTED_JWT]')
    return $protected
}

function Write-Step([string]$message) { Write-Host "[verify-release] $message" }

function Assert-True([bool]$condition, [string]$message) {
    if (-not $condition) { throw $message }
}

function Assert-Equal($expected, $actual, [string]$message) {
    if ("$expected" -ne "$actual") {
        throw "$message (expected [$expected], got [$actual])"
    }
}

function Assert-Contains([string]$text, [string]$needle, [string]$message) {
    if ($null -eq $text -or -not $text.ToLowerInvariant().Contains($needle.ToLowerInvariant())) {
        throw "$message (missing [$needle])"
    }
}

function Get-FreeTcpPort {
    $listener = [System.Net.Sockets.TcpListener]::new([System.Net.IPAddress]::Loopback, 0)
    try {
        $listener.Start()
        return [int]$listener.LocalEndpoint.Port
    } finally {
        $listener.Stop()
    }
}

function Get-UniqueFreePort([System.Collections.Generic.HashSet[int]]$used) {
    while ($true) {
        $port = Get-FreeTcpPort
        if ($used.Add($port)) { return $port }
    }
}

function Invoke-External {
    param(
        [string]$FilePath,
        [string[]]$Arguments,
        [switch]$AllowFailure
    )
    $previous = $ErrorActionPreference
    $ErrorActionPreference = 'Continue'
    try {
        $output = & $FilePath @Arguments 2>&1
        $exitCode = $LASTEXITCODE
    } finally {
        $ErrorActionPreference = $previous
    }
    $lines = @($output | ForEach-Object { "$_" })
    if (-not $AllowFailure -and $exitCode -ne 0) {
        throw "Command failed (exit $exitCode): $FilePath $($Arguments -join ' ')\n$(Protect-Text ($lines -join "`n"))"
    }
    return [pscustomobject]@{ ExitCode = $exitCode; Output = $lines; Text = ($lines -join "`n") }
}

function Invoke-Compose {
    param(
        [string]$Project,
        [string]$EnvFile,
        [string[]]$Files,
        [string[]]$Arguments,
        [switch]$AllowFailure
    )
    $dockerArguments = @('compose', '-p', $Project, '--env-file', $EnvFile)
    foreach ($file in $Files) { $dockerArguments += @('-f', $file) }
    $dockerArguments += $Arguments
    return Invoke-External -FilePath 'docker' -Arguments $dockerArguments -AllowFailure:$AllowFailure
}

function Register-Stack([string]$Project, [string]$EnvFile, [string[]]$Files) {
    $script:activeStacks.Add([pscustomobject]@{ Project = $Project; EnvFile = $EnvFile; Files = $Files }) | Out-Null
}

function Get-ComposeConfigJson {
    param([string]$EnvFile, [string[]]$Files)
    $result = Invoke-Compose -Project 'tf-verify-config' -EnvFile $EnvFile -Files $Files -Arguments @('config', '--format', 'json')
    try {
        return ($result.Text | ConvertFrom-Json -Depth 100)
    } catch {
        throw "Docker Compose did not return valid JSON configuration: $($_.Exception.Message)"
    }
}

function Invoke-Api {
    param(
        [string]$Method,
        [string]$Url,
        [hashtable]$Headers = @{},
        $Body = $null
    )
    $parameters = @{
        Method = $Method
        Uri = $Url
        Headers = $Headers
        SkipHttpErrorCheck = $true
        TimeoutSec = 20
    }
    if ($null -ne $Body) {
        $parameters.ContentType = 'application/json'
        $parameters.Body = ($Body | ConvertTo-Json -Depth 20 -Compress)
    }
    $response = Invoke-WebRequest @parameters
    $content = if ($null -eq $response.Content) { '' } else { [string]$response.Content }
    $json = $null
    if ($content) {
        try { $json = $content | ConvertFrom-Json -Depth 50 } catch { }
    }
    return [pscustomobject]@{ Status = [int]$response.StatusCode; Headers = $response.Headers; Content = $content; Json = $json }
}

function Get-HeaderValue($Response, [string]$Name) {
    $value = $Response.Headers[$Name]
    if ($null -eq $value) { return '' }
    return (@($value) -join ',')
}

function Assert-ApiStatus($Response, [int]$Expected, [string]$Context) {
    if ($Response.Status -ne $Expected) {
        $body = if ($Response.Content.Length -gt 1200) { $Response.Content.Substring(0, 1200) } else { $Response.Content }
        throw "$Context returned HTTP $($Response.Status), expected $Expected. Body: $(Protect-Text $body)"
    }
}

function Wait-Until {
    param(
        [scriptblock]$Condition,
        [int]$Seconds,
        [string]$Description,
        [int]$PollMilliseconds = 500
    )
    $deadline = (Get-Date).AddSeconds($Seconds)
    $lastError = $null
    while ((Get-Date) -lt $deadline) {
        try {
            $result = & $Condition
            if ($result) { return $result }
        } catch {
            $lastError = $_.Exception.Message
        }
        Start-Sleep -Milliseconds $PollMilliseconds
    }
    $suffix = if ($lastError) { " Last error: $(Protect-Text $lastError)" } else { '' }
    throw "Timed out after $Seconds seconds waiting for $Description.$suffix"
}

function Parse-Instant($Value) {
    if ($Value -is [DateTimeOffset]) { return $Value.ToUniversalTime() }
    if ($Value -is [DateTime]) { return [DateTimeOffset]::new($Value.ToUniversalTime()) }
    return [DateTimeOffset]::Parse([string]$Value, [Globalization.CultureInfo]::InvariantCulture, [Globalization.DateTimeStyles]::RoundtripKind).ToUniversalTime()
}

function Parse-DockerTimestamp([string]$Value) {
    $match = [regex]::Match($Value.Trim(), '^(\d{4}-\d{2}-\d{2}T\d{2}:\d{2}:\d{2})(?:\.(\d+))?(Z|[+-]\d{2}:\d{2})$')
    if (-not $match.Success) { throw "Unrecognized Docker timestamp: $Value" }
    $fraction = if ($match.Groups[2].Success) { $match.Groups[2].Value.PadRight(7, '0').Substring(0, 7) } else { '0000000' }
    $normalized = "$($match.Groups[1].Value).$fraction$($match.Groups[3].Value)"
    return [DateTimeOffset]::Parse($normalized, [Globalization.CultureInfo]::InvariantCulture, [Globalization.DateTimeStyles]::AssumeUniversal).ToUniversalTime()
}

function Get-ContainerId {
    param([string]$Project, [string]$EnvFile, [string[]]$Files, [string]$Service)
    $result = Invoke-Compose -Project $Project -EnvFile $EnvFile -Files $Files -Arguments @('ps', '-q', $Service)
    $containerId = $result.Text.Trim()
    Assert-True ($containerId -ne '') "Container for service $Service was not found"
    return $containerId
}

function Wait-StackHealthy {
    param([string]$Project, [string]$EnvFile, [string[]]$Files, [string[]]$Services, [int]$Seconds)
    $deadline = (Get-Date).AddSeconds($Seconds)
    $details = @()
    while ((Get-Date) -lt $deadline) {
        $allHealthy = $true
        $details = @()
        foreach ($service in $Services) {
            $containerId = ''
            try { $containerId = Get-ContainerId $Project $EnvFile $Files $service } catch {
                $details += "$service=missing"
                $allHealthy = $false
                continue
            }
            $stateResult = Invoke-External -FilePath 'docker' -Arguments @('inspect', '--format', '{{.State.Status}}', $containerId) -AllowFailure
            $healthResult = Invoke-External -FilePath 'docker' -Arguments @('inspect', '--format', '{{if .State.Health}}{{.State.Health.Status}}{{else}}none{{end}}', $containerId) -AllowFailure
            $state = $stateResult.Text.Trim()
            $health = $healthResult.Text.Trim()
            $details += "$service=$state/$health"
            if ($state -ne 'running' -or $health -ne 'healthy') { $allHealthy = $false }
        }
        if ($allHealthy) { return }
        Start-Sleep -Seconds 1
    }
    throw "Timed out waiting for healthy stack: $($details -join ', ')"
}

function New-AuthSession([string]$ApiBase) {
    $email = "release-$([Guid]::NewGuid().ToString('N'))@example.test"
    $password = "Tf!$([Guid]::NewGuid().ToString('N'))$([Guid]::NewGuid().ToString('N'))"
    Add-Sensitive $password
    $register = Invoke-Api -Method 'POST' -Url "$ApiBase/api/auth/register" -Body @{ email = $email; password = $password }
    Assert-ApiStatus $register 201 'Register unique release user'
    $login = Invoke-Api -Method 'POST' -Url "$ApiBase/api/auth/login" -Body @{ email = $email; password = $password }
    Assert-ApiStatus $login 200 'Log in release user'
    $token = [string]$login.Json.token
    Assert-True (-not [string]::IsNullOrWhiteSpace($token)) 'Login returned no bearer token'
    Add-Sensitive $token
    $headers = @{ Authorization = "Bearer $token" }
    $me = Invoke-Api -Method 'GET' -Url "$ApiBase/api/auth/me" -Headers $headers
    Assert-ApiStatus $me 200 'Authenticated /api/auth/me request'
    Assert-Equal $email $me.Json.email 'Authenticated user email mismatch'
    return [pscustomobject]@{ Email = $email; Password = $password; Token = $token; Headers = $headers }
}

function New-HttpJob {
    param(
        [string]$ApiBase,
        [hashtable]$Headers,
        [string]$Name,
        [string]$Url,
        [string]$ScheduleKind = 'MANUAL',
        [string]$CronExpression = '',
        [int]$MaxAttempts = 3,
        [int]$RetryBackoffSeconds = 0,
        [int]$TimeoutSeconds = 10
    )
    $body = @{
        name = $Name
        jobType = 'HTTP'
        params = @{ url = $Url; method = 'GET' }
        scheduleKind = $ScheduleKind
        timeZone = 'UTC'
        maxAttempts = $MaxAttempts
        retryBackoffSeconds = $RetryBackoffSeconds
        timeoutSeconds = $TimeoutSeconds
    }
    if ($ScheduleKind -eq 'CRON') { $body.cronExpression = $CronExpression }
    $response = Invoke-Api -Method 'POST' -Url "$ApiBase/api/jobs" -Headers $Headers -Body $body
    Assert-ApiStatus $response 201 "Create job $Name"
    return $response.Json
}

function Trigger-Job {
    param([string]$ApiBase, [hashtable]$Headers, [string]$JobId)
    $response = Invoke-Api -Method 'POST' -Url "$ApiBase/api/jobs/$JobId/trigger" -Headers $Headers
    Assert-ApiStatus $response 202 "Trigger job $JobId"
    return $response.Json
}

function Get-RunDetail {
    param([string]$ApiBase, [hashtable]$Headers, [string]$RunId)
    $response = Invoke-Api -Method 'GET' -Url "$ApiBase/api/runs/$RunId" -Headers $Headers
    Assert-ApiStatus $response 200 "Get run $RunId"
    return $response.Json
}

function Invoke-PostgresScalar {
    param([string]$Project, [string]$EnvFile, [string[]]$Files, [string]$Database, [string]$User, [string]$Sql)
    $containerId = Get-ContainerId $Project $EnvFile $Files 'postgres'
    $result = Invoke-External -FilePath 'docker' -Arguments @(
        'exec', $containerId, 'psql', '-U', $User, '-d', $Database, '-t', '-A',
        '-v', 'ON_ERROR_STOP=1', '-c', $Sql
    )
    return $result.Text.Trim()
}

function Write-StackDiagnostics([object]$Stack) {
    try {
        $logs = Invoke-Compose -Project $Stack.Project -EnvFile $Stack.EnvFile -Files $Stack.Files -Arguments @('logs', '--no-color', '--tail', '120') -AllowFailure
        if ($logs.Text) {
            Write-Host "[verify-release] Diagnostics for $($Stack.Project):"
            Write-Host (Protect-Text $logs.Text)
        }
    } catch { }
}

function Stop-Stack([object]$Stack) {
    try {
        $null = Invoke-Compose -Project $Stack.Project -EnvFile $Stack.EnvFile -Files $Stack.Files -Arguments @('down', '-v', '--remove-orphans') -AllowFailure
    } catch { }
}

$usedPorts = [System.Collections.Generic.HashSet[int]]::new()
$defaultApiPort = Get-UniqueFreePort $usedPorts
$defaultFrontendPort = Get-UniqueFreePort $usedPorts
$defaultMailpitUiPort = Get-UniqueFreePort $usedPorts
$defaultMailpitSmtpPort = Get-UniqueFreePort $usedPorts
$demoApiPort = Get-UniqueFreePort $usedPorts
$demoFrontendPort = Get-UniqueFreePort $usedPorts
$demoMailpitUiPort = Get-UniqueFreePort $usedPorts
$demoMailpitSmtpPort = Get-UniqueFreePort $usedPorts

$securityEnvFile = Join-Path $tempDir 'security-defaults.env'
$defaultEnvFile = Join-Path $tempDir 'default-stack.env'
$demoEnvFile = Join-Path $tempDir 'demo-stack.env'

$postgresPassword = 'pg-' + [Guid]::NewGuid().ToString('N') + [Guid]::NewGuid().ToString('N')
$jwtSecret = 'jwt-' + [Guid]::NewGuid().ToString('N') + [Guid]::NewGuid().ToString('N') + [Guid]::NewGuid().ToString('N')
Add-Sensitive $postgresPassword
Add-Sensitive $jwtSecret

$utf8NoBom = New-Object System.Text.UTF8Encoding($false)
[IO.File]::WriteAllLines($securityEnvFile, @(
    "POSTGRES_PASSWORD=$postgresPassword",
    "TASKFORGE_JWT_SECRET=$jwtSecret"
), $utf8NoBom)

$privateTargets = @(
    'localhost',
    '127.0.0.1',
    '169.254.169.254',
    '[fd00:ec2::254]',
    '10.0.0.1',
    '172.16.0.1',
    '192.168.1.1',
    '[::1]'
) -join ','

[IO.File]::WriteAllLines($defaultEnvFile, @(
    "POSTGRES_PASSWORD=$postgresPassword",
    "TASKFORGE_JWT_SECRET=$jwtSecret",
    'POSTGRES_DB=taskforge',
    'POSTGRES_USER=taskforge',
    "TASKFORGE_API_PORT=$defaultApiPort",
    "TASKFORGE_FRONTEND_PORT=$defaultFrontendPort",
    "TASKFORGE_MAILPIT_UI_PORT=$defaultMailpitUiPort",
    "TASKFORGE_MAILPIT_SMTP_PORT=$defaultMailpitSmtpPort",
    "TASKFORGE_API_BASE_URL=http://127.0.0.1:$defaultApiPort",
    "TASKFORGE_CORS_ALLOWED_ORIGINS=http://127.0.0.1:$defaultFrontendPort",
    "TASKFORGE_HTTP_ALLOWED_HOSTS=$privateTargets",
    'TASKFORGE_HTTP_ALLOW_PRIVATE_TARGETS=false',
    'TASKFORGE_HTTP_ALLOW_ANY_PUBLIC_HOST=false',
    'TASKFORGE_AI_ENABLED=false'
), $utf8NoBom)

[IO.File]::WriteAllLines($demoEnvFile, @(
    "POSTGRES_PASSWORD=$postgresPassword",
    "TASKFORGE_JWT_SECRET=$jwtSecret",
    'POSTGRES_DB=taskforge',
    'POSTGRES_USER=taskforge',
    "TASKFORGE_API_PORT=$demoApiPort",
    "TASKFORGE_FRONTEND_PORT=$demoFrontendPort",
    "TASKFORGE_MAILPIT_UI_PORT=$demoMailpitUiPort",
    "TASKFORGE_MAILPIT_SMTP_PORT=$demoMailpitSmtpPort",
    "TASKFORGE_API_BASE_URL=http://127.0.0.1:$demoApiPort",
    "TASKFORGE_CORS_ALLOWED_ORIGINS=http://127.0.0.1:$demoFrontendPort",
    'TASKFORGE_HTTP_ALLOWED_HOSTS=demo-target',
    'TASKFORGE_HTTP_ALLOW_PRIVATE_TARGETS=false',
    'TASKFORGE_HTTP_ALLOW_ANY_PUBLIC_HOST=false',
    'TASKFORGE_AI_ENABLED=false',
    'TASKFORGE_SCHEDULER_TICK_INTERVAL_MS=500',
    'TASKFORGE_WORKER_POLL_INTERVAL=500ms',
    'TASKFORGE_WORKER_CONCURRENCY=1',
    'TASKFORGE_WORKER_HEARTBEAT_INTERVAL=2s',
    'TASKFORGE_WORKER_HEARTBEAT_STALE_AFTER=6s',
    'TASKFORGE_WORKER_LEASE_SECONDS=8',
    'TASKFORGE_WORKER_REAPER_INTERVAL=1s',
    'TASKFORGE_WORKER_REAPER_BATCH_SIZE=20',
    'TASKFORGE_WORKER_MAX_BACKOFF_SECONDS=10',
    'TASKFORGE_WORKER_VERSION=verify-release'
), $utf8NoBom)

try {
    $dockerVersion = Invoke-External -FilePath 'docker' -Arguments @('version', '--format', '{{.Server.Version}}')
    Assert-True ($dockerVersion.Text.Trim() -ne '') 'Docker engine is unavailable'
    Assert-True ($null -ne (Get-Command npm -ErrorAction SilentlyContinue)) 'npm is not installed'

    Write-Step 'Validating Compose models and security defaults'
    $securityConfig = Get-ComposeConfigJson -EnvFile $securityEnvFile -Files @($defaultCompose)
    $defaultApiEnv = $securityConfig.services.api.environment
    Assert-Equal 'false' "$($defaultApiEnv.TASKFORGE_HTTP_ALLOW_PRIVATE_TARGETS)" 'Default Compose must block private targets'
    Assert-Equal 'false' "$($defaultApiEnv.TASKFORGE_HTTP_ALLOW_ANY_PUBLIC_HOST)" 'Default Compose must disable unrestricted public hosts'
    Assert-Equal 'false' "$($defaultApiEnv.TASKFORGE_AI_ENABLED)" 'Default Compose must disable AI diagnosis'
    Assert-True ([string]::IsNullOrEmpty("$($defaultApiEnv.TASKFORGE_HTTP_ALLOWED_HOSTS)")) 'Default Compose allow-list must start empty'
    $postgresPorts = @($securityConfig.services.postgres.ports | Where-Object { $_ })
    Assert-Equal 0 $postgresPorts.Count 'PostgreSQL must not be published to the host'
    foreach ($requiredService in @('postgres', 'mailpit', 'api', 'worker-a', 'worker-b', 'frontend')) {
        Assert-True ($securityConfig.services.PSObject.Properties.Name -contains $requiredService) "Default Compose is missing $requiredService"
    }

    $demoConfig = Get-ComposeConfigJson -EnvFile $demoEnvFile -Files @($defaultCompose, $demoCompose)
    $demoApiEnv = $demoConfig.services.api.environment
    Assert-Equal 'true' "$($demoApiEnv.TASKFORGE_HTTP_ALLOW_PRIVATE_TARGETS)" 'Demo override must explicitly enable private targets'
    Assert-Equal 'false' "$($demoApiEnv.TASKFORGE_HTTP_ALLOW_ANY_PUBLIC_HOST)" 'Demo override must keep unrestricted public hosts disabled'
    Assert-Equal 'false' "$($demoApiEnv.TASKFORGE_AI_ENABLED)" 'Demo override must keep AI disabled'
    Assert-Equal 'demo-target' "$($demoApiEnv.TASKFORGE_HTTP_ALLOWED_HOSTS)" 'Demo override allow-list must contain only the controlled target'
    Assert-True ($demoConfig.services.PSObject.Properties.Name -contains 'demo-target') 'Demo override is missing demo-target'

    if (-not $SkipBuild) {
        Write-Step 'Building API, worker and frontend images'
        $null = Invoke-Compose -Project $buildProject -EnvFile $defaultEnvFile -Files @($defaultCompose) -Arguments @('build', 'api', 'worker-a', 'frontend')
    } else {
        foreach ($image in @('taskforge-api:local', 'taskforge-worker:local', 'taskforge-frontend:local')) {
            $null = Invoke-External -FilePath 'docker' -Arguments @('image', 'inspect', $image)
        }
    }

    Write-Step 'Starting default deployment for SSRF, frontend and CORS verification'
    Register-Stack $defaultProject $defaultEnvFile @($defaultCompose)
    $null = Invoke-Compose -Project $defaultProject -EnvFile $defaultEnvFile -Files @($defaultCompose) -Arguments @('up', '-d', '--no-build')
    Wait-StackHealthy $defaultProject $defaultEnvFile @($defaultCompose) @('postgres', 'mailpit', 'api', 'worker-a', 'worker-b', 'frontend') $TimeoutSeconds

    $defaultApi = "http://127.0.0.1:$defaultApiPort"
    $defaultFrontend = "http://127.0.0.1:$defaultFrontendPort"
    $defaultSession = New-AuthSession $defaultApi

    Write-Step 'Verifying default SSRF protections'
    $ssrfCases = @(
        @{ Url = 'http://localhost:8080/x'; Reason = 'loopback address' },
        @{ Url = 'http://127.0.0.1:8080/x'; Reason = 'loopback address' },
        @{ Url = 'http://169.254.169.254/latest/meta-data'; Reason = 'cloud-metadata address' },
        @{ Url = 'http://[fd00:ec2::254]/latest/meta-data'; Reason = 'cloud-metadata address' },
        @{ Url = 'http://10.0.0.1/x'; Reason = 'private address' },
        @{ Url = 'http://172.16.0.1/x'; Reason = 'private address' },
        @{ Url = 'http://192.168.1.1/x'; Reason = 'private address' },
        @{ Url = 'http://[::1]/x'; Reason = 'loopback address' },
        @{ Url = 'http://example.com/x'; Reason = 'not allow-listed' }
    )
    foreach ($case in $ssrfCases) {
        $response = Invoke-Api -Method 'POST' -Url "$defaultApi/api/jobs" -Headers $defaultSession.Headers -Body @{
            name = "ssrf-$([Guid]::NewGuid().ToString('N').Substring(0, 12))"
            jobType = 'HTTP'
            params = @{ url = $case.Url; method = 'GET' }
            scheduleKind = 'MANUAL'
            timeZone = 'UTC'
            maxAttempts = 1
            retryBackoffSeconds = 0
            timeoutSeconds = 5
        }
        Assert-ApiStatus $response 400 "Reject SSRF target $($case.Url)"
        Assert-Equal 'INVALID_JOB_CONFIGURATION' $response.Json.code "SSRF response code for $($case.Url)"
        $reason = [string]$response.Json.fieldErrors.'params.url'
        Assert-Contains $reason $case.Reason "SSRF rejection reason for $($case.Url)"
    }

    Write-Step 'Verifying production frontend, SPA fallback, runtime config and CORS'
    $frontendRoot = Invoke-WebRequest -Uri "$defaultFrontend/" -SkipHttpErrorCheck -TimeoutSec 10
    Assert-Equal 200 ([int]$frontendRoot.StatusCode) 'Frontend root status'
    Assert-Contains ([string]$frontendRoot.Content) 'id="root"' 'Frontend root HTML'
    Assert-Contains (Get-HeaderValue $frontendRoot 'Content-Security-Policy') "frame-ancestors 'none'" 'Frontend CSP'
    Assert-Equal 'DENY' (Get-HeaderValue $frontendRoot 'X-Frame-Options') 'Frontend X-Frame-Options'
    Assert-Equal 'nosniff' (Get-HeaderValue $frontendRoot 'X-Content-Type-Options') 'Frontend nosniff header'

    $spaRoute = Invoke-WebRequest -Uri "$defaultFrontend/jobs/123" -SkipHttpErrorCheck -TimeoutSec 10
    Assert-Equal 200 ([int]$spaRoute.StatusCode) 'SPA route status'
    Assert-Contains ([string]$spaRoute.Content) 'id="root"' 'SPA fallback HTML'
    Assert-Contains ([string]$spaRoute.Content) '/runtime-config.js' 'SPA runtime config script'

    $runtimeConfig = Invoke-WebRequest -Uri "$defaultFrontend/runtime-config.js" -SkipHttpErrorCheck -TimeoutSec 10
    Assert-Equal 200 ([int]$runtimeConfig.StatusCode) 'Runtime config status'
    Assert-Contains ([string]$runtimeConfig.Content) "`"API_BASE_URL`":`"$defaultApi`"" 'Runtime config API_BASE_URL'

    $preflight = Invoke-Api -Method 'OPTIONS' -Url "$defaultApi/api/jobs" -Headers @{
        Origin = $defaultFrontend
        'Access-Control-Request-Method' = 'POST'
        'Access-Control-Request-Headers' = 'authorization,content-type'
    }
    Assert-Equal 200 $preflight.Status 'CORS preflight status'
    Assert-Equal $defaultFrontend (Get-HeaderValue $preflight 'Access-Control-Allow-Origin') 'CORS allowed origin'
    Assert-Contains (Get-HeaderValue $preflight 'Access-Control-Allow-Methods') 'POST' 'CORS allowed methods'
    Assert-Contains (Get-HeaderValue $preflight 'Access-Control-Allow-Headers') 'authorization' 'CORS allowed headers'

    $healthWithOrigin = Invoke-Api -Method 'GET' -Url "$defaultApi/api/health" -Headers @{ Origin = $defaultFrontend }
    Assert-Equal 200 $healthWithOrigin.Status 'CORS health request status'
    Assert-Equal $defaultFrontend (Get-HeaderValue $healthWithOrigin 'Access-Control-Allow-Origin') 'CORS actual response origin'

    $disallowed = Invoke-Api -Method 'OPTIONS' -Url "$defaultApi/api/jobs" -Headers @{
        Origin = 'http://untrusted.example.test'
        'Access-Control-Request-Method' = 'POST'
    }
    Assert-Equal 403 $disallowed.Status 'Disallowed CORS origin status'
    Assert-True ((Get-HeaderValue $disallowed 'Access-Control-Allow-Origin') -ne 'http://untrusted.example.test') 'Disallowed CORS origin received an allow header'

    Write-Step 'Stopping default deployment and starting demo deployment'
    $defaultStack = $script:activeStacks | Where-Object { $_.Project -eq $defaultProject } | Select-Object -First 1
    Stop-Stack $defaultStack
    $script:activeStacks.Remove($defaultStack) | Out-Null

    Register-Stack $demoProject $demoEnvFile @($defaultCompose, $demoCompose)
    $null = Invoke-Compose -Project $demoProject -EnvFile $demoEnvFile -Files @($defaultCompose, $demoCompose) -Arguments @('up', '-d', '--no-build')
    Wait-StackHealthy $demoProject $demoEnvFile @($defaultCompose, $demoCompose) @('postgres', 'mailpit', 'demo-target', 'api', 'worker-a', 'worker-b', 'frontend') $TimeoutSeconds

    $demoApi = "http://127.0.0.1:$demoApiPort"
    $demoFrontend = "http://127.0.0.1:$demoFrontendPort"
    $demoSession = New-AuthSession $demoApi

    Write-Step 'Verifying scheduled CRON execution'
    $cronJob = New-HttpJob -ApiBase $demoApi -Headers $demoSession.Headers -Name "verify-cron-$runId" -Url 'http://demo-target:8080/ok' -ScheduleKind 'CRON' -CronExpression '*/10 * * * * *' -MaxAttempts 2 -RetryBackoffSeconds 0 -TimeoutSeconds 10
    $scheduledRun = Wait-Until -Seconds 45 -Description 'scheduled CRON run to succeed' -Condition {
        $runs = Invoke-Api -Method 'GET' -Url "$demoApi/api/jobs/$($cronJob.id)/runs?page=0&size=20" -Headers $demoSession.Headers
        if ($runs.Status -ne 200) { return $false }
        @($runs.Json.content | Where-Object {
            $_.triggerKind -eq 'SCHEDULED' -and $_.state -eq 'SUCCEEDED' -and $null -ne $_.scheduledFor
        }) | Select-Object -First 1
    }
    $scheduledDetail = Get-RunDetail $demoApi $demoSession.Headers $scheduledRun.id
    Assert-Equal 'SUCCEEDED' $scheduledDetail.state 'Scheduled run final state'
    Assert-Equal 'SCHEDULED' $scheduledDetail.triggerKind 'Scheduled run trigger kind'
    Assert-True ($null -ne $scheduledDetail.scheduledFor) 'Scheduled run has no scheduledFor instant'
    $scheduledAttempts = @($scheduledDetail.attempts)
    Assert-True ($scheduledAttempts.Count -ge 1) 'Scheduled run has no persisted attempt'
    Assert-Equal 'SUCCEEDED' $scheduledAttempts[0].status 'Scheduled attempt status'
    Assert-True (-not [string]::IsNullOrWhiteSpace([string]$scheduledAttempts[0].workerId)) 'Scheduled attempt has no workerId'
    Assert-True ($null -ne $scheduledAttempts[0].startedAt -and $null -ne $scheduledAttempts[0].finishedAt) 'Scheduled attempt is missing timestamps'
    $disable = Invoke-Api -Method 'POST' -Url "$demoApi/api/jobs/$($cronJob.id)/disable" -Headers $demoSession.Headers
    Assert-ApiStatus $disable 200 'Disable scheduled verification job'

    Write-Step 'Verifying retry exhaustion and backoff'
    $retryJob = New-HttpJob -ApiBase $demoApi -Headers $demoSession.Headers -Name "verify-retry-$runId" -Url 'http://demo-target:8080/fail' -MaxAttempts 3 -RetryBackoffSeconds 1 -TimeoutSeconds 5
    $retryRun = Trigger-Job $demoApi $demoSession.Headers $retryJob.id
    $deadDetail = Wait-Until -Seconds 45 -Description 'retry run to reach DEAD after three attempts' -Condition {
        $detail = Get-RunDetail $demoApi $demoSession.Headers $retryRun.id
        if ($detail.state -eq 'DEAD' -and @($detail.attempts).Count -eq 3) { return $detail }
        return $false
    }
    Assert-Equal 'DEAD' $deadDetail.state 'Retry run final state'
    Assert-Equal 3 @($deadDetail.attempts).Count 'Retry run attempt count'
    $attempts = @($deadDetail.attempts | Sort-Object attemptNo)
    foreach ($attempt in $attempts) {
        Assert-Equal 'FAILED' $attempt.status "Attempt $($attempt.attemptNo) status"
        Assert-True (-not [string]::IsNullOrWhiteSpace([string]$attempt.workerId)) "Attempt $($attempt.attemptNo) workerId"
        Assert-True (-not [string]::IsNullOrWhiteSpace([string]$attempt.errorMessage)) "Attempt $($attempt.attemptNo) errorMessage"
    }
    $gap1 = ((Parse-Instant $attempts[1].startedAt) - (Parse-Instant $attempts[0].finishedAt)).TotalSeconds
    $gap2 = ((Parse-Instant $attempts[2].startedAt) - (Parse-Instant $attempts[1].finishedAt)).TotalSeconds
    Assert-True ($gap1 -ge 0.85 -and $gap1 -lt 12.0) "First retry backoff was not observed (measured $([Math]::Round($gap1, 2))s)"
    Assert-True ($gap2 -ge 1.85 -and $gap2 -lt 15.0) "Second retry backoff was not observed (measured $([Math]::Round($gap2, 2))s)"
    Write-Step ("Retry backoff observed: first={0:N2}s, second={1:N2}s" -f $gap1, $gap2)

    Write-Step 'Verifying distributed worker crash recovery'
    $demoFiles = @($defaultCompose, $demoCompose)
    $crashJob = New-HttpJob -ApiBase $demoApi -Headers $demoSession.Headers -Name "verify-crash-$runId" -Url 'http://demo-target:8080/slow?seconds=20' -MaxAttempts 2 -RetryBackoffSeconds 0 -TimeoutSeconds 45
    $crashRun = Trigger-Job $demoApi $demoSession.Headers $crashJob.id

    $runningDetail = Wait-Until -Seconds 20 -PollMilliseconds 100 -Description 'crash-recovery job to be claimed and running' -Condition {
        $detail = Get-RunDetail $demoApi $demoSession.Headers $crashRun.id
        $attempt = @($detail.attempts | Where-Object { $_.attemptNo -eq 1 }) | Select-Object -First 1
        if ($detail.state -eq 'RUNNING' -and $attempt -and $attempt.status -eq 'RUNNING' -and -not [string]::IsNullOrWhiteSpace([string]$attempt.workerId)) {
            return [pscustomobject]@{ Detail = $detail; Attempt = $attempt }
        }
        return $false
    }
    $firstAttempt = $runningDetail.Attempt
    $firstWorkerId = [string]$firstAttempt.workerId

    $workersResponse = Invoke-Api -Method 'GET' -Url "$demoApi/api/workers?page=0&size=50" -Headers $demoSession.Headers
    Assert-ApiStatus $workersResponse 200 'List workers during crash recovery verification'
    $firstWorker = @($workersResponse.Json.content | Where-Object { [string]$_.id -eq $firstWorkerId }) | Select-Object -First 1
    Assert-True ($null -ne $firstWorker) "Claiming worker $firstWorkerId was not listed by the API"
    $firstHostname = [string]$firstWorker.hostname
    Assert-True (-not [string]::IsNullOrWhiteSpace($firstHostname)) 'Claiming worker has no hostname'

    $claimedService = $null
    $claimedContainerId = $null
    foreach ($workerService in @('worker-a', 'worker-b')) {
        $candidateId = Get-ContainerId -Project $demoProject -EnvFile $demoEnvFile -Files $demoFiles -Service $workerService
        $candidateHostname = (Invoke-External -FilePath 'docker' -Arguments @('inspect', '--format', '{{.Config.Hostname}}', $candidateId)).Text.Trim()
        if ($candidateHostname -eq $firstHostname) {
            $claimedService = $workerService
            $claimedContainerId = $candidateId
            break
        }
    }
    Assert-True ($null -ne $claimedContainerId) "Could not map worker hostname [$firstHostname] to worker-a or worker-b"
    $survivingService = if ($claimedService -eq 'worker-a') { 'worker-b' } else { 'worker-a' }
    Write-Step "Attempt 1 was claimed by $claimedService ($firstWorkerId); terminating that container while the job is active"

    $null = Invoke-External -FilePath 'docker' -Arguments @('update', '--restart=no', $claimedContainerId)
    $null = Invoke-External -FilePath 'docker' -Arguments @('kill', $claimedContainerId)
    $terminationState = Wait-Until -Seconds 15 -PollMilliseconds 100 -Description 'killed worker container to report its termination time' -Condition {
        $state = Invoke-External -FilePath 'docker' -Arguments @('inspect', '--format', '{{.State.Status}}|{{.State.FinishedAt}}', $claimedContainerId)
        $parts = $state.Text.Trim().Split('|', 2)
        if ($parts.Count -eq 2 -and $parts[0] -eq 'exited' -and $parts[1] -notmatch '^0001-01-01T00:00:00') {
            return $parts[1]
        }
        return $false
    }
    $terminationTime = Parse-DockerTimestamp $terminationState

    $reacquired = Wait-Until -Seconds 60 -PollMilliseconds 250 -Description 'surviving worker to reacquire the expired run' -Condition {
        $detail = Get-RunDetail $demoApi $demoSession.Headers $crashRun.id
        $second = @($detail.attempts | Where-Object { $_.attemptNo -eq 2 }) | Select-Object -First 1
        if ($second -and [string]$second.workerId -ne $firstWorkerId -and @('RUNNING', 'SUCCEEDED') -contains [string]$second.status) {
            return [pscustomobject]@{ Detail = $detail; Attempt = $second }
        }
        return $false
    }
    $secondAttempt = $reacquired.Attempt
    $script:reacquireSeconds = ((Parse-Instant $secondAttempt.startedAt) - $terminationTime).TotalSeconds

    $finalCrashDetail = Wait-Until -Seconds 90 -Description 'recovered crash job to complete successfully' -Condition {
        $detail = Get-RunDetail $demoApi $demoSession.Headers $crashRun.id
        if ($detail.state -eq 'SUCCEEDED' -and @($detail.attempts).Count -eq 2) { return $detail }
        return $false
    }
    $script:completionSeconds = ((Parse-Instant $finalCrashDetail.finishedAt) - $terminationTime).TotalSeconds

    $crashAttempts = @($finalCrashDetail.attempts | Sort-Object attemptNo)
    Assert-Equal 2 $crashAttempts.Count 'Crash recovery attempt count'
    Assert-Equal 'LEASE_EXPIRED' $crashAttempts[0].status 'Terminated worker attempt status'
    Assert-Equal $firstWorkerId ([string]$crashAttempts[0].workerId) 'Terminated worker attempt workerId'
    Assert-True ($null -ne $crashAttempts[0].finishedAt) 'Terminated worker attempt has no lease-expiry finish time'
    Assert-Contains ([string]$crashAttempts[0].errorMessage) 'lease expired' 'Terminated worker attempt error message'
    Assert-Equal 'SUCCEEDED' $crashAttempts[1].status 'Recovered attempt status'
    Assert-True ([string]$crashAttempts[1].workerId -ne $firstWorkerId) 'Recovered attempt reused the terminated workerId'
    Assert-True ($null -ne $crashAttempts[1].startedAt -and $null -ne $crashAttempts[1].finishedAt) 'Recovered attempt is missing timestamps'
    Assert-True ($script:reacquireSeconds -ge 0 -and $script:reacquireSeconds -le 60) "Worker reacquisition time was outside the expected bound ($([Math]::Round($script:reacquireSeconds, 2))s)"
    Assert-True ($script:completionSeconds -ge $script:reacquireSeconds -and $script:completionSeconds -le 120) "Recovered job completion time was outside the expected bound ($([Math]::Round($script:completionSeconds, 2))s)"

    $attemptSql = "SELECT count(DISTINCT claim_token) || '|' || string_agg(status, ',' ORDER BY attempt_no) FROM job_run_attempt WHERE run_id = '$($crashRun.id)'"
    $attemptSummary = Invoke-PostgresScalar -Project $demoProject -EnvFile $demoEnvFile -Files $demoFiles -Database 'taskforge' -User 'taskforge' -Sql $attemptSql
    Assert-Equal '2|LEASE_EXPIRED,SUCCEEDED' $attemptSummary 'Persisted crash recovery attempt claim tokens and statuses'
    $runSql = "SELECT state || '|' || COALESCE(claimed_by::text, '') || '|' || COALESCE(claim_token::text, '') FROM job_run WHERE id = '$($crashRun.id)'"
    $runFenceSummary = Invoke-PostgresScalar -Project $demoProject -EnvFile $demoEnvFile -Files $demoFiles -Database 'taskforge' -User 'taskforge' -Sql $runSql
    Assert-Equal 'SUCCEEDED||' $runFenceSummary 'Completed run must release its claim fence'

    Write-Step ("Distributed crash recovery verified: $claimedService terminated, $survivingService reacquired after {0:N2}s and completed after {1:N2}s" -f $script:reacquireSeconds, $script:completionSeconds)
    Write-Step 'All release verification scenarios passed'
} catch {
    $script:exitCode = 1
    Write-Host "[verify-release] FAILED: $(Protect-Text $_.Exception.Message)"
    foreach ($stack in $script:activeStacks.ToArray()) {
        Write-StackDiagnostics $stack
    }
} finally {
    foreach ($stack in $script:activeStacks.ToArray()) {
        Stop-Stack $stack
    }
    if (Test-Path -LiteralPath $tempDir) {
        Remove-Item -LiteralPath $tempDir -Recurse -Force -ErrorAction SilentlyContinue
    }
}
exit $script:exitCode
