# KD80 — 台股 KD 動能訊號前瞻追蹤系統

[![CI](https://github.com/FanYingZuo/kd80-threads-bot/actions/workflows/ci.yml/badge.svg)](https://github.com/FanYingZuo/kd80-threads-bot/actions/workflows/ci.yml)
![Java 17](https://img.shields.io/badge/Java-17-blue)
![Spring Boot 3.3](https://img.shields.io/badge/Spring%20Boot-3.3-green)
![MySQL 8](https://img.shields.io/badge/MySQL-8.0-orange)
[![License: MIT](https://img.shields.io/badge/License-MIT-lightgrey.svg)](LICENSE)

> **English summary** — KD80 is a forward-testing (paper-trading) system for Taiwan-listed equities. Every trading day it
> scans the market at 13:00 for stocks whose stochastic oscillator **KD(9,3,3)** crosses **K ≥ 80** with sufficient
> liquidity, records a signal at a simulated cost, settles it against the next session's open and high, and publishes a
> daily report to Threads. Rules are fixed in code and versioned; results are tracked live rather than back-fitted.
> Not investment advice.

KD80 每個交易日自動執行一次「前瞻追蹤」（forward test）：在 13:00 用盤中價計算全部上市普通股的 KD 值，依固定規則建立訊號，
隔日以開盤價與最高價結算，並把當日戰報發到 Threads。規則寫死在程式裡、有版本號，結果每天公開累積，不做事後回測挑參數。

## 目錄

- [特色](#特色)
- [運作方式](#運作方式)
- [選股規則摘要](#選股規則摘要)
- [快速開始](#快速開始docker)
- [設定](#設定)
- [指令](#指令)
- [日誌與錯誤追蹤](#日誌與錯誤追蹤)
- [專案結構](#專案結構)
- [測試](#測試)
- [文件](#文件)
- [免責聲明](#免責聲明)

## 特色

- **前瞻追蹤，不是回測**：訊號在盤中產生、隔日才結算，沒有使用未來資料挑選參數的空間。
- **規則透明、可追溯**：每筆訊號記錄 `calc_version`（目前 `v4`）、13:00 快照、成本價與隔日 OHLC；規則改版不重算舊紀錄。
- **核心零相依**：計算核心（`src/main`）只用 JDK 17，1,279 項測試不需要資料庫或網路即可在數秒內跑完。
- **可重跑、不重複**：每日流程有防重複與防回頭跑保護；貼文有發文紀錄（ledger），重試不會重複發出。
- **自我修復的排程**：用「檢查目前狀態」而非「定時觸發」的排程，電腦睡眠或重啟後會自動補做最近一個交易日。
- **完整的錯誤紀錄**：所有輸出寫入 `logs/`，警告與錯誤另存並保留完整堆疊；每次執行的結果寫進資料表 `job_runs`，
  啟動時會主動提醒漏跑的交易日。

## 運作方式

```mermaid
flowchart LR
    subgraph 資料來源
        TWSE[證交所 OpenAPI / MI_INDEX<br/>上市日K]
        FUGLE[富果 Fugle API<br/>盤中報價、歷史日K]
    end
    subgraph KD80
        SCAN[13:00 盤中掃描<br/>scan]
        COLLECT[14:30 起 收日K<br/>collect]
        PIPE[盤後流程<br/>建訊號 / 鎖定 / 結算 / 統計]
        POST[組貼文<br/>PostComposer]
    end
    DB[(MySQL 8)]
    THREADS[Threads]

    FUGLE --> SCAN --> DB
    TWSE --> COLLECT --> DB
    DB --> PIPE --> DB
    PIPE --> POST --> THREADS
```

| 時間（台北） | 工作 | 失敗時 |
|---|---|---|
| 13:00–13:25 | 只查詢「有機會改變狀態」的候選股，存下 13:00 快照 | 每 2 分鐘重試；錯過時段改在收盤後用 1 分K 回查 |
| 14:30 起 | 收當日日K → 跑盤後流程 → 組戰報 → 發文 | 資料未更新每 15 分鐘重試；發文失敗只重試發文 |
| 開機 / 重啟後 | 補做最近一個交易日的盤後工作，並檢查更早有沒有漏跑 | 漏跑的日子寫進錯誤日誌 |

## 選股規則摘要

完整定義、假設與統計上的限制見 **[docs/methodology.md](docs/methodology.md)**。

| 項目 | 規則（v4） |
|---|---|
| 指標 | KD(9,3,3)：K = ⅔·前K + ⅓·RSV；盤中以 13:00 價代入當日 |
| 股票池 | 證交所上市普通股（排除 ETF、特別股、TDR） |
| 建立訊號 | 未鎖定，且 13:00 K ≥ 80 **或** 收盤 K ≥ 80，且前 3 日每日成交量 > 500 張 |
| 鎖定 / 解鎖 | 觸發後鎖定（量不足也鎖定但不建訊號）；盤中 K ≤ 60 才解鎖，避免同一波段重複計入 |
| 模擬成本 | (13:00 價 + 收盤價) ÷ 2；沒有盤中值時用收盤價 |
| 結算 | 隔日開盤報酬、隔日最高報酬（理論上限，非可實現報酬） |
| 勝率 | 隔日開盤報酬 **> 0.6%**（約一買一賣的手續費＋證交稅）才算獲利；2026-12-09 起結算的訊號適用 |
| 績效 | 扣成本後的平均／中位數／最大虧損、勝率 95% 信賴區間、權益曲線回撤、全市場隔夜基準與超額報酬（[方法論](docs/methodology.md#4-報酬計算)） |
| 分類統計 | 每格「獲利／交易」筆數，可以直接看出各格勝率 |
| 出場時點與對照組 | 隔日開盤／收盤、第 3、5 日收盤的淨報酬；同日 K≥80 全部股票的隔夜報酬；大盤漲跌日分組 |
| 假設追蹤 | [`hypotheses.txt`](src/spring/resources/hypotheses.txt) 預先登記條件，只用登記後的新訊號驗證 |

## 快速開始（Docker）

需求：Docker Desktop。資料庫只開在本機 `127.0.0.1:3307`。

```bash
# 1. 設定密鑰與參數（.env 已被 git 排除）
cp .env.example .env            # 填入資料庫密碼、研究起始日、Threads 帳號資訊

# 2. 富果 API Key 設在主機環境變數，不寫進任何檔案
export FUGLE_API_KEY=...        # Windows：setx FUGLE_API_KEY ...（設定後開新的終端機）

# 3. 建立資料庫（第一次會自動套用 db/schema.sql）
docker compose up -d --wait db

# 4. 先收一次日K、確認富果連線
docker compose run --rm --build app collect
docker compose run --rm app fugle-check 2330

# 5. 啟動自動排程（長駐）
docker compose --profile auto up -d --build scheduler
```

> 第一次使用建議先以 dry-run 啟動（只印貼文、不發文）：把 `application.yml` 的 `kd80.threads.dry-run` 設為 `true`，
> 或啟動時加 `--kd80.threads.dry-run=true`。

## 設定

| 環境變數 | 必要 | 說明 |
|---|---|---|
| `KD80_DB_PASSWORD` / `KD80_DB_ROOT_PASSWORD` | ✔ | MySQL 密碼（`.env`） |
| `KD80_RESEARCH_START` | ✔ | 研究起始日 `yyyy-MM-dd`，決定「DAY n」編號，**開始後不要改** |
| `FUGLE_API_KEY` | ✔ | 富果 API Key，只從主機環境變數讀取 |
| `THREADS_USER_ID` / `THREADS_TOKEN` | 發文時 | Threads 帳號與長效 token（60 天），可用 `threads_token.ps1` 取得 |
| `KD80_LOG_DIR` | | 日誌目錄，預設 `logs`（Docker 內為 `/app/logs`，掛到主機 `./logs`） |

其他設定在 [`src/spring/resources/application.yml`](src/spring/resources/application.yml)：盤後開始時間、dry-run 等。
休市日在 [`holidays.txt`](src/spring/resources/holidays.txt)，**颱風假等臨時停市要手動加入後重建**。

## 指令

```bash
docker compose run --rm app <指令>        # 或 java -jar target/kd80-0.1.0.jar <指令>
```

| 指令 | 用途 |
|---|---|
| *(不帶參數)* | 啟動自動排程 |
| `collect` | 收集最新一個交易日的上市日K |
| `backfill [代號...]` | 用富果回補近一年歷史日K（已存的不覆蓋，差異記在 `data_issues`） |
| `scan [--list] [--backfill] [--allow-gap]` | 盤中查詢候選股；`--list` 只列出，`--backfill` 收盤後用 1 分K 回查 13:00 值 |
| `daily [yyyy-MM-dd] [--allow-gap]` | 手動跑一天盤後流程（寫入資料庫，只印貼文不發） |
| `report [yyyy-MM-dd]` | **唯讀**：用資料庫狀態組出戰報並印出（預覽格式、看最新統計），不寫入、不發文 |
| `fugle-check [代號]` | 確認富果 API Key 與回應格式 |

## 日誌與錯誤追蹤

| 位置 | 內容 |
|---|---|
| `logs/kd80-error.log` | **只有警告與錯誤**，含完整堆疊，保留 90 天。出問題先看這裡 |
| `logs/kd80.log` | 全部紀錄（含原本印在主控台的進度），每天換檔，保留 30 天 |
| 資料表 `job_runs` | 每個工作每天一列：`scan` / `daily` / `post` 的狀態（`DONE` / `FAILED` / `WAITING`）與失敗原因 |
| 排程啟動時 | 檢查之前有沒有漏跑的交易日，有的話寫進錯誤日誌 |

日誌直接寫在主機的 `./logs`，**Docker 沒開也看得到**。排查步驟見 [docs/operations.md](docs/operations.md)。

```sql
-- 最近 10 天各工作的狀態
SELECT run_date, job_name, status, note FROM job_runs ORDER BY run_date DESC, job_name LIMIT 30;
```

## 專案結構

```
src/main/java/com/kd80/     計算核心（只用 JDK）
  indicator/                KD、均線、CDP、費波那契、布林通道
  signal/                   觸發／鎖定規則、盤中查詢時段
  pipeline/                 每日研究流程：建訊號、結算、投票
  market/                   證交所、富果客戶端與 collect / backfill / scan / daily 指令
  store/  publish/          資料庫存取、Threads 發文與發文紀錄
  report/                   戰報與貼文排版
  scheduler/                自動排程、台股交易日曆
src/spring/                 Spring Boot 組裝、自動排程工作、日誌設定
src/test/                   測試（自帶的輕量測試框架，不需套件）
db/schema.sql               MySQL 資料表
fixtures/                   模擬資料（虛構代號 9901 起，不是真實行情）
docs/                       方法論、架構、維運、驗證紀錄
```

架構與資料表說明見 [docs/architecture.md](docs/architecture.md)。

## 測試

```bash
sh build.sh                     # 只需要 JDK 17；編譯核心並跑全部測試
mvn -B package -DskipTests      # 建置可執行的 Spring Boot jar
```

每次 push 都會由 GitHub Actions 自動跑測試與建置。哪些部分已用真實資料驗證、哪些還沒有，誠實記錄在
[docs/verification.md](docs/verification.md)。

## 文件

| 文件 | 內容 |
|---|---|
| [docs/methodology.md](docs/methodology.md) | 規則定義、報酬計算、假設與偏誤、統計解讀方式 |
| [docs/architecture.md](docs/architecture.md) | 模組、資料流程、資料表 |
| [docs/operations.md](docs/operations.md) | 部署、排程、日誌、常見問題排查（例如「今天沒發文」） |
| [docs/verification.md](docs/verification.md) | 驗證紀錄與已知限制 |
| [SECURITY.md](SECURITY.md) | 密鑰管理與安全問題回報 |

## 免責聲明

本專案是個人研究與程式範例，**不構成任何投資建議**。戰報中的報酬為模擬值，個股報酬數字未計入手續費、證交稅與滑價
（勝率與績效區塊已扣法定交易成本，但仍未計入滑價），
「隔日最高報酬」是理論上限而非可實現報酬；樣本數仍少，過去結果不代表未來表現。投資有風險，請自行判斷。

行情資料來自證交所 OpenAPI 與富果 API，使用時請遵守各資料來源的使用條款；本 repo 不包含、也不散布任何真實行情資料。

## 授權

[MIT License](LICENSE)
