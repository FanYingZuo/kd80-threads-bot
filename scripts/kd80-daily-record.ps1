<#
KD80 每日紀錄（RECORD-001）：把當天的時間軸、抓取資料、貼文、工作結果、資料問題與錯誤，寫進 logs\records\yyyy-MM-dd.txt。

  時間軸來源：
    - 電腦開機、關機、睡眠、喚醒：Windows 系統事件紀錄
    - 喚醒流程、Docker 開關：logs\awake.log
    - 抓資料、盤後流程、發文、警告與錯誤：logs\kd80.log、kd80-error.log 與資料庫 post_ledger

  - 一天一次：同一天重跑只會更新當天那一份檔案
  - 只保留今天、昨天、前天三份，更早的自動刪除
  - 資料庫連不上時，其餘部分照寫，並註明缺漏
  - 紀錄在盤後流程結束、Docker 關閉之前寫入，所以之後的睡眠與關機不會出現在當天紀錄中

由 kd80-awake.ps1 呼叫；也可手動執行：powershell -File scripts\kd80-daily-record.ps1 [-Day 2026-12-11]
#>
param(
    [datetime]$Day = (Get-Date),
    [int]$KeepDays = 3
)

$ErrorActionPreference = 'Stop'
$root = Split-Path -Parent $PSScriptRoot
$logsDir = Join-Path $root 'logs'
$recDir = Join-Path $logsDir 'records'
New-Item -ItemType Directory -Force -Path $recDir | Out-Null

$dayStr = $Day.ToString('yyyy-MM-dd')
$outFile = Join-Path $recDir "$dayStr.txt"
$awakePath = Join-Path $logsDir 'awake.log'

# 唯讀查詢資料庫容器；連不上回傳 $null
function Invoke-Db([string]$sql) {
    $prev = $ErrorActionPreference
    $ErrorActionPreference = 'Continue'
    try {
        $rows = $sql | docker exec -i kd80-db-1 sh -c 'mysql -uroot -p"$MYSQL_ROOT_PASSWORD" -B -N kd80' 2>$null
        if ($LASTEXITCODE -ne 0) { return $null }
        return @($rows | Where-Object { $_ })
    } catch { return $null }
    finally { $ErrorActionPreference = $prev }
}

# 時間軸項目：$time 格式為 yyyy-MM-dd HH:mm:ss，方便排序
$items = New-Object System.Collections.Generic.List[object]
function Add-Item([string]$time, [string]$cat, [string]$msg) {
    $items.Add([pscustomobject]@{ T = $time; Cat = $cat; Msg = $msg })
}

# ---- 收集：Windows 電源事件 ----
$winLabel = @{ 12 = '電腦開機'; 13 = '開始關機'; 41 = '非正常重開（當機或斷電）'; 6008 = '上次關機不正常'; 42 = '進入睡眠'; 107 = '從睡眠喚醒' }
try {
    $wins = Get-WinEvent -FilterHashtable @{ LogName = 'System'; Id = 12, 13, 41, 42, 107, 6008; StartTime = $Day.Date; EndTime = $Day.Date.AddDays(1).AddSeconds(-1) } -ErrorAction SilentlyContinue
    foreach ($e in $wins) { Add-Item $e.TimeCreated.ToString('yyyy-MM-dd HH:mm:ss') '電腦' $winLabel[[int]$e.Id] }
} catch { }

# ---- 收集：喚醒流程（awake.log 當天全部）----
if (Test-Path $awakePath) {
    foreach ($l in (Get-Content -Path $awakePath -Encoding UTF8)) {
        if ($l -match "^($dayStr \d{2}:\d{2}:\d{2}) (.+)$") { Add-Item $matches[1] '排程' $matches[2] }
    }
}

# ---- 收集：程式日誌（抓資料、盤後流程、發文、警告與錯誤）----
$keyPat = '開始盤後工作|資料日期|回查完成|沒有 13:00|盤後流程完成|發文完成|盤後工作.*完成|自動排程啟動|Started Kd80Application'
foreach ($f in @('kd80.log', 'kd80-error.log')) {
    $path = Join-Path $logsDir $f
    if (-not (Test-Path $path)) { continue }
    foreach ($l in (Get-Content -Path $path -Encoding UTF8)) {
        if ($l -match "^($dayStr \d{2}:\d{2}:\d{2})\.\d+ (.+)$") {
            $ts = $matches[1]
            $rest = $matches[2]
            $isProblem = [bool]($rest -match ' (WARN|ERROR) ')
            if (-not ($isProblem -or ($rest -match $keyPat))) { continue }
            $i = $rest.IndexOf(' - ')
            $msg = if ($i -ge 0) { $rest.Substring($i + 3) } else { $rest }
            $cat = if ($isProblem) { '錯誤' } else { '程式' }
            Add-Item $ts $cat $msg
        }
    }
}

# ---- 收集：資料庫 ----
$dbClock = Invoke-Db "SELECT TIMESTAMPDIFF(MINUTE, UTC_TIMESTAMP(), NOW());"
$posts = Invoke-Db "SELECT seq, DATE_FORMAT(posted_at,'%Y-%m-%d %H:%i:%s'), IFNULL(threads_id,'無'), TO_BASE64(body) FROM post_ledger WHERE post_date='$dayStr' ORDER BY seq;"
$jobs = Invoke-Db "SELECT job_name, status, IFNULL(failed,0), DATE_FORMAT(started_at,'%H:%i:%s') FROM job_runs WHERE run_date='$dayStr' ORDER BY id;"
$issues = Invoke-Db "SELECT d.error_type, IFNULL(s.stock_code,'-'), d.attempts, IF(d.resolved,'已解決','未解決'), REPLACE(REPLACE(IFNULL(d.detail,''),'\t',' '),'\n',' ') FROM data_issues d LEFT JOIN stocks s ON s.id=d.stock_id WHERE d.issue_date='$dayStr' ORDER BY d.id;"
$fetch = Invoke-Db "SELECT 'snapshots_1300', COUNT(*), IFNULL(DATE_FORMAT(MIN(fetched_at),'%H:%i:%s'),'-'), IFNULL(DATE_FORMAT(MAX(fetched_at),'%H:%i:%s'),'-') FROM snapshots_1300 WHERE trade_date='$dayStr' UNION ALL SELECT 'daily_bars', COUNT(*), IFNULL(DATE_FORMAT(MIN(fetched_at),'%H:%i:%s'),'-'), IFNULL(DATE_FORMAT(MAX(fetched_at),'%H:%i:%s'),'-') FROM daily_bars WHERE trade_date='$dayStr';"

$postRows = New-Object System.Collections.Generic.List[object]
if ($null -ne $posts) {
    foreach ($row in $posts) {
        $p = $row -split "`t"
        $postRows.Add($p)
        Add-Item $p[1] '貼文' ("發出第 {0} 則（Threads 編號 {1}）" -f $p[0], $p[2])
    }
}

# ---- 輸出 ----
$out = New-Object System.Collections.Generic.List[string]
function Add-Line([string]$s) { $out.Add($s) }

Add-Line "KD80 每日紀錄 $dayStr（產生於 $(Get-Date -Format 'yyyy-MM-dd HH:mm:ss')）"
if ($null -eq $jobs) { Add-Line '※ 無法連線資料庫：貼文、工作結果、資料問題與抓取時間會缺漏，其餘部分照常記錄' }
elseif ($null -ne $dbClock -and [int]($dbClock | Select-Object -First 1) -ne 480) {
    Add-Line "※ 資料庫時鐘的時區偏移為 $($dbClock | Select-Object -First 1) 分鐘（台北為 480），下列資料庫時間未經換算"
}
Add-Line ''

Add-Line '== 時間軸 =='
Add-Line '  （截止於本紀錄產生時間；之後的睡眠與關機不在此列）'
if ($items.Count -eq 0) { Add-Line '  沒有紀錄' }
foreach ($it in ($items | Sort-Object T)) {
    Add-Line ("  {0}  [{1}] {2}" -f $it.T.Substring(11), $it.Cat, $it.Msg)
}
Add-Line ''

Add-Line '== 抓取資料（資料庫 fetched_at）=='
if ($null -eq $fetch) { Add-Line '  無法連線資料庫' }
elseif ($fetch.Count -eq 0) { Add-Line '  沒有資料' }
else {
    foreach ($row in $fetch) {
        $p = $row -split "`t"
        Add-Line ("  {0,-14} 共 {1} 筆　最早 {2}　最晚 {3}" -f $p[0], $p[1], $p[2], $p[3])
    }
}
Add-Line ''

Add-Line '== 貼文（post_ledger）=='
if ($null -eq $posts) { Add-Line '  無法連線資料庫，無法取得貼文紀錄' }
elseif ($postRows.Count -eq 0) { Add-Line '  當天沒有發出任何貼文' }
else {
    foreach ($p in $postRows) {
        $body = [Text.Encoding]::UTF8.GetString([Convert]::FromBase64String($p[3]))
        Add-Line ("  第 {0} 則　發文時間 {1}　Threads 編號 {2}" -f $p[0], $p[1], $p[2])
        foreach ($l in ($body -split "`r?`n")) { Add-Line "      $l" }
        Add-Line ''
    }
}
Add-Line ''

Add-Line '== 工作執行結果（job_runs）=='
if ($null -eq $jobs) { Add-Line '  無法連線資料庫' }
elseif ($jobs.Count -eq 0) { Add-Line '  沒有紀錄' }
else {
    foreach ($row in $jobs) {
        $p = $row -split "`t"
        Add-Line ("  {0,-8} 狀態 {1,-8} 失敗數 {2}　開始 {3}" -f $p[0], $p[1], $p[2], $p[3])
    }
}
Add-Line ''

Add-Line '== 資料問題（data_issues）=='
if ($null -eq $issues) { Add-Line '  無法連線資料庫' }
elseif ($issues.Count -eq 0) { Add-Line '  沒有資料問題' }
else {
    foreach ($row in $issues) {
        $p = $row -split "`t"
        Add-Line ("  [{0}] 股票 {1}　嘗試 {2} 次　{3}　{4}" -f $p[0], $p[1], $p[2], $p[3], $p[4])
    }
}
Add-Line ''

Add-Line '== 日誌中的警告與錯誤 =='
$hits = New-Object System.Collections.Generic.List[string]
foreach ($f in @('kd80.log', 'kd80-error.log')) {
    $path = Join-Path $logsDir $f
    if (Test-Path $path) {
        Select-String -Path $path -Pattern "^$dayStr \d{2}:\d{2}:\d{2}\.\d+ (WARN|ERROR)" -Encoding UTF8 |
            ForEach-Object { $hits.Add("  [$f] " + $_.Line) }
    }
}
if (Test-Path $awakePath) {
    Select-String -Path $awakePath -Pattern "^$dayStr \d{2}:\d{2}:\d{2} .*(失敗|無法|錯誤|未完成|未執行|未發出)" -Encoding UTF8 |
        ForEach-Object { $hits.Add("  [awake.log] " + $_.Line) }
}
if ($hits.Count -eq 0) { Add-Line '  沒有' }
else { foreach ($h in $hits) { Add-Line $h } }

Set-Content -Path $outFile -Value $out -Encoding UTF8

# ---- 清理：只保留最近 $KeepDays 天 ----
$keepFrom = $Day.Date.AddDays(-($KeepDays - 1))
Get-ChildItem -Path $recDir -Filter '*.txt' | ForEach-Object {
    if ($_.BaseName -match '^\d{4}-\d{2}-\d{2}$') {
        $d = [datetime]::ParseExact($_.BaseName, 'yyyy-MM-dd', $null)
        if ($d -lt $keepFrom) { [IO.File]::Delete($_.FullName); Write-Output "已刪除過期紀錄 $($_.Name)" }
    }
}
Write-Output "每日紀錄已更新：$outFile"
