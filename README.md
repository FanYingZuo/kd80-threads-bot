# KD80 研究系統

## 目錄
- `src/main/java` 核心（只用 JDK，已有測試）、`src/test` 測試
- `src/spring` Spring Boot 接線（可建置、可啟動）
- `db/schema.sql` MySQL 8 資料表
- `fixtures/` 模擬資料、`build.sh` 編譯並跑測試（只要 JDK 17）

## 驗證過的 vs 沒驗證過的
- 已驗證：富果真實 API（報價、歷史日K）、backfill 寫入 MySQL、核心計算、貼文格式（和 JS 版逐字相同）、發文流程（本機假伺服器）、排程時間計算、重啟後歷史暖機、證交所日K解析、候選股票篩選與盤中查詢時段、富果客戶端（假伺服器）
- 已在 MySQL 8.0.46 驗證（一次性比對程式，未納入 `build.sh`）：schema、JdbcSignalStore（8 組模擬資料貼文逐字相同）、JdbcPostLedger
- 盤後流程已改讀資料庫。`daily` 指令在臨時的 MySQL 8.0 用真實日K加**假快照（用收盤日K充當盤中值）**連續跑過 2026-10-27～11-26：建訊號、結算、投票都有寫入，同一天重跑和回頭跑舊日期的保護有效（重跑只在無訊號的一天測過 MySQL，其餘由 `build.sh` 涵蓋）。還沒用真實盤中快照跑過
- Spring 在 Docker 內可啟動（dry-run），沒給研究起始日會拒絕啟動；定時觸發還沒實際跑過

## 已知問題
- 上櫃行情和盤中查詢來源還沒接
- `collect`、`scan` 還沒排進定時工作。每日工作（14:30）執行前要先 `collect` 當天日K，否則只印錯誤、不寫入；官方何時更新還沒確認
- 模擬資料的股票代號（9901 起）和真實代號重疊。模擬資料現在只剩 `com.kd80.App`（記憶體儲存）和測試在用，不要把它寫進收集行情的資料庫
- 暖機只重建日K歷史和收盤 KD，不會補跑停機的日子：那幾天不建訊號、不判斷鎖定／解鎖，前一日的訊號也可能一直停在 WAITING
- 第一次啟動時資料庫沒有鎖定狀態，早就在高檔（K ≥ 80）的股票會在第一天一起建立訊號。上述假快照回放中，第一天 23 筆，之後四天為 6、4、2、2 筆。處理方式尚未決定，**決定前不要對正式資料庫執行 `daily`**
- 每日工作中途失敗（例如資料庫斷線）後可以重跑，但寫到一半的那一檔可能已鎖定卻沒建訊號，已結算的訊號可能漏投票；重跑不會補上

## 盤中判斷規則（v2）
- 13:00（含）到 13:25（不含）之間，候選股票**各查一次**；查詢當下 K ≥ 80 且量足才建訊號，同一次查詢 K ≤ 50 解鎖
- 只有收盤時 K 才達到 80 的不算；盤中已達到、收盤掉回去的訊號保留
- 模擬成本 =（查到時的價格＋收盤價）÷ 2；超出時段或沒查到記為 `MISSING_1300`
- 候選股票：未鎖定且前一日收盤 K ≥ 70，或已鎖定且前一日收盤 K ≤ 75。其他股票當天狀態不可能改變，所以不查
- 輪流查詢只看得到查詢當下的值，之間短暫超過 80 又掉回去的情況不會被看到
- 資料表和程式裡的 `*_1300`、`MISSING_1300` 沿用舊名稱；`calc_version` 為 `v2`
- 盤中查詢用 `scan` 指令（見下面富果段落），還沒排進定時工作。模擬資料仍是 13:00 的值

## 富果行情客戶端
- `FugleClient`：盤中報價、歷史日K（未還原股價，單次區間小於一年）。依[官方文件](https://developer.fugle.tw/docs/data/intro/)撰寫
- 金鑰只從環境變數 `FUGLE_API_KEY` 讀取，**不要寫進任何檔案**
- 拿到 Key 後先執行：`mvn -q package`，再 `java -jar target/kd80-0.1.0.jar fugle-check 2330`（發出歷史、盤中各一次查詢，不寫資料庫）
- 現價用 `closePrice`（`lastPrice` 含試撮價）；日K成交量由股換成張
- 已用真實 Key 實測（2026-11-27 盤中）：`fugle-check 2330` 歷史、盤中都解析成功
- 盤中成交量單位文件沒明寫，推論為張（實測數值的量級相符，尚未和官方收盤量核對）。沒有漲跌停價，用它的日K不會標記漲跌停
- 回補歷史日K：先跑過 `collect`，再 `java -jar target/kd80-0.1.0.jar backfill`（全部上市股，依請求間隔估計約 20 分鐘）或 `backfill 2330 2317`（指定代號）。抓近一年到昨天；已存的不覆蓋，值不同記在 `data_issues`；可重跑。已實測（2026-11-27，臨時的 MySQL 8.0.46）：2330、2317 新增 480 根；重跑新增 0；和證交所重疊的 11/26 兩筆價量一致。全部上市股回補實測（Docker）：第一次完成 1027 檔後，連續 5 次連線失敗（ConnectException，原因未查明）而提早停止；剩下 60 檔指定代號重跑全部成功
- 盤中掃描：`java -jar target/kd80-0.1.0.jar scan`（交易日 13:00～13:25；提早執行會等到 13:00）。從資料庫日K挑候選股票，逐檔查富果，結果存進 `snapshots_1300`。只存行情，不建訊號、不改鎖定。重跑會略過已存的。全部約最多查得到 1400 檔
  - `scan --list` 只列候選股票，不查富果、不寫資料庫
  - 最新日K沒到前一個平日會拒絕執行；前一個平日休市時加 `--allow-gap`。個股中間缺日K不會被檢查到
  - 已實測（2026-11-27 13:00，Docker）：候選 18 / 1087 檔，18 檔全部查到並存下，約 20 秒
- 盤後流程：`java -jar target/kd80-0.1.0.jar daily [yyyy-MM-dd] [--allow-gap]`，需要環境變數 `KD80_RESEARCH_START`（研究起始日，決定第幾天，開始後不要改）。**會寫入訊號、鎖定和投票**，貼文只印不發。順序：13:00 `scan` → 收盤後 `collect` → `daily`
  - 缺當天或前一個平日的日K會拒絕（休市後加 `--allow-gap`）；資料庫已處理到較新的日期時拒絕回頭跑
- 還沒做：把 `scan`、`collect` 串進每日排程
- 依富果使用規範，行情只供自己研究；公開發文前要先確認授權

## 收集上市日K
資料來源：證交所 OpenAPI。只收上市普通股（排除 ETF、特別股、TDR），成交量換成張。

1. 照下面「第一次執行」的第 1～3 步建好資料庫，再 `mvn -q package`
2. 每個交易日收盤後執行：`java -jar target/kd80-0.1.0.jar collect`
3. 看輸出的「資料日期」是不是當天；官方還沒更新時會拿到前一個交易日（重跑不會重複寫入）

- 端點只提供最新一天，**漏跑的日子之後無法用它補回**
- 已存的日K不覆蓋；新下載的值不同時記在 `data_issues`
- 沒有漲停價、跌停價（`limit_up`、`limit_down` 為空）
- 已實測：2026-11-27 抓到 11/26 資料，寫入 MySQL 8.0.46 共 1087 檔，1 檔缺開高低收

## 用 Docker 執行
不用在主機安裝 MySQL。資料庫只開在本機 `127.0.0.1:3307`，資料保存在 Docker volume `kd80_db-data`。
1. 在這個資料夾建 `.env`（已被 git 排除，不可上傳），內容兩行：`KD80_DB_PASSWORD=自訂密碼`、`KD80_DB_ROOT_PASSWORD=另一組密碼`
2. 主機設定環境變數 `FUGLE_API_KEY`（執行時帶進容器，不寫進映像檔）
3. `docker compose up -d --wait db`（第一次會自動執行 `db/schema.sql`）
4. `docker compose run --rm --build app collect`，之後同樣用法：`app backfill [代號...]`、`app scan [--list]`、`app daily [日期]`、`app fugle-check 2330`
- 改過程式要加 `--build` 重建映像檔。停止：`docker compose stop`。**`docker compose down -v` 會刪掉資料庫**
- 不加指令的 `docker compose run app` 會啟動每日排程（讀資料庫、dry-run），一樣會寫入訊號和鎖定狀態

## 第一次執行
1. `sh build.sh`：確認測試通過 4609、失敗 0
2. 建資料庫：`mysql -u root -p -e "CREATE DATABASE kd80 CHARACTER SET utf8mb4"`，再 `mysql -u root -p kd80 < db/schema.sql`
3. 設定環境變數 `DB_USER`、`DB_PASSWORD`
4. 設定 `KD80_RESEARCH_START`，`mvn -q package` 然後 `java -jar target/kd80-0.1.0.jar`（dry-run 預設開啟，只印貼文不發）
5. 確認無誤，再設定 `THREADS_USER_ID`、`THREADS_TOKEN` 並把 `kd80.threads.dry-run` 改 false

有任何錯誤訊息直接貼給我。
