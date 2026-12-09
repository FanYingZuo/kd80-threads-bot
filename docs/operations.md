# 維運手冊（Operations）

## 1. 日常運作

```bash
docker compose --profile auto up -d --build scheduler    # 啟動 / 改過程式或 holidays.txt 後重建
docker compose --profile auto logs -f scheduler          # 即時看輸出
docker compose --profile auto stop scheduler             # 停止
```

- 排程每 30 秒檢查一次現在該做什麼：交易日 13:00–13:25 盤中掃描；14:30 起盤後工作。
- **電腦要開著、不能睡眠，Docker Desktop 要在執行**，特別是交易日 13:00–13:25。
  錯過 13:00 時，收盤後會改用 1 分K 回查（只能查當天）。
- 容器設定 `restart: unless-stopped`，Docker Desktop 啟動後會自動恢復。
- **`docker compose down -v` 會刪掉資料庫**，不要使用。

### 自動睡眠與喚醒（建議：`scripts/`）

`scripts/kd80-awake.ps1` 負責每天的流程，`scripts/register-kd80-tasks.ps1` 註冊 Windows 工作排程：

- **週一到週五 12:50**：喚醒電腦，不是交易日就結束；Docker Desktop 沒開就啟動；確認排程容器在執行。
- **保持清醒**，直到當天 `post` 發出（`job_runs` 狀態 `DONE`，14:30 之後才檢查），**上限 21:00**。
- **睡眠**。紀錄在 `logs\awake.log`。

啟用（只做一次，用一般權限的 PowerShell）：

```powershell
powershell -ExecutionPolicy Bypass -File scripts\register-kd80-tasks.ps1
```

測試（只檢查一次，不等待、不睡眠）：`powershell -ExecutionPolicy Bypass -File scripts\kd80-awake.ps1 -DryRun`

移除：`Unregister-ScheduledTask -TaskName 'KD80 Awake' -Confirm:$false`

限制：
- 喚醒需要電源設定「允許喚醒計時器」；筆電闔上螢幕時通常不會被喚醒，建議插電、只關螢幕。
- 電腦睡眠時不會執行任何工作。如果 21:00 前戰報沒有發出（例如 token 失效），今天要手動處理。
- 週末與休市日不會喚醒（依 `holidays.txt`）。

### Windows：讓電腦在交易日自動醒來

建議用「工作排程器」在交易日 12:50 喚醒電腦，執行一個確認 Docker Desktop 與 scheduler 容器都在執行、
並保持清醒到 15:30 的腳本。設定時注意：

- 工作的「條件」分頁勾選 **「喚醒電腦以執行此工作」**；「電源選項」要允許喚醒計時器。
- 「設定」分頁勾選 **「如果錯過排定的開始時間，儘快執行工作」**，但腳本本身要判斷：超過 15:30 就不需要再保持清醒。
- 筆電闔上螢幕或電源關閉時，喚醒計時器不會生效。

### 失敗推播（建議設定）

研究紀錄的價值在於「每天都有」，漏一天就永遠補不回來，所以出問題要馬上知道。在 `.env` 設定任一種管道
（可以兩種都設），然後 `docker compose --profile auto up -d scheduler`：

| 變數 | 說明 |
|---|---|
| `KD80_ALERT_WEBHOOK_URL` | Discord（頻道設定 → 整合 → Webhook）或 Slack incoming webhook 的網址 |
| `KD80_ALERT_TELEGRAM_TOKEN`、`KD80_ALERT_TELEGRAM_CHAT_ID` | Telegram bot token（@BotFather 建立）與聊天室 id |

啟動時第一行會寫「失敗推播已開啟」或「未設定」。會推播的情況：

| 情況 | 時機 |
|---|---|
| Threads token 失效 | 啟動時與每天盤中掃描後各檢查一次（14:30 發文前就會知道） |
| 盤中掃描沒有完成 | 13:00–13:25 |
| 盤後工作失敗 | 例外發生時 |
| 證交所日K到 18:00 還沒更新 | 18:00 之後的第一次重試 |
| 發文失敗 | token 失效時附上處理步驟 |
| 有漏跑的交易日 | 啟動時 |

同一件事（例如「發文 12/09」每 15 分鐘重試）只推第一次；之後成功會推一則「已恢復」。
webhook 網址與 bot token 本身就是密鑰，只放在 `.env`。

### 預覽戰報（唯讀）

```bash
docker compose --profile tools run --rm app report             # 最新一天
docker compose --profile tools run --rm app report 2026-12-09  # 指定日期（必須是最新處理到的那天）
```

只讀資料庫、不寫入、不發文，可以隨時執行。`python dashboard/build_dashboard.py` 也會把這份預覽放進儀表板。

### 登記新的假設

1. 在 `src/spring/resources/hypotheses.txt` 新增一行，登記日填**明天以後**，說明寫出預期方向（比其他好或差）。
2. 已經登記的行**不要修改、不要刪除**；想法改了就用新編號再登記一個。
3. commit 並 push（git 歷史就是事前登記的證明），再重建 scheduler：
   `docker compose --profile auto up -d --build scheduler`。
4. 格式錯誤（分類或區間代碼不存在、編號重複）時，戰報組不出來，`report` 指令會顯示原因。先用 `report` 確認。

## 2. 日誌

| 位置 | 用途 |
|---|---|
| `logs/kd80-error.log` | 只有 WARN / ERROR，含完整堆疊。**出問題先看這裡** |
| `logs/kd80.log` | 全部紀錄，包含指令的進度輸出 |
| `logs/archive/` | 過去的日誌（gzip），一般 30 天、錯誤 90 天 |
| `docker compose logs scheduler` | 主控台輸出（需要 Docker 在執行） |

每一行的格式：

```
2026-12-09 14:30:05.123 ERROR [pool-2-thread-1] com.kd80.spring.AutoJob [daily 2026-12-09] - 訊息
                        ^等級  ^執行緒          ^來源                    ^工作與日期
```

Windows PowerShell 快速查看：

```powershell
Get-Content logs\kd80-error.log -Tail 50 -Encoding UTF8
Select-String -Path logs\kd80.log -Pattern "2026-12-09" -Encoding UTF8 | Select-Object -Last 40
```

## 3. 執行紀錄（`job_runs`）

每個工作每天一列，記錄最後一次的結果。已經 `DONE` 的不會被之後的失敗覆蓋。

| `job_name` | 意義 | 狀態 |
|---|---|---|
| `scan` | 13:00 盤中掃描 | `DONE` / `FAILED` |
| `daily` | 盤後流程（收日K → 建訊號 → 結算） | `DONE` / `WAITING`（日K未更新）/ `FAILED` |
| `post` | 發文到 Threads | `DONE` / `FAILED` |

```sql
-- 最近的執行狀況
SELECT run_date, job_name, status, finished_at, note
FROM job_runs ORDER BY run_date DESC, job_name LIMIT 30;

-- 有完成盤後流程、但沒有發文成功的日子
SELECT d.run_date FROM job_runs d
LEFT JOIN job_runs p ON p.job_name = 'post' AND p.run_date = d.run_date AND p.status = 'DONE'
WHERE d.job_name = 'daily' AND d.status = 'DONE' AND p.id IS NULL;
```

連線方式：`docker compose exec db mysql -ukd80 -p kd80`。

## 4. 問題排查

### 「今天沒有發文」

依序檢查，找到第一個異常就是原因：

1. **排程有沒有在跑？** `docker compose --profile auto ps scheduler`。連不上 Docker 表示 Docker Desktop 沒開。
2. **電腦當時醒著嗎？** 看喚醒腳本的紀錄或 Windows 工作排程器的「歷程記錄」，確認 12:50 的工作有沒有觸發。
3. **`job_runs` 有沒有今天的列？**
   - 完全沒有：排程那段時間沒有在執行（回到第 1、2 步）。
   - `daily = WAITING`：證交所日K還沒更新，會每 15 分鐘自動重試。
   - `daily = FAILED`：看 `note` 與 `logs/kd80-error.log` 的堆疊。
   - `daily = DONE`、`post = FAILED`：發文失敗，常見原因是 token 失效（見下方）。修好後重啟排程，
     會從資料庫重新組出貼文補發（已發的部分不會重複），但必須在下一個交易日 14:30 之前。
4. **dry-run 有沒有開？** 啟動時的第一行會寫「dry-run（不發文）」或「正式發文」。

### 補救錯過的一天

- **當天晚上之前**：直接啟動排程，它會補做「最近一個交易日」，包含用 1 分K 回查 13:00 的值。
- **隔天下午 14:30 之前**：一樣啟動排程即可補做前一個交易日；但 13:00 的值已經無法回查，那天記為 `MISSING_1300`，
  只用收盤 K 判斷。
- **已經過了下一個交易日的盤後**：排程不會回頭補，而且資料庫處理到較新的日期後也**無法再回頭跑**。
  必須在下一個交易日的盤後工作執行之前，先手動 `docker compose run --rm app daily 漏掉的日期`。
  排程啟動時會在錯誤日誌列出漏跑的日子。

### Threads token 過期或失效

長效 token 有效期 60 天；改密碼或 Meta 基於安全理由重設登入時也會提前失效
（錯誤訊息：`The session has been invalidated...`）。此時 `post` 會失敗，錯誤日誌會出現 Threads API 的授權錯誤。
排程每天盤中會先檢查 token，設定了失敗推播的話會在發文前收到通知。
重新執行 `threads_token.ps1` 取得新 token（會更新 `.env`），再執行
`docker compose --profile auto up -d scheduler` 讓容器帶入新 token。建議在行事曆記下到期日，提前更新。

### 臨時停市（颱風假等）

在 `src/spring/resources/holidays.txt` 加一行日期，然後重建 scheduler。
沒有加的話，下一個交易日會因為「缺前一個交易日的日K」而拒絕執行。

### 當日日K被下一個交易日蓋掉

證交所 OpenAPI 只提供最新一天。漏收的日子用 `docker compose run --rm app backfill` 從富果補回。

## 5. 密鑰

- `.env`：資料庫密碼、Threads token、推播 webhook / bot token。已被 `.gitignore` 與 `.dockerignore` 排除。
- `FUGLE_API_KEY`：只放在主機環境變數。
- 詳見 [SECURITY.md](../SECURITY.md)。
