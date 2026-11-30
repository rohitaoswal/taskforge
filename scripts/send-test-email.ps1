#requires -version 5.1
<#
Sends one test email through TaskForge's real EMAIL handler.

SMTP settings are read from the same environment variables the worker uses:
  TASKFORGE_SMTP_HOST, TASKFORGE_SMTP_PORT, TASKFORGE_SMTP_TLS_MODE,
  TASKFORGE_SMTP_USERNAME, TASKFORGE_SMTP_PASSWORD, TASKFORGE_MAIL_FROM,
  TASKFORGE_SMTP_CONNECTION_TIMEOUT_MS, TASKFORGE_SMTP_READ_TIMEOUT_MS,
  TASKFORGE_SMTP_WRITE_TIMEOUT_MS, TASKFORGE_MAIL_MAX_RECIPIENTS,
  TASKFORGE_MAIL_MAX_BODY_BYTES.

This script is manual-only: it is not run by CI and is not part of the Gradle
test suite. It never prints the SMTP username or password.

Example (Gmail STARTTLS):
  $env:TASKFORGE_SMTP_HOST = 'smtp.gmail.com'
  $env:TASKFORGE_SMTP_PORT = '587'
  $env:TASKFORGE_SMTP_TLS_MODE = 'STARTTLS'
  $env:TASKFORGE_SMTP_USERNAME = 'you@gmail.com'
  $env:TASKFORGE_SMTP_PASSWORD = 'your-16-character-app-password'
  $env:TASKFORGE_MAIL_FROM = 'you@gmail.com'
  .\scripts\send-test-email.ps1 -Recipient 'you@gmail.com'
#>

param(
    [Parameter(Mandatory = $true)]
    [string]$Recipient
)

$ErrorActionPreference = 'Stop'
if ([string]::IsNullOrWhiteSpace($Recipient)) {
    Write-Host 'FAILED: -Recipient is required.'
    exit 1
}

$repoRoot = (Resolve-Path (Join-Path $PSScriptRoot '..')).Path
Push-Location $repoRoot
try {
    $output = & .\gradlew.bat :taskforge-worker:sendTestEmail "-PemailTo=$Recipient" --console=plain --no-daemon 2>&1
} finally {
    Pop-Location
}

$lines = @($output | ForEach-Object { "$_" })
$interesting = @($lines | Where-Object { $_ -match '^(Configuration|SUCCESS|FAILED):' })
if ($interesting.Count -gt 0) {
    $interesting | ForEach-Object { Write-Host $_ }
} else {
    Write-Host 'FAILED: the email smoke task did not report a result.'
    $lines | Select-Object -Last 15 | ForEach-Object { Write-Host $_ }
}

$succeeded = @($lines | Where-Object { $_ -match '^SUCCESS:' }).Count -gt 0
if ($succeeded) {
    exit 0
}
exit 1
