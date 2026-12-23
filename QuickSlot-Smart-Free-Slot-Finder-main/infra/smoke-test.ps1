[CmdletBinding()]
param(
    [Parameter(Mandatory = $true)]
    [string]$BaseUrl,
    [int]$TimeoutSeconds = 15
)

$ErrorActionPreference = "Stop"

$TrimmedUrl = $BaseUrl.Trim().TrimEnd("/")
$Uri = $null
if (-not [Uri]::TryCreate($TrimmedUrl, [UriKind]::Absolute, [ref]$Uri) -or $Uri.Scheme -ne "https") {
    Write-Host "SMOKE TEST FAILED: BaseUrl must be a valid https:// URL." -ForegroundColor Red
    exit 1
}

$Failures = New-Object System.Collections.Generic.List[string]

# 1. Frontend availability over HTTPS
try {
    $WebResp = Invoke-WebRequest -Uri "$TrimmedUrl/" -Method Get -TimeoutSec $TimeoutSeconds -UseBasicParsing
    if ($WebResp.StatusCode -ne 200) {
        $Failures.Add("Frontend root returned HTTP $($WebResp.StatusCode) (expected 200).")
    } elseif ($WebResp.Content -notmatch "<html") {
        $Failures.Add("Frontend root did not return expected HTML document.")
    }
} catch {
    $Failures.Add("Frontend HTTPS check failed for $TrimmedUrl/.")
}

# 2. API health & database connectivity
try {
    $HealthResp = Invoke-WebRequest -Uri "$TrimmedUrl/api/health" -Method Get -TimeoutSec $TimeoutSeconds -UseBasicParsing
    if ($HealthResp.StatusCode -ne 200) {
        $Failures.Add("/api/health returned HTTP $($HealthResp.StatusCode) (expected 200).")
    } else {
        $HealthJson = $HealthResp.Content | ConvertFrom-Json
        if ($HealthJson.status -ne "ok" -or $HealthJson.database -ne "up") {
            $Failures.Add("/api/health reported unexpected state (status='$($HealthJson.status)', database='$($HealthJson.database)').")
        }
    }
} catch {
    $Failures.Add("/api/health check failed or returned non-200 status.")
}

# 3. Public API read check
try {
    $RoomsResp = Invoke-WebRequest -Uri "$TrimmedUrl/api/rooms" -Method Get -TimeoutSec $TimeoutSeconds -UseBasicParsing
    if ($RoomsResp.StatusCode -ne 200) {
        $Failures.Add("/api/rooms returned HTTP $($RoomsResp.StatusCode) (expected 200).")
    }
} catch {
    $Failures.Add("/api/rooms check failed.")
}

if ($Failures.Count -gt 0) {
    Write-Host "SMOKE TEST FAILED:" -ForegroundColor Red
    foreach ($Err in $Failures) {
        Write-Host " - $Err" -ForegroundColor Red
    }
    exit 1
}

Write-Host "SMOKE TEST PASSED: HTTPS frontend, /api/health (database=up), and /api/rooms are healthy at $TrimmedUrl." -ForegroundColor Green
exit 0
