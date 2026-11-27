# KD80 研究系統

## 目錄
- `src/main/java` 核心（只用 JDK，已有測試）、`src/test` 測試
- `src/spring` Spring Boot 接線（可建置、可啟動）
- `db/schema.sql` MySQL 8 資料表
- `fixtures/` 模擬資料、`build.sh` 編譯並跑測試（只要 JDK 17）

## 驗證過的 vs 沒驗證過的
- 已驗證：核心計算、貼文格式（和 JS 版逐字相同）、發文流程（本機假伺服器）、排程時間計算、重啟後歷史暖機、證交所日K解析
- 已在 MySQL 8.0.46 驗證（一次性比對程式，未納入 `build.sh`）：schema、JdbcSignalStore（8 組模擬資料貼文逐字相同）、JdbcPostLedger
- Spring 接線只確認能打包和啟動（dry-run）；`DailyJob` 單獨執行過一次（記憶體儲存、dry-run），定時觸發還沒實際跑過

## 已知問題
- 訊號流程仍讀模擬 CSV，還沒改用收集到的真實日K；上櫃行情和 13:00 快照也還沒接
- 模擬資料的股票代號（9901 起）和真實代號重疊：**模擬程式（`java -jar` 不加參數）不要和收集行情共用同一個資料庫**
- 暖機只重建日K歷史和收盤 KD，不會補跑停機的日子：那幾天不建訊號、不判斷鎖定／解鎖，前一日的訊號也可能一直停在 WAITING
- 第一次啟動時資料庫沒有鎖定狀態，早就在高檔（K ≥ 80）的股票會在第一天一起建立訊號
- 每日工作中途失敗後，同一次執行內重跑當天不會有動作；請重啟程式再處理

## 收集上市日K
資料來源：證交所 OpenAPI。只收上市普通股（排除 ETF、特別股、TDR），成交量換成張。

1. 照下面「第一次執行」的第 1～3 步建好資料庫，再 `mvn -q package`
2. 每個交易日收盤後執行：`java -jar target/kd80-0.1.0.jar collect`
3. 看輸出的「資料日期」是不是當天；官方還沒更新時會拿到前一個交易日（重跑不會重複寫入）

- 端點只提供最新一天，**漏跑的日子之後無法用它補回**
- 已存的日K不覆蓋；新下載的值不同時記在 `data_issues`
- 沒有漲停價、跌停價（`limit_up`、`limit_down` 為空）
- 已實測：2026-11-27 抓到 11/26 資料，寫入 MySQL 8.0.46 共 1087 檔，1 檔缺開高低收

## 第一次執行
1. `sh build.sh`：確認測試通過 3889、失敗 0
2. 建資料庫：`mysql -u root -p -e "CREATE DATABASE kd80 CHARACTER SET utf8mb4"`，再 `mysql -u root -p kd80 < db/schema.sql`
3. 設定環境變數 `DB_USER`、`DB_PASSWORD`
4. `mvn -q package` 然後 `java -jar target/kd80-0.1.0.jar`（dry-run 預設開啟，只印貼文不發）
5. 確認無誤，再設定 `THREADS_USER_ID`、`THREADS_TOKEN` 並把 `kd80.threads.dry-run` 改 false

有任何錯誤訊息直接貼給我。
