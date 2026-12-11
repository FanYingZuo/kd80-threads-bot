<#
KD80 每日流程（AWAKE-001）：交易日被喚醒後，確保 Docker 與排程容器在執行，保持清醒直到當天戰報發出，然後睡眠。

  1. 不是交易日（週末或 holidays.txt 的休市日）就直接結束
  2. Docker Desktop 沒有在執行就啟動，等到可用為止（最多 5 分鐘）
  3. docker compose --profile auto up -d scheduler（已經在跑就不動）
  4. 保持清醒（SetThreadExecutionState）。14:30 後，當天 post 狀態變成 DONE 就結束
  5. 上限 21:00：到了就結束，不管發文成功與否（避免整晚不睡）
  6. 戰報確認已發出才關閉 Docker Desktop（有 KD80 以外的容器在跑就不關；到上限仍未發出也不關，讓排程器繼續重試）
  7. 睡眠（rundll32 SetSuspendState）

參數：
  -DryRun   只檢查一次並印出狀態，不等待、不睡眠（測試用）
  -NoSleep  照常等待，但結束後不睡眠
  -CapTime  上限時間，預設 21:00

紀錄寫進 logs\awake.log。通常由工作排程器呼叫，見 register-kd80-tasks.ps1。
#>
param(
    [switch]$DryRun,
    [switch]$NoSleep,
    [string]$CapTime = '21:00',
    [string]$DockerExe = "$env:LOCALAPPDATA\Programs\DockerDesktop\Docker Desktop.exe"
)

$ErrorActionPreference = 'Stop'
$root = Split-Path -Parent $PSScriptRoot
$logFile = Join-Path $root 'logs\awake.log'
New-Item -ItemType Directory -Force -Path (Split-Path $logFile) | Out-Null

function Write-Log([string]$msg) {
    $line = '{0} {1}' -f (Get-Date -Format 'yyyy-MM-dd HH:mm:ss'), $msg
    Add-Content -Path $logFile -Value $line -Encoding UTF8
    Write-Output $line
}

# ---- 保持清醒 ----
Add-Type -Namespace Win32 -Name Power -MemberDefinition @'
[DllImport("kernel32.dll")] public static extern uint SetThreadExecutionState(uint esFlags);
'@
$ES_CONTINUOUS = [uint32]2147483648      # 0x80000000
$ES_SYSTEM_REQUIRED = [uint32]1
function Keep-Awake { [void][Win32.Power]::SetThreadExecutionState($ES_CONTINUOUS -bor $ES_SYSTEM_REQUIRED) }
function Release-Awake { [void][Win32.Power]::SetThreadExecutionState($ES_CONTINUOUS) }

# ---- 交易日 ----
function Test-TradingDay([datetime]$d) {
    if ($d.DayOfWeek -eq 'Saturday' -or $d.DayOfWeek -eq 'Sunday') { return $false }
    $closed = Get-Content (Join-Path $root 'src\spring\resources\holidays.txt') -Encoding UTF8 |
        ForEach-Object { $_.Trim() } | Where-Object { $_ -and -not $_.StartsWith('#') } |
        ForEach-Object { ($_ -split '\s+')[0] }
    return -not ($closed -contains $d.ToString('yyyy-MM-dd'))
}

# ---- Docker（用 cmd 執行，避免 PowerShell 把原生程式的 stderr 當成錯誤）----
function Test-Docker { cmd /c 'docker info >nul 2>&1'; return ($LASTEXITCODE -eq 0) }

function Ensure-Docker {
    if (Test-Docker) { return $true }
    Write-Log 'Docker 沒有在執行，啟動 Docker Desktop'
    if (-not (Test-Path $DockerExe)) { Write-Log "找不到 $DockerExe，請手動啟動 Docker Desktop"; return $false }
    Start-Process $DockerExe
    $deadline = (Get-Date).AddMinutes(5)
    while ((Get-Date) -lt $deadline) {
        Start-Sleep -Seconds 10
        if (Test-Docker) { return $true }
    }
    return $false
}

function Ensure-Scheduler {
    Push-Location $root
    try {
        cmd /c "docker compose --profile auto up -d scheduler >> `"$logFile`" 2>&1"
        if ($LASTEXITCODE -eq 0) { Write-Log '排程容器已確認在執行' }
        else { Write-Log "排程容器啟動失敗（代碼 $LASTEXITCODE），詳見 logs\awake.log" }
    } finally { Pop-Location }
}

# ---- 發文完成後關閉 Docker ----
function Stop-DockerIfOnlyKd80 {
    $names = @(cmd /c 'docker ps --format "{{.Names}}" 2>nul')
    if ($LASTEXITCODE -ne 0) { Write-Log '無法列出容器，不關閉 Docker'; return }
    $others = @($names | Where-Object { $_ -and $_ -notlike 'kd80-*' })
    if ($others.Count -gt 0) { Write-Log "還有其他容器在執行（$($others -join ', ')），不關閉 Docker"; return }
    cmd /c "docker desktop stop >> `"$logFile`" 2>&1"
    if ($LASTEXITCODE -eq 0) { Write-Log 'Docker Desktop 已關閉' }
    else { Write-Log "關閉 Docker Desktop 失敗（代碼 $LASTEXITCODE）" }
}

# ---- 今天的 post 狀態（唯讀查詢資料庫容器內的 job_runs）----
function Get-PostStatus([datetime]$day) {
    $sql = "SELECT status FROM job_runs WHERE job_name='post' AND run_date='$($day.ToString('yyyy-MM-dd'))';"
    try {
        $ErrorActionPreference = 'Continue'
        $out = $sql | docker exec -i kd80-db-1 sh -c 'mysql -uroot -p"$MYSQL_ROOT_PASSWORD" -N kd80' 2>$null
        $ErrorActionPreference = 'Stop'
        if ($LASTEXITCODE -ne 0 -or -not $out) { return 'UNKNOWN' }
        return ($out | Select-Object -Last 1).Trim()
    } catch {
        $ErrorActionPreference = 'Stop'
        return 'UNKNOWN'
    }
}

# ---- 主流程 ----
$now = Get-Date
if (-not (Test-TradingDay $now)) { Write-Log '今天不是交易日，略過'; exit 0 }

$cap = [datetime]::ParseExact(($now.ToString('yyyy-MM-dd') + ' ' + $CapTime), 'yyyy-MM-dd HH:mm', $null)
Write-Log "開始每日流程（上限 $CapTime$(if ($DryRun) { '，DryRun' })）"

# 被排程喚醒後閒置約兩分鐘就會再睡著，所以等 Docker 啟動前就要保持清醒
if (-not $DryRun) { Keep-Awake }

if (Ensure-Docker) { Ensure-Scheduler } else { Write-Log 'Docker 無法啟動，今天的排程不會執行' }

if ($DryRun) {
    Write-Log ("DryRun：今天 post 狀態 = " + (Get-PostStatus $now))
    exit 0
}

Write-Log '保持清醒中'
$posted = $false
while ($true) {
    Keep-Awake
    $t = Get-Date
    if ($t -ge $cap) { Write-Log "到達上限 $CapTime，結束"; break }
    if ($t.TimeOfDay -ge [TimeSpan]'14:30' -and (Get-PostStatus $now) -eq 'DONE') {
        Write-Log '今天的戰報已發出，結束'
        $posted = $true
        break
    }
    Start-Sleep -Seconds 60
}
# 每日紀錄（失敗不影響關閉 Docker 與睡眠）
try { & (Join-Path $PSScriptRoot 'kd80-daily-record.ps1') | ForEach-Object { Write-Log $_ } }
catch { Write-Log "每日紀錄失敗：$($_.Exception.Message)" }
if ($posted) { Stop-DockerIfOnlyKd80 }
Release-Awake

if ($NoSleep) { Write-Log '（NoSleep：不睡眠）'; exit 0 }
Write-Log '進入睡眠'
rundll32.exe powrprof.dll,SetSuspendState 0,1,0
