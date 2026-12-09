<#
註冊 KD80 的每日喚醒工作（AWAKE-001）：週一到週五 12:50 喚醒電腦，執行 kd80-awake.ps1。
執行一次即可（用一般權限的 PowerShell 就行）：
  powershell -ExecutionPolicy Bypass -File scripts\register-kd80-tasks.ps1
移除：
  Unregister-ScheduledTask -TaskName 'KD80 Awake' -Confirm:$false

注意：喚醒計時器需要電源設定允許。這個腳本會開啟「允許喚醒計時器」，並要求電腦在使用電池時也能執行。
#>
param([string]$Time = '12:50')

$ErrorActionPreference = 'Stop'
$root = Split-Path -Parent $PSScriptRoot
$script = Join-Path $root 'scripts\kd80-awake.ps1'
if (-not (Test-Path $script)) { throw "找不到 $script" }

$action = New-ScheduledTaskAction -Execute 'powershell.exe' `
    -Argument "-NoProfile -WindowStyle Hidden -ExecutionPolicy Bypass -File `"$script`""
$trigger = New-ScheduledTaskTrigger -Weekly -DaysOfWeek Monday, Tuesday, Wednesday, Thursday, Friday -At $Time
$settings = New-ScheduledTaskSettingsSet -WakeToRun -StartWhenAvailable `
    -AllowStartIfOnBatteries -DontStopIfGoingOnBatteries -ExecutionTimeLimit (New-TimeSpan -Hours 10)
$principal = New-ScheduledTaskPrincipal -UserId "$env:USERDOMAIN\$env:USERNAME" -LogonType Interactive -RunLevel Limited

Register-ScheduledTask -TaskName 'KD80 Awake' -Action $action -Trigger $trigger `
    -Settings $settings -Principal $principal -Force | Out-Null
Write-Output "已註冊 'KD80 Awake'：週一到週五 $Time 喚醒並執行 $script"
Write-Output '請確認電源設定的「允許喚醒計時器」為啟用（控制台 → 電源選項 → 變更計劃設定 → 進階電源設定 → 睡眠 → 允許喚醒計時器）。'
