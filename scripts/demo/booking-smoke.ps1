# Run against the local demo profile only. Use the synthetic schedule from docker/demo-schedule.sql.
param([ValidateRange(1,65535)][int]$Port = 8081)
$ErrorActionPreference = 'Stop'
$base = "http://127.0.0.1:$Port/api"
$userId = Get-Random -Minimum 1000000 -Maximum 2000000000
$login = Invoke-RestMethod -Method Post -Uri "$base/auth/dev-token?userId=$userId"
if (-not $login.token) { throw 'Start the local demo profile first.' }
$headers = @{ Authorization = "Bearer $($login.token)" }
$tomorrow = [DateTimeOffset]::UtcNow.ToOffset([TimeSpan]::FromHours(8)).AddDays(1).ToString('yyyy-MM-dd')
$query = 'deptName=%E5%86%85%E7%A7%91&doctorName=%E5%BC%A0%E4%B8%89&timePeriod=1'
$rows = Invoke-RestMethod -Uri "$base/schedule/available?${query}&date=$tomorrow" -Headers $headers
$slot = $rows.data | Where-Object { $_.slotStart -like "*09:00*" } | Select-Object -First 1
if (-not $slot.scheduleId) { throw 'Missing demo schedule. Import docker/demo-schedule.sql into the local demo database.' }
$headers['Idempotency-Key'] = [guid]::NewGuid().ToString()
$body = @{ scheduleId = $slot.scheduleId } | ConvertTo-Json -Compress
$held = Invoke-RestMethod -Method Post -Uri "$base/booking/grab" -Headers $headers -ContentType 'application/json' -Body $body
if ($held.data.status -ne 'PENDING' -or -not $held.data.appointmentNo) { throw "Grab failed: $($held.code)" }
$order = "$base/booking/appointments/$($held.data.appointmentNo)"
try {
    $confirmed = Invoke-RestMethod -Method Post -Uri "$order/confirm" -Headers $headers
    if ($confirmed.data.status -ne 'CONFIRMED') { throw "Confirm failed: $($confirmed.code)" }
} finally {
    $cancelled = Invoke-RestMethod -Method Post -Uri "$order/cancel" -Headers $headers
    if ($cancelled.data.status -ne 'CANCELLED') { throw "Cancel failed: $($cancelled.code)" }
}
Write-Output "PASS  schedule=$($slot.scheduleId)  PENDING -> CONFIRMED -> CANCELLED"
