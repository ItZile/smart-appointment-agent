# =============================================================================
#  demo 演示请求脚本（必须在 UTF-8 with BOM 下保存，否则 Windows PowerShell 5.1 会按 GBK 解析中文）
#  用法：powershell -ExecutionPolicy Bypass -File scripts\demo\demo-requests.ps1
#  前提：应用已用 demo profile 启动在 8081，MySQL/Redis 已就绪
# =============================================================================
$ErrorActionPreference = "Stop"
[Console]::OutputEncoding = [System.Text.Encoding]::UTF8

$base = "http://127.0.0.1:8081"
function Enc($s) { [uri]::EscapeDataString($s) }
function PostJson($url, $obj, $headers) {
    $body = [System.Text.Encoding]::UTF8.GetBytes(($obj | ConvertTo-Json -Compress))
    if ($headers) {
        return Invoke-RestMethod -Uri $url -Method Post -ContentType "application/json; charset=utf-8" -Body $body -Headers $headers
    }
    return Invoke-RestMethod -Uri $url -Method Post -ContentType "application/json; charset=utf-8" -Body $body
}

Write-Host "==================== 场景二：Agent Tool ====================" -ForegroundColor Cyan
Write-Host "-- 预热 scheduleId=2（张三 / 内科，100 号）"
Invoke-RestMethod -Uri "$base/api/booking/admin/preheat/2" -Method Post | Out-Null
Write-Host "   已预热"

$q = "dept=$(Enc '内科')&doctor=$(Enc '张三')&time=$(Enc '明天上午')"

Write-Host "`n-- A) 带身份调用 Tool（等价于模型完成 tool_call 后宿主执行的那一步）"
$r = Invoke-RestMethod -Uri "$base/api/demo/agent/appointment?$q" -Method Post `
        -Headers @{ "X-User-Id" = "2001"; "X-User-Role" = "USER" }
Write-Host ("   参数: 科室={0} 医生={1} 时间={2}" -f $r.input.deptName, $r.input.doctorName, $r.input.time)
Write-Host ("   Tool 回复: {0}" -f $r.toolReply) -ForegroundColor Green

Write-Host "`n-- B) 不传身份（AOP 应拦截）"
$r = Invoke-RestMethod -Uri "$base/api/demo/agent/appointment?$q" -Method Post
Write-Host ("   Tool 回复: {0}" -f $r.toolReply) -ForegroundColor Yellow

Write-Host "`n-- C) 普通用户调管理员工具（AOP 角色校验应拒绝）"
$r = Invoke-RestMethod -Uri "$base/api/demo/agent/admin-cancel?appointmentNo=TEST123" -Method Post `
        -Headers @{ "X-User-Id" = "2001"; "X-User-Role" = "USER" }
Write-Host ("   调用者角色={0} → {1}" -f $r.callerRole, $r.toolReply) -ForegroundColor Yellow

Write-Host "`n-- D) 管理员调同一工具（应放行）"
$r = Invoke-RestMethod -Uri "$base/api/demo/agent/admin-cancel?appointmentNo=TEST123" -Method Post `
        -Headers @{ "X-User-Id" = "9001"; "X-User-Role" = "ADMIN" }
Write-Host ("   调用者角色={0} → {1}" -f $r.callerRole, $r.toolReply) -ForegroundColor Green

Write-Host "`n==================== 场景三：RAG 检索与缓存 ====================" -ForegroundColor Cyan
Write-Host "-- 灌库两篇文档"
$d1 = @{ docCode = "KB001"; title = "门诊挂号须知"; docType = "就诊须知"
         content = "门诊挂号时间为每日上午8:00至下午17:00。自助机取号后请到对应诊区候诊。挂号当天有效，过期作废。" }
$d2 = @{ docCode = "KB002"; title = "医保报销说明"; docType = "医保政策"
         content = "职工医保门诊报销比例为70%，居民医保为50%。报销需携带社保卡与身份证到收费窗口办理。" }
Write-Host ("   KB001 切片数={0}" -f (PostJson "$base/api/demo/rag/ingest" $d1).chunks)
Write-Host ("   KB002 切片数={0}" -f (PostJson "$base/api/demo/rag/ingest" $d2).chunks)

Write-Host "`n-- 同一 query 连查 3 次：第 1 次走向量库(L3)，第 2/3 次命中 L1" -ForegroundColor Cyan
$q1 = Enc "挂号时间是几点"
for ($i = 1; $i -le 3; $i++) {
    $r = Invoke-RestMethod -Uri "$base/api/demo/rag?q=$q1"
    Write-Host ("   第{0}次 → 命中切片={1} 来源=[{2}]  l1Hit={3} l2Hit={4} l3Miss={5}" -f `
        $i, $r.chunkCount, ($r.docCodes -join ","), $r.cache.l1Hit, $r.cache.l2Hit, $r.cache.l3Miss)
}

Write-Host "`n-- 换一个 query（医保），验证语义排序确实变了" -ForegroundColor Cyan
$r = Invoke-RestMethod -Uri "$base/api/demo/rag?q=$(Enc '医保能报销多少')"
Write-Host ("   命中切片={0} 来源=[{1}]" -f $r.chunkCount, ($r.docCodes -join ","))

Write-Host "`n-- 检索到的上下文片段"
$preview = $r.context
if ($preview.Length -gt 120) { $preview = $preview.Substring(0, 120) + "..." }
Write-Host "   $preview" -ForegroundColor DarkGray

Write-Host "`n==================== 会话记忆滑动窗口 ====================" -ForegroundColor Cyan
$cid = "demo-conv-1"
Invoke-RestMethod -Uri "$base/api/demo/memory?cid=$cid" -Method Delete | Out-Null
for ($i = 1; $i -le 6; $i++) {
    $r = Invoke-RestMethod -Uri "$base/api/demo/memory?cid=$cid&user=$(Enc "第$i个问题")&assistant=$(Enc "第$i个回答")" -Method Post
    Write-Host ("   写入第{0}轮后 → 窗口 {1} 条" -f $i, $r.size)
}
$m = Invoke-RestMethod -Uri "$base/api/demo/memory?cid=$cid"
Write-Host ("`n-- 最终窗口：{0} 条（上限 {1} 条 = 5 轮），内容如下：" -f $m.count, $m.maxMessages) -ForegroundColor Green
$m.messages | ForEach-Object { Write-Host ("     {0,-9} : {1}" -f $_.role, $_.text) }

Write-Host "`n完成。" -ForegroundColor Cyan
