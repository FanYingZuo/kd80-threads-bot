# 安全政策（Security Policy）

## 回報安全問題

如果你發現安全問題（例如密鑰外洩、可被利用的漏洞），請**不要**開公開的 issue。
請使用 GitHub 的 [Private vulnerability reporting](../../security/advisories/new) 私下回報，我會儘快回覆。

## 密鑰管理

本專案不在程式碼或 git 歷史中保存任何密鑰：

| 密鑰 | 存放位置 |
|---|---|
| MySQL 密碼 | `.env`（已被 `.gitignore`、`.dockerignore` 排除） |
| Threads user id / token | `.env`，由 `threads_token.ps1` 寫入；腳本不會印出 App secret 或 token |
| 富果 API Key | 只放在主機環境變數 `FUGLE_API_KEY`，執行時才傳進容器 |

`application.yml` 與 `docker-compose.yml` 只引用環境變數。設定範本見 [`.env.example`](.env.example)。

### 如果密鑰不小心外洩

1. **立即撤銷並重新產生**該密鑰（Threads：重新授權取得新 token；富果：在後台重新產生 Key；資料庫：改密碼）。
2. 從 git 歷史移除只是補救，**已經 push 過的密鑰一律視為已外洩**。

## 網路暴露

- MySQL 只綁定在 `127.0.0.1:3307`，不對外開放。
- 應用程式沒有開放任何 HTTP 連接埠；只會主動連線到證交所、富果與 Threads API。
