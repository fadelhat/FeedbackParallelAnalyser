# demo.ps1 - Run from "commandTab" while Python (8000) and Java (8081) are running.
# Usage:  .\scripts\demo.ps1

$API = "http://localhost:8081"
$ML  = "http://localhost:8000"

function Section($title) {
    Write-Host ""
    Write-Host "=== $title ===" -ForegroundColor Cyan
}

# ---- 1. Health checks ------------------------------------------------------
Section "1. Health checks"
Invoke-RestMethod "$API/health"  | Format-List
Invoke-RestMethod "$ML/health"   | Format-List

# ---- 2. Happy path ----------------------------------------------------------
Section "2. Happy path (Java -> Python)"
Invoke-RestMethod -Uri "$API/analyze" -Method Post -ContentType "application/json" `
    -Headers @{"X-Request-Id"="demo-1"} `
    -Body '{"text":"this product is great and reliable"}' | Format-List

# ---- 3. Idempotent retry (same X-Request-Id) --------------------------------
Section "3. Idempotent retry of demo-1 (should be instant, same requestId)"
Invoke-RestMethod -Uri "$API/analyze" -Method Post -ContentType "application/json" `
    -Headers @{"X-Request-Id"="demo-1"} `
    -Body '{"text":"this product is great and reliable"}' | Format-List

# ---- 4. Validation error ------------------------------------------------------
Section "4. Validation error (empty text -> 400)"
try {
    Invoke-RestMethod -Uri "$API/analyze" -Method Post -ContentType "application/json" `
        -Body '{"text":""}'
} catch {
    Write-Host $_.Exception.Response.StatusCode -ForegroundColor Yellow
    $_.ErrorDetails.Message
}

# ---- 5. Metrics snapshot ------------------------------------------------------
Section "5. Metrics snapshot"
Invoke-RestMethod "$API/metrics" | Format-List

# ---- 6. Failure injection: ML slow -> timeout -> fallback --------------------
Section "6. INJECT: ML slow (2s) -> Java times out at 800ms -> fallback-local"
Invoke-RestMethod -Uri "$ML/chaos" -Method Post -Body '{"mode":"slow"}' | Out-Null
$sw = [System.Diagnostics.Stopwatch]::StartNew()
$resp = Invoke-RestMethod -Uri "$API/analyze" -Method Post -ContentType "application/json" `
    -Headers @{"X-Request-Id"="demo-timeout-1"} `
    -Body '{"text":"the app is fast but support is terrible"}'
$sw.Stop()
$resp | Format-List
Write-Host "client observed: $($sw.ElapsedMilliseconds) ms (expect ~800-1100, NOT 2000+)" -ForegroundColor Yellow

# ---- 7. Failure injection: ML returns 500 -> fallback ------------------------
Section "7. INJECT: ML returns 500 -> fallback-local"
Invoke-RestMethod -Uri "$ML/chaos" -Method Post -Body '{"mode":"error"}' | Out-Null
Invoke-RestMethod -Uri "$API/analyze" -Method Post -ContentType "application/json" `
    -Headers @{"X-Request-Id"="demo-mlerror-1"} `
    -Body '{"text":"i hate the broken ugly design"}' | Format-List

# ---- 8. Recovery: chaos off, normal again -------------------------------------
Section "8. RECOVERY: chaos off -> primary path resumes"
Invoke-RestMethod -Uri "$ML/chaos" -Method Post -Body '{"mode":"off"}' | Out-Null
Invoke-RestMethod -Uri "$API/analyze" -Method Post -ContentType "application/json" `
    -Headers @{"X-Request-Id"="demo-recovered-1"} `
    -Body '{"text":"the recovery was clean and fast"}' | Format-List

# ---- 9. Final metrics ----------------------------------------------------------
Section "9. Final metrics"
Invoke-RestMethod "$API/metrics" | Format-List

Write-Host ""
Write-Host "=== DEMO COMPLETE ===" -ForegroundColor Green
