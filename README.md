# KD80 研究系統

## 目錄
- `src/main/java` 核心（只用 JDK，已有測試）、`src/test` 測試
- `src/spring` Spring Boot 接線（已可建置，尚未實際執行）
- `db/schema.sql` MySQL 8 資料表（尚未在真的 MySQL 執行過）
- `fixtures/` 模擬資料、`build.sh` 編譯並跑測試（只要 JDK 17）

## 驗證過的 vs 沒驗證過的
- 已驗證：核心計算、貼文格式（和 JS 版逐字相同）、發文流程（本機假伺服器）、排程時間計算
- 只編譯過：JdbcSignalStore、JdbcPostLedger（沒連過真的 MySQL）
- 建置成功但沒執行過：pom.xml 打包、Spring 接線（src/spring）

## 第一次執行
1. `sh build.sh`：確認測試仍是 3225 通過
2. 建資料庫：`mysql -u root -p -e "CREATE DATABASE kd80 CHARACTER SET utf8mb4"`，再 `mysql -u root -p kd80 < db/schema.sql`
3. 設定環境變數 `DB_USER`、`DB_PASSWORD`
4. `mvn -q package` 然後 `java -jar target/kd80-0.1.0.jar`（dry-run 預設開啟，只印貼文不發）
5. 確認無誤，再設定 `THREADS_USER_ID`、`THREADS_TOKEN` 並把 `kd80.threads.dry-run` 改 false

有任何錯誤訊息直接貼給我。
