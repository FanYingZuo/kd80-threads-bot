-- KD80 研究系統 MySQL 8 Schema（已在 MySQL 8.0.46 執行過）
-- 程式算出的數值用 DOUBLE：先四捨五入再顯示會造成進位兩次。官方行情價格維持 DECIMAL。
-- 原則：原始資料與計算資料分離；訊號建立後不被覆蓋；任何重跑都靠唯一鍵保證不重複。

CREATE TABLE stocks (
  id            BIGINT AUTO_INCREMENT PRIMARY KEY,
  stock_code    VARCHAR(10)  NOT NULL,
  stock_name    VARCHAR(50)  NOT NULL,
  market        VARCHAR(8)   NOT NULL COMMENT 'TWSE 上市 / TPEX 上櫃',
  stock_type    VARCHAR(20)  NOT NULL COMMENT '普通股、ETF、特別股…（SCOPE-002 用來排除）',
  listing_date  DATE NULL,
  delisting_date DATE NULL,
  status        VARCHAR(20)  NOT NULL DEFAULT 'ACTIVE',
  created_at    DATETIME     NOT NULL DEFAULT CURRENT_TIMESTAMP,
  updated_at    DATETIME     NOT NULL DEFAULT CURRENT_TIMESTAMP,
  UNIQUE KEY uq_stocks_code (stock_code)
);

-- 官方盤後日K（原始資料）。volume 單位：張。
CREATE TABLE daily_bars (
  id          BIGINT AUTO_INCREMENT PRIMARY KEY,
  stock_id    BIGINT NOT NULL,
  trade_date  DATE   NOT NULL,
  open_price  DECIMAL(12,2) NOT NULL,
  high_price  DECIMAL(12,2) NOT NULL,
  low_price   DECIMAL(12,2) NOT NULL,
  close_price DECIMAL(12,2) NOT NULL,
  volume      BIGINT NOT NULL,
  limit_up    DECIMAL(12,2) NULL,
  limit_down  DECIMAL(12,2) NULL,
  source      VARCHAR(30) NOT NULL,
  fetched_at  DATETIME NOT NULL,
  UNIQUE KEY uq_bars (stock_id, trade_date),
  FOREIGN KEY (stock_id) REFERENCES stocks(id)
);

-- 盤中查詢結果（原始資料；名稱沿用 1300）。事後補不回來，缺漏記在 data_issues。
-- calc_version v2 起，signals 的 *_1300 欄位是 13:00～13:25 查詢當下的值。
CREATE TABLE snapshots_1300 (
  id            BIGINT AUTO_INCREMENT PRIMARY KEY,
  stock_id      BIGINT NOT NULL,
  trade_date    DATE   NOT NULL,
  open_price    DECIMAL(12,2) NOT NULL,
  high_price    DECIMAL(12,2) NOT NULL,
  low_price     DECIMAL(12,2) NOT NULL,
  last_price    DECIMAL(12,2) NOT NULL,
  volume        BIGINT NOT NULL,
  market_time   TIME   NOT NULL COMMENT '行情資料實際時間（最後成交可能早於 13:00）',
  fetched_at    DATETIME NOT NULL COMMENT '系統實際查詢時間，必須在 13:00（含）～13:25（不含）',
  source        VARCHAR(30) NOT NULL,
  UNIQUE KEY uq_snap (stock_id, trade_date),
  FOREIGN KEY (stock_id) REFERENCES stocks(id)
);

-- 每支股票的鎖定狀態（永久保存，重啟不遺失）
CREATE TABLE stock_trigger_states (
  stock_id         BIGINT PRIMARY KEY,
  is_locked        TINYINT(1) NOT NULL DEFAULT 0,
  last_signal_date DATE NULL,
  last_unlock_date DATE NULL,
  updated_at       DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP,
  FOREIGN KEY (stock_id) REFERENCES stocks(id)
);

-- 觸發、鎖定、解鎖、量不足、缺漏、停牌的稽核紀錄
CREATE TABLE trigger_events (
  id          BIGINT AUTO_INCREMENT PRIMARY KEY,
  stock_id    BIGINT NOT NULL,
  event_date  DATE   NOT NULL,
  event_type  VARCHAR(30) NOT NULL COMMENT 'SIGNAL / UNLOCK / LOCK_NO_SIGNAL / MISSING_1300 / SUSPENDED',
  k_value     DECIMAL(12,6) NULL,
  note        VARCHAR(200) NULL,
  created_at  DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP,
  UNIQUE KEY uq_event (stock_id, event_date, event_type),
  FOREIGN KEY (stock_id) REFERENCES stocks(id)
);

-- 訊號主檔：觸發當下的欄位建立後不更新
CREATE TABLE signals (
  id            BIGINT AUTO_INCREMENT PRIMARY KEY,
  signal_no     VARCHAR(12)  NOT NULL COMMENT '顯示用編號 S001…',
  stock_id      BIGINT NOT NULL,
  signal_date   DATE   NOT NULL,
  k_1300        DOUBLE NOT NULL,
  d_1300        DOUBLE NOT NULL,
  rsv_1300      DOUBLE NULL,
  price_1300    DECIMAL(12,2) NOT NULL,
  close_price   DECIMAL(12,2) NOT NULL,
  simulated_cost DOUBLE NOT NULL COMMENT '(盤中查詢價 + 收盤) / 2',
  k_close       DOUBLE NOT NULL COMMENT '收盤 K，貼文顯示用',
  chg_pct       DOUBLE NOT NULL,
  vol_chg_pct   DOUBLE NOT NULL COMMENT '當日量相對前一日，盤後資料，只用於報表',
  calc_version  VARCHAR(20) NOT NULL COMMENT '計算規則版本，規則改了才能分辨舊資料',
  status        VARCHAR(12) NOT NULL DEFAULT 'WAITING' COMMENT 'WAITING / DONE / NO_TRADE',
  created_at    DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP,
  UNIQUE KEY uq_signal_no (signal_no),
  UNIQUE KEY uq_signal_event (stock_id, signal_date),
  FOREIGN KEY (stock_id) REFERENCES stocks(id)
);

-- 觸發當下的原始指標數值；分格只是看法，之後想改分法可以用這張表重算
CREATE TABLE signal_indicators (
  signal_id   BIGINT PRIMARY KEY,
  ma5 DECIMAL(14,4), ma10 DECIMAL(14,4), ma20 DECIMAL(14,4), ma60 DECIMAL(14,4),
  ma5_rise_days INT NOT NULL,
  cdp DECIMAL(14,4), ah DECIMAL(14,4), nh DECIMAL(14,4), nl DECIMAL(14,4), al DECIMAL(14,4),
  high_60 DECIMAL(12,2), low_60 DECIMAL(12,2), retrace DECIMAL(10,6) NULL,
  bb_mid DECIMAL(14,4), bb_upper DECIMAL(14,4), bb_lower DECIMAL(14,4), percent_b DECIMAL(10,6),
  FOREIGN KEY (signal_id) REFERENCES signals(id)
);

-- 觸發當下每個分類落在哪一格
CREATE TABLE signal_buckets (
  signal_id      BIGINT NOT NULL,
  indicator_code VARCHAR(20) NOT NULL,
  bucket_code    VARCHAR(20) NOT NULL,
  PRIMARY KEY (signal_id, indicator_code),
  FOREIGN KEY (signal_id) REFERENCES signals(id)
);

-- 隔日結果
CREATE TABLE signal_results (
  signal_id    BIGINT PRIMARY KEY,
  next_date    DATE NOT NULL,
  open_price   DECIMAL(12,2) NULL,
  high_price   DECIMAL(12,2) NULL,
  low_price    DECIMAL(12,2) NULL,
  close_price  DECIMAL(12,2) NULL,
  return_open  DOUBLE NULL,
  return_high  DOUBLE NULL,
  return_low   DOUBLE NULL,
  return_close DOUBLE NULL,
  limit_flag   VARCHAR(12) NOT NULL DEFAULT '',
  vote_eligible TINYINT(1) NOT NULL DEFAULT 0,
  completed_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP,
  FOREIGN KEY (signal_id) REFERENCES signals(id)
);

-- 投票：（訊號, 分類）唯一。重跑、重抓行情、重產統計都只會撞到這把鍵，票數不會增加。
-- 寫入用 INSERT IGNORE 或 ON DUPLICATE KEY UPDATE signal_id = signal_id。
CREATE TABLE signal_votes (
  id             BIGINT AUTO_INCREMENT PRIMARY KEY,
  signal_id      BIGINT NOT NULL,
  indicator_code VARCHAR(20) NOT NULL,
  bucket_code    VARCHAR(20) NOT NULL,
  voted_at       DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP,
  UNIQUE KEY uq_vote (signal_id, indicator_code),
  FOREIGN KEY (signal_id) REFERENCES signals(id)
);

-- 累積票數（由投票表即時加總，不另存，避免兩邊不一致）
CREATE VIEW v_vote_tally AS
SELECT indicator_code, bucket_code, COUNT(*) AS votes
FROM signal_votes
GROUP BY indicator_code, bucket_code;

-- Threads 貼文紀錄：（日期, 第幾則）唯一，保證同一則不會發兩次
CREATE TABLE post_ledger (
  id          BIGINT AUTO_INCREMENT PRIMARY KEY,
  post_date   DATE NOT NULL,
  seq         INT  NOT NULL COMMENT '0 = 主文，1.. = 留言',
  body        TEXT NOT NULL,
  threads_id  VARCHAR(64) NULL,
  posted_at   DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP,
  UNIQUE KEY uq_post (post_date, seq)
);

-- 資料問題與重試紀錄（API 錯誤、缺漏、行情修正）
CREATE TABLE data_issues (
  id          BIGINT AUTO_INCREMENT PRIMARY KEY,
  issue_date  DATE NOT NULL,
  stock_id    BIGINT NULL,
  error_type  VARCHAR(30) NOT NULL COMMENT 'API_TIMEOUT / API_ERROR / RATE_LIMIT / DATA_NOT_FOUND / INVALID_DATA / INCOMPLETE_DATA / CALCULATION_ERROR / SYSTEM_ERROR / MISSING_1300',
  detail      VARCHAR(500) NULL,
  attempts    INT NOT NULL DEFAULT 1,
  resolved    TINYINT(1) NOT NULL DEFAULT 0,
  created_at  DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP
);

-- 每日工作執行紀錄
CREATE TABLE job_runs (
  id          BIGINT AUTO_INCREMENT PRIMARY KEY,
  job_name    VARCHAR(30) NOT NULL,
  run_date    DATE NOT NULL,
  started_at  DATETIME NOT NULL,
  finished_at DATETIME NULL,
  status      VARCHAR(12) NOT NULL,
  scanned     INT NULL,
  failed      INT NULL,
  note        VARCHAR(500) NULL,
  UNIQUE KEY uq_job (job_name, run_date)
);
