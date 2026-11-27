# KD80 研究系統

## 目錄
- `src/main/java` 核心（只用 JDK，已有測試）、`src/test` 測試
- `src/spring` Spring Boot 接線（可建置、可啟動）
- `db/schema.sql` MySQL 8 資料表
- `fixtures/` 模擬資料、`build.sh` 編譯並跑測試（只要 JDK 17）

## 驗證過的 vs 沒驗證過的
- 已驗證：核心計算、貼文格式（和 JS 版逐字相同）、發文流程（本機假伺服器）、排程時間計算、重啟後歷史暖機
- 已在 MySQL 8.0.46 驗證（一次性比對程式，未納入 `build.sh`）：schema、JdbcSignalStore（8 組模擬資料貼文逐字相同）、JdbcPostLedger
- Spring 接線只確認能打包和啟動（dry-run）；`DailyJob` 單獨執行過一次（記憶體儲存、dry-run），定時觸發還沒實際跑過

## 已知問題
- 行情仍是模擬 CSV，尚未接證交所／櫃買的真實資料
- 暖機只重建日K歷史和收盤 KD，不會補跑停機的日子：那幾天不建訊號、不判斷鎖定／解鎖，前一日的訊號也可能一直停在 WAITING
- 第一次啟動時資料庫沒有鎖定狀態，早就在高檔（K ≥ 80）的股票會在第一天一起建立訊號
- 每日工作中途失敗後，同一次執行內重跑當天不會有動作；請重啟程式再處理

## 第一次執行
1. `sh build.sh`：確認測試通過 3875、失敗 0
2. 建資料庫：`mysql -u root -p -e "CREATE DATABASE kd80 CHARACTER SET utf8mb4"`，再 `mysql -u root -p kd80 < db/schema.sql`
3. 設定環境變數 `DB_USER`、`DB_PASSWORD`
4. `mvn -q package` 然後 `java -jar target/kd80-0.1.0.jar`（dry-run 預設開啟，只印貼文不發）
5. 確認無誤，再設定 `THREADS_USER_ID`、`THREADS_TOKEN` 並把 `kd80.threads.dry-run` 改 false

有任何錯誤訊息直接貼給我。
