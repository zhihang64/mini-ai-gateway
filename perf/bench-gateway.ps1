param(
    [string]$BaseUrl = "http://localhost:9080",
    [string]$ApiKey = "sk-gw-dev-2026",
    [int]$Concurrency = 20,
    [int]$TotalRequests = 200
)

Write-Host "=== Mini AI Gateway Benchmark ==="
Write-Host "Target: $BaseUrl/v1/chat/completions | Concurrency: $Concurrency | Total: $TotalRequests"

# 1. Put mock-primary into zero-delay mode so we measure pure gateway overhead
$zeroBody = '{"firstTokenDelayMs":0,"chunkIntervalMs":0,"forcedStatus":200,"errorRate":0.0}'
curl.exe --noproxy "*" -s -X PUT "$BaseUrl/mock/admin/profiles/primary" -H "Content-Type: application/json" -d $zeroBody | Out-Null

$payload = '{"model":"deepseek-chat","messages":[{"role":"user","content":"bench"}],"stream":false}'
$perWorker = [Math]::Ceiling($TotalRequests / $Concurrency)
$sw = [System.Diagnostics.Stopwatch]::StartNew()

$jobs = @()
for ($w = 0; $w -lt $Concurrency; $w++) {
    $jobs += Start-Job -ScriptBlock {
        param($url, $key, $body, $count)
        $latencies = New-Object System.Collections.Generic.List[double]
        $errors = 0
        for ($i = 0; $i -lt $count; $i++) {
            $t = [System.Diagnostics.Stopwatch]::StartNew()
            $code = & curl.exe --noproxy "*" -s -o NUL -w "%{http_code}" -X POST "$url/v1/chat/completions" `
                -H "Authorization: Bearer $key" -H "Content-Type: application/json" -d $body
            $t.Stop()
            if ($code -eq "200") {
                $latencies.Add($t.Elapsed.TotalMilliseconds)
            } else {
                $errors++
            }
        }
        [PSCustomObject]@{ Latencies = $latencies.ToArray(); Errors = $errors }
    } -ArgumentList $BaseUrl, $ApiKey, $payload, $perWorker
}

$results = $jobs | Wait-Job | Receive-Job
$jobs | Remove-Job
$sw.Stop()

$allLat = New-Object System.Collections.Generic.List[double]
$errTotal = 0
foreach ($r in $results) {
    foreach ($v in $r.Latencies) { $allLat.Add([double]$v) }
    $errTotal += $r.Errors
}

$sorted = $allLat | Sort-Object
$okCount = $sorted.Count
$totalDone = $okCount + $errTotal
$tps = [Math]::Round($totalDone / $sw.Elapsed.TotalSeconds, 2)
$errPct = if ($totalDone -gt 0) { [Math]::Round(($errTotal * 100.0) / $totalDone, 2) } else { 0 }

function Pct([object[]]$arr, [double]$p) {
    if ($arr.Count -eq 0) { return 0 }
    $idx = [Math]::Max(0, [Math]::Min($arr.Count - 1, [int][Math]::Ceiling($p * $arr.Count) - 1))
    return [Math]::Round($arr[$idx], 2)
}

Write-Host "Completed: $totalDone (OK=$okCount, Err=$errTotal, Error%=$errPct%) in $([Math]::Round($sw.Elapsed.TotalSeconds,2))s"
Write-Host "Throughput: $tps TPS"
Write-Host "Latency (ms): P50=$(Pct $sorted 0.50) | P95=$(Pct $sorted 0.95) | P99=$(Pct $sorted 0.99)"
