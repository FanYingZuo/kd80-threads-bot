# 架構（Architecture）

## 設計原則

1. **核心零相依**：所有計算與規則（`src/main`）只用 JDK 17，可以不靠資料庫、網路、框架獨立測試。
   Spring Boot 只負責組裝與排程（`src/spring`）。
2. **狀態全部在資料庫**：每天的流程都從資料庫重新載入行情與狀態，程式本身沒有需要保存的記憶體狀態，
   重啟、補跑都安全。
3. **寧可拒絕，也不要算錯**：缺日K、回頭跑舊日期、資料包含未來日期等情況一律拒絕執行並說明原因，
   不會在資料不完整時產生訊號。
4. **可重跑（idempotent）**：寫入使用「已存在就略過」，貼文有 ledger，重試不會重複發出。
5. **每檔股票一個交易**：每日流程中，一檔股票的結算、投票、鎖定、建訊號一起 commit 或一起 rollback
   （`SignalStore.atomically`；JDBC 版用同一條連線），不會留下寫到一半的狀態。

## 模組

```mermaid
flowchart TB
    subgraph spring["src/spring（Spring Boot）"]
        APP[Kd80Application<br/>進入點、單次指令]
        JOB[AutoJob<br/>排程工作、job_runs 紀錄]
        CFG[Kd80Config<br/>Bean 組裝]
        LOG[logging<br/>ConsoleCapture、Logback]
    end
    subgraph core["src/main（只用 JDK）"]
        SCH[scheduler<br/>AutoRunner、TradingCalendar]
        MKT[market<br/>TwseDaily、FugleClient、指令]
        PIPE[pipeline<br/>ResearchPipeline]
        IND[indicator<br/>KD、MA、CDP、Fib、BB]
        SIG[signal<br/>TriggerRule、QuoteWindow]
        STO[store<br/>SignalStore]
        REP[report<br/>DailyRun、PostComposer]
        PUB[publish<br/>ThreadsPublisher、PostLedger]
    end
    APP --> JOB --> SCH
    JOB --> MKT
    JOB --> REP --> PIPE
    PIPE --> IND
    PIPE --> SIG
    PIPE --> STO
    JOB --> PUB
```

| 套件 | 責任 |
|---|---|
| `domain` | 不可變的資料型別：`Bar`、`Signal`、`Snapshot`、`StockInfo` |
| `indicator` | 指標計算與分類（`KdCalculator`、`IndicatorCalculator`、`Buckets`） |
| `signal` | 鎖定 / 解鎖 / 建訊號規則（純函式）、盤中查詢時段 |
| `pipeline` | 每日研究流程：暖機、建訊號、隔日結算、投票 |
| `market` | 行情來源（證交所、富果）、日K儲存，以及 `collect` / `backfill` / `scan` / `daily` 指令 |
| `store` | 訊號與事件的儲存（JDBC 與記憶體兩種實作） |
| `report` | 戰報資料整理、績效統計（`Performance`：淨報酬、信賴區間、基準、回撤）與 Threads 貼文排版（每則 500 字上限自動拆分） |
| `alert` | 失敗推播（Discord / Slack webhook、Telegram），同一件事只推一次 |
| `publish` | Threads API 客戶端、發文紀錄（避免重複發文） |
| `scheduler` | 狀態式排程與台股交易日曆 |
| `spring.logging` | 把 `System.out` / `System.err` 接進 Logback，寫入 `logs/` |

## 每日流程

```mermaid
sequenceDiagram
    participant R as AutoRunner（每 30 秒檢查）
    participant J as AutoJob
    participant F as 富果
    participant T as 證交所
    participant DB as MySQL
    participant TH as Threads

    R->>J: 13:00–13:25 scan(今天)
    J->>DB: 讀前一日 K，挑候選股
    J->>F: 逐檔查 13:00 報價
    J->>DB: snapshots_1300、job_runs(scan)
    R->>J: 14:30 起 afterClose(今天)
    J->>T: collect 當日日K（未更新 → 15 分鐘後重試）
    J->>DB: daily_bars
    J->>DB: DailyRun：建訊號 / 鎖定 / 結算前一日訊號 / 投票
    J->>DB: job_runs(daily = DONE)
    J->>TH: 發文（主文 + 串接回覆）
    J->>DB: post_ledger、job_runs(post)
```

## 資料表

定義在 [`db/schema.sql`](../db/schema.sql)。

| 資料表 | 內容 |
|---|---|
| `stocks` | 股票基本資料（代號、名稱、市場、類別） |
| `daily_bars` | 日K（開高低收、成交量（張）、漲跌停價） |
| `snapshots_1300` | 13:00 盤中快照 |
| `stock_trigger_states` | 每檔股票目前的鎖定狀態 |
| `trigger_events` | 鎖定 / 解鎖 / 建訊號等事件紀錄 |
| `signals` | 訊號：成本、13:00 值、隔日 OHLC、四種報酬、`calc_version` |
| `signal_indicators` / `signal_buckets` | 訊號當下的指標值與分類 |
| `signal_results` / `signal_votes` | 結算結果與分類投票 |
| `post_ledger` | 已發出的貼文（日期 + 序號唯一，防止重複發文） |
| `data_issues` | 行情差異、API 錯誤、缺漏資料 |
| `job_runs` | 每個工作每天的執行結果：`scan` / `daily` / `post`，狀態與失敗原因 |

## 日誌

```
任何程式碼 ──System.out/err──▶ ConsoleCapture ──▶ Logback ──┬─▶ 主控台（照原樣，docker logs 可看）
SLF4J logger ──────────────────────────────────▶ Logback ──┼─▶ logs/kd80.log        全部，30 天
                                                           └─▶ logs/kd80-error.log  WARN 以上，90 天
```

核心程式刻意不依賴日誌套件，仍然用 `System.out` / `System.err`；`ConsoleCapture` 在程式一開始把這兩個串流接到
Logback，所以每一行都會帶時間戳記寫入檔案，`System.err` 的內容會自動進入錯誤日誌。
主控台輸出由 `OriginalConsoleAppender` 寫到原始串流，因此不會重複或循環。
