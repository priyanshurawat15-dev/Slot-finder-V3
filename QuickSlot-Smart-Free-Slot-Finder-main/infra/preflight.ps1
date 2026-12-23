[CmdletBinding()]
param(
    [string]$EnvFile,
    [string]$ComposeFile,
    [switch]$SkipDocker
)

$ErrorActionPreference = "Stop"

$ScriptDir = Split-Path -Parent $MyInvocation.MyCommand.Path
$RepoRoot = Split-Path -Parent $ScriptDir

if (-not $EnvFile) { $EnvFile = Join-Path $RepoRoot ".env" }
if (-not $ComposeFile) { $ComposeFile = Join-Path $ScriptDir "compose.yml" }

$Failures = New-Object System.Collections.Generic.List[string]

if (-not (Test-Path -LiteralPath $ComposeFile -PathType Leaf)) {
    $Failures.Add("Compose file not found: $ComposeFile")
}

$EnvValues = @{}
if (-not (Test-Path -LiteralPath $EnvFile -PathType Leaf)) {
    $Failures.Add("Environment file not found: $EnvFile. Copy .env.example to .env and configure production values.")
} else {
    foreach ($RawLine in Get-Content -LiteralPath $EnvFile) {
        $Line = $RawLine.Trim()
        if ([string]::IsNullOrWhiteSpace($Line) -or $Line.StartsWith("#")) { continue }
        $Idx = $Line.IndexOf("=")
        if ($Idx -lt 1) { continue }
        $Key = $Line.Substring(0, $Idx).Trim()
        $Val = $Line.Substring($Idx + 1).Trim().Trim("'`"")
        $EnvValues[$Key] = $Val
    }
}

$PlaceholderPasswords = @(
    "replace-me",
    "replace-with-a-strong-password",
    "replace-with-local-db-password",
    "quickslot",
    "password",
    "changeme",
    "admin"
)

if ($EnvValues.Count -gt 0) {
    $PgPass = $EnvValues["POSTGRES_PASSWORD"]
    if ([string]::IsNullOrWhiteSpace($PgPass)) {
        $Failures.Add("POSTGRES_PASSWORD is missing or empty in $EnvFile.")
    } elseif ($PlaceholderPasswords -contains $PgPass.ToLowerInvariant() -or $PgPass.Length -lt 12) {
        $Failures.Add("POSTGRES_PASSWORD must be a strong non-placeholder password (at least 12 characters).")
    }

    $SiteAddr = $EnvValues["SITE_ADDRESS"]
    if ([string]::IsNullOrWhiteSpace($SiteAddr)) {
        $Failures.Add("SITE_ADDRESS is missing or empty in $EnvFile.")
    } else {
        $LowerSite = $SiteAddr.ToLowerInvariant()
        if ($LowerSite -match "^http://") {
            $Failures.Add("SITE_ADDRESS must not use plain http:// in production (COOKIE_SECURE=true requires HTTPS).")
        }
        $CleanHost = ($LowerSite -replace "^https?://", "") -replace ":\d+$", ""
        if ($CleanHost -in @("localhost", "127.0.0.1", "::1", "quickslot.example.edu")) {
            $Failures.Add("SITE_ADDRESS '$SiteAddr' is a local or example placeholder; set an approved college DNS hostname.")
        }
    }

    if ($EnvValues.ContainsKey("SPRING_PROFILES_ACTIVE") -and $EnvValues["SPRING_PROFILES_ACTIVE"] -ne "production") {
        $Failures.Add("SPRING_PROFILES_ACTIVE in $EnvFile must be 'production' (or omitted so Compose enforces 'production').")
    }
    if ($EnvValues.ContainsKey("DEMO_SEED") -and $EnvValues["DEMO_SEED"].ToLowerInvariant() -eq "true") {
        $Failures.Add("DEMO_SEED must not be 'true' in production.")
    }
    if ($EnvValues.ContainsKey("COOKIE_SECURE") -and $EnvValues["COOKIE_SECURE"].ToLowerInvariant() -eq "false") {
        $Failures.Add("COOKIE_SECURE must not be 'false' in production.")
    }
}

if (-not $SkipDocker) {
    $DockerCmd = Get-Command docker -ErrorAction SilentlyContinue
    if (-not $DockerCmd) {
        $Failures.Add("Docker CLI is not installed or not on PATH.")
    } else {
        & docker compose version *> $null
        if ($LASTEXITCODE -ne 0) {
            $Failures.Add("Docker Compose v2 ('docker compose') is unavailable.")
        } elseif ($Failures.Count -eq 0) {
            & docker compose --env-file $EnvFile -f $ComposeFile config --quiet
            if ($LASTEXITCODE -ne 0) {
                $Failures.Add("docker compose config validation failed for $ComposeFile.")
            }
        }
    }
}

if ($Failures.Count -gt 0) {
    Write-Host "PREFLIGHT FAILED:" -ForegroundColor Red
    foreach ($Err in $Failures) {
        Write-Host " - $Err" -ForegroundColor Red
    }
    exit 1
}

Write-Host "PREFLIGHT PASSED: Environment and deployment configuration validated (no containers modified)." -ForegroundColor Green
exit 0
