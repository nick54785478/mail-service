# ADR-003：無 Gateway 架構下採強制直連 API Key 與 SHA-256 單向雜湊驗證

- **狀態**：`Accepted`
- **日期**：`2026-12-18`
- **關聯文件**：[`priority-routing-and-client-governance-design.md`](../planning/priority-routing-and-client-governance-design.md) · [`entity-design.md`](../architecture/entity-design.md) · [`mail-client-api-key-test-scenarios.md`](../testing/mail-client-api-key-test-scenarios.md)

---

## 1. 背景與問題 (Context)

本專案目前**沒有導入全集團統一 API Gateway 的規劃**，各上游微服務將直接呼叫 `mail-service` 的 REST API（`POST /api/v1/mail`）。

在直連架構下，若僅依賴明文 Header `X-App-Id` 識別來源系統，任何上游服務都可能偽造高權限系統的識別碼（例如 `marketing-service` 冒填 `X-App-Id: auth-service`），進而繞過優先級上限裁決、搶佔 `HIGH` 通道或消耗他人的限流配額。

同時，團隊需要釐清：
1. 是否應對所有已註冊系統**一律強制配發 API Key**？
2. 每次寄信請求都需驗證加密金鑰，是否會對高併發效能造成負擔？

---

## 2. 決策 (Decision)

1. **強制直連 API Key 驗證**：
   - 凡透過 `/api/v1/mail-clients`（或 `MailClientDataInitializer`）註冊的上游系統，**一律強制配發 256-bit 隨機 API Key（格式 `mk_<43 碼 Base64URL>`）**，且 `MAIL_CLIENT_CONFIG.API_KEY_HASH` 設為 `NOT NULL`。
   - 呼叫 `POST /api/v1/mail` 且命中已註冊 `APP_ID` 時，一律強制驗證 `X-Api-Key`（缺失或錯誤回傳 `HTTP 401 Unauthorized`）。
   - 管理端維護 API（`/api/v1/mail-clients/**`）由輕量級 `AdminApiKeyInterceptor` 強制驗證 `X-Admin-Key`。
2. **採用 SHA-256 單向雜湊 + 常數時間比對（而非可逆加密或 BCrypt）**：
   - 抽象出 `SecretEncoderPort`（`N + Ver + Port`）與 `Sha256SecretEncoderAdapter`，集中管理隨機密鑰產生、SHA-256 Hex 雜湊與 `MessageDigest.isEqual(...)` 常數時間比對。
3. **分環境嚴格度**：
   - 正式環境（`application-prod.properties`）：`mail.client-policy.strict-mode=true`（未註冊之 `X-App-Id` 一律回傳 `403`）且關閉範例資料初始化。
   - 開發環境（`application.properties`）：維持 `strict-mode=false` 方便本地快速整合測試；一旦帶入已註冊之 `X-App-Id` 仍強制驗證 `X-Api-Key`。

---

## 3. 效能與安全性論證 (Performance & Security Rationale)

### 3.1 為何不影響效能？（SHA-256 單向雜湊 vs 加解密 / BCrypt）

| 操作項目 | 典型耗時（單次） | 說明 |
| --- | --- | --- |
| **SHA-256 雜湊比對（本方案）** | **~0.001 ms（1 微秒）** | 無解密動作，現代 CPU（SHA-NI）每秒可計算數十萬次，效能開銷可忽略 |
| Redis 策略快取查詢 | ~0.5 – 1 ms | 透過 Cache-Aside 避免打 MySQL |
| MySQL Outbox 寫入 | ~2 – 5 ms | 比 SHA-256 慢約 2,000 倍 |
| BCrypt / Argon2（慢雜湊） | ~50 – 100 ms | 專為低熵「人類密碼」防暴力破解設計，**不適合高併發 API Key** |
| SMTP 實際寄信 | ~50 – 500 ms | 整體鏈路最大耗時點 |

### 3.2 為何 SHA-256 對 API Key 已具備足夠安全性？
- 系統配發的 API Key 為 `SecureRandom` 產生的 **256-bit 高熵隨機值**（$2^{256}$ 種可能），不存在字典攻擊或彩虹表風險，不需要靠 BCrypt 刻意拖慢計算速度。
- 資料庫與 Redis 快取皆**僅儲存 64 碼 SHA-256 Hex 雜湊值**，即使資料庫或快取外洩亦無法反推明文金鑰。
- 比對過程使用 `MessageDigest.isEqual(...)` 常數時間比對，防範時序攻擊（Timing Attack）。

---

## 4. 影響範圍與未來演進 (Consequences & Evolution)

- **開發體驗**：本地啟動時 `MailClientDataInitializer` 會自動建立預設系統並於日誌印出一次開發用 `X-Api-Key`，方便開發者直接複製測試。
- **可替換性**：因加密細節完全封裝於 `SecretEncoderPort` 之後，未來若需升級為 **HMAC-SHA256（加入伺服器 Pepper）** 或未來全集團導入 **API Gateway** 統一認證時，僅需調整 Adapter 或策略設定，Application Layer 核心邏輯無需重寫。
