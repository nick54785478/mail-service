# 上游系統 API Key 取得與維護 — 測試情境文件

> **測試對象**：`MailClientConfigController` (`/api/v1/mail-clients`) · `MailClientConfigApplicationService` · `MAIL_CLIENT_CONFIG`  
> **測試環境**：`http://localhost:8080`（Swagger UI：`http://localhost:8080/swagger-ui.html`）  
> **關聯文件**：[`priority-routing-and-client-governance-design.md`](../planning/priority-routing-and-client-governance-design.md) · [`entity-design.md`](../architecture/entity-design.md)

---

## 1. 核心安全驗收原則

> **管理員驗證 Header**：所有 `/api/v1/mail-clients/**` 維護 API 均受 `AdminApiKeyInterceptor` 保護，呼叫時必須帶入 Header `X-Admin-Key: mail-admin-dev-key`（或於 Swagger UI 右上角 Authorize 輸入一次）。

在執行以下測試情境時，皆須同時滿足以下安全與一致性準則：
1. **一次性明文揭露（Show Once）**：明文 `apiKey`（格式：`mk_<43 碼 Base64URL>`）**只會在「建立 (`POST`)」或「輪換 (`POST .../rotate-api-key`)」的當次回應中回傳**。
2. **資料庫不存明文**：MySQL `MAIL_CLIENT_CONFIG.API_KEY_HASH` 僅儲存 64 碼小寫 SHA-256 Hex 雜湊值。
3. **查詢介面零洩漏**：任何 `GET` 查詢 API 僅回傳布林值 `hasApiKey`，絕不回傳明文或雜湊。
4. **快取即時失效**：任何建立、更新、停權、輪換或刪除操作完成後，Redis 快取鍵 `mail:client-policy:{appId}` 必須自動清除。

---

## 2. 測試情境總覽表

| 編號 | 測試情境 | HTTP 方法與路徑 | 預期狀態碼 | 核心驗證重點 |
| --- | --- | --- | --- | --- |
| **TC-01** | 註冊上游系統並同時配發 API Key | `POST /api/v1/mail-clients` | `201 Created` | 回傳 `mk_` 明文 Key、`hasApiKey=true`、DB 存 64 碼 SHA-256 |
| **TC-02** | 註冊上游系統不配發 Key（Gateway 模式） | `POST /api/v1/mail-clients` | `201 Created` | `apiKey=null`、`hasApiKey=false`、DB `API_KEY_HASH IS NULL` |
| **TC-03** | 查詢單一 / 全部系統確認不洩漏 Key | `GET /api/v1/mail-clients/{appId}` | `200 OK` | 回應不含 `apiKey` / `apiKeyHash`，僅顯示 `hasApiKey` |
| **TC-04** | 為未配發 Key 的系統補發 API Key | `POST /api/v1/mail-clients/{appId}/rotate-api-key` | `200 OK` | 回傳新明文 Key、`hasApiKey` 轉為 `true`、Redis 快取清除 |
| **TC-05** | 既有系統輪換 API Key（舊 Key 立即失效） | `POST /api/v1/mail-clients/{appId}/rotate-api-key` | `200 OK` | 新 Key ≠ 舊 Key、DB `API_KEY_HASH` 覆蓋更新 |
| **TC-06** | 更新系統基本資料不影響既有 Key | `PUT /api/v1/mail-clients/{appId}` | `200 OK` | 名稱/配額更新，`hasApiKey` 與 DB `API_KEY_HASH` 保持不變 |
| **TC-07** | 重複註冊同 `appId` 企圖重新取得 Key | `POST /api/v1/mail-clients` | `409 Conflict` | 拒絕建立，原系統之 `API_KEY_HASH` 不受影響 |
| **TC-08** | 對不存在的 `appId` 執行輪換 Key | `POST /api/v1/mail-clients/{appId}/rotate-api-key` | `404 Not Found` | 回傳標準 `404` 錯誤訊息 |
| **TC-09** | 請求參數驗證失敗（格式錯誤 / 缺必填） | `POST /api/v1/mail-clients` | `400 Bad Request` | 攔截非法 `appId`、無效 Email 或 `<=0` 配額 |
| **TC-10** | 緊急停權（Kill Switch）與刪除系統 | `PATCH .../status` & `DELETE .../{appId}` | `200` / `204` | 停權立即生效、刪除後 DB 與 Redis 紀錄清除 |

---

## 3. 詳細測試步驟與預期結果

### TC-01：註冊上游系統並同時配發 API Key（直連模式）
- **前置條件**：`auth-service` 尚未存在於 `MAIL_CLIENT_CONFIG`。
- **請求**：
  ```http
  POST /api/v1/mail-clients
  Content-Type: application/json

  {
    "appId": "auth-service",
    "appName": "會員認證中心",
    "ownerEmail": "auth-team@your-company.com",
    "maxPriority": "HIGH",
    "rateLimitMaxRequests": 300,
    "rateLimitWindowSeconds": 60,
    "generateApiKey": true
  }
  ```
- **預期回應（`201 Created`）**：
  ```json
  {
    "client": {
      "appId": "auth-service",
      "appName": "會員認證中心",
      "ownerEmail": "auth-team@your-company.com",
      "maxPriority": "HIGH",
      "rateLimitMaxRequests": 300,
      "rateLimitWindowSeconds": 60,
      "enabled": true,
      "hasApiKey": true,
      "createdAt": "2026-12-18T00:25:00",
      "updatedAt": "2026-12-18T00:25:00"
    },
    "apiKey": "mk_<43碼隨機字串>"
  }
  ```
- **資料庫驗證**：
  ```sql
  SELECT APP_ID, LENGTH(API_KEY_HASH) AS HASH_LEN, API_KEY_HASH, ENABLED
  FROM MAIL_CLIENT_CONFIG WHERE APP_ID = 'auth-service';
  ```
  - `HASH_LEN` 必須為 `64`（SHA-256 Hex），且 `API_KEY_HASH` 不可等於回應的明文 `apiKey`。

---

### TC-02：註冊上游系統不配發 API Key（API Gateway 模式）
- **請求**：`generateApiKey` 設為 `false`（或不傳），`appId` 為 `order-service`。
- **預期回應（`201 Created`）**：
  - `client.hasApiKey` 為 `false`、`client.maxPriority` 預設為 `NORMAL`（若未填）、`apiKey` 為 `null`。
- **資料庫驗證**：`API_KEY_HASH` 為 `NULL`。

---

### TC-03：查詢單一與全部上游系統（驗證不洩漏 Key）
- **請求**：
  - `GET /api/v1/mail-clients/auth-service`
  - `GET /api/v1/mail-clients`
- **預期回應（`200 OK`）**：
  - JSON 結構中僅有 `hasApiKey: true`，**完全不存在 `apiKey` 或 `apiKeyHash` 欄位**。

---

### TC-04：為未配發 Key 的系統補發 API Key
- **前置條件**：已完成 TC-02（`order-service` 的 `hasApiKey` 為 `false`）。
- **請求**：`POST /api/v1/mail-clients/order-service/rotate-api-key`
- **預期回應（`200 OK`）**：
  - `client.hasApiKey` 變為 `true`，`apiKey` 回傳 `mk_` 開頭新明文 Key。
- **DB / Redis 驗證**：
  - DB `API_KEY_HASH` 寫入 64 碼雜湊，`UPDATED_AT` 更新。
  - Redis `EXISTS mail:client-policy:order-service` 為 `0`（快取已清除）。

---

### TC-05：既有系統輪換 API Key（金鑰外洩緊急處理）
- **前置條件**：已完成 TC-01，記錄原本的 `apiKey_v1` 與 DB 內的 `hash_v1`。
- **請求**：`POST /api/v1/mail-clients/auth-service/rotate-api-key`
- **預期回應（`200 OK`）**：
  - 回傳新的 `apiKey_v2`（`mk_` 開頭），且 `apiKey_v2 != apiKey_v1`。
- **資料庫驗證**：DB 中的 `API_KEY_HASH` 已覆蓋為 `hash_v2`（`hash_v2 != hash_v1`），舊 Key 即刻失效。

---

### TC-06：更新系統設定不影響既有 API Key
- **請求**：
  ```http
  PUT /api/v1/mail-clients/auth-service
  Content-Type: application/json

  {
    "appName": "會員認證中心 v2",
    "ownerEmail": "auth-ops@your-company.com",
    "maxPriority": "HIGH",
    "rateLimitMaxRequests": 500,
    "rateLimitWindowSeconds": 60,
    "enabled": true
  }
  ```
- **預期回應（`200 OK`）**：
  - `appName` 與 `rateLimitMaxRequests` 更新，`hasApiKey` 維持 `true`。
- **資料庫驗證**：`API_KEY_HASH` 仍等於 `hash_v2`，未被意外覆寫或清空。

---

### TC-07：重複註冊同 `appId` 企圖重新取得 API Key
- **請求**：再次對已存在的 `auth-service` 呼叫 `POST /api/v1/mail-clients`（帶 `generateApiKey: true`）。
- **預期回應（`409 Conflict`）**：
  ```json
  {
    "code": "409",
    "message": "上游系統設定已存在: appId=auth-service"
  }
  ```
- **資料庫驗證**：原 `auth-service` 的 `API_KEY_HASH` 維持 `hash_v2` 未被竄改。

---

### TC-08：對不存在的 `appId` 執行輪換 Key
- **請求**：`POST /api/v1/mail-clients/not-exist-app/rotate-api-key`
- **預期回應（`404 Not Found`）**：
  ```json
  {
    "code": "404",
    "message": "找不到上游系統設定: appId=not-exist-app"
  }
  ```

---

### TC-09：欄位格式驗證失敗
- **測試資料**（任選其一送出 `POST /api/v1/mail-clients`）：
  - `appId`: `"auth service!"`（含空白與驚嘆號，違反 `^[a-zA-Z0-9._-]+$`）
  - `ownerEmail`: `"invalid-email"`
  - `rateLimitMaxRequests`: `0`
- **預期回應（`400 Bad Request`）**：回傳 `code: "400"` 與對應欄位錯誤原因。

---

### TC-10：緊急停權（Kill Switch）與刪除系統
1. **停權**：
   ```http
   PATCH /api/v1/mail-clients/auth-service/status
   Content-Type: application/json

   { "enabled": false }
   ```
   - **預期**：`200 OK`，`enabled: false`，Redis 快取清除。
2. **刪除**：`DELETE /api/v1/mail-clients/auth-service`
   - **預期**：`204 No Content`；再次呼叫 `GET /api/v1/mail-clients/auth-service` 回傳 `404 Not Found`。

---

## 4. 快速驗證指令（PowerShell）

啟動服務後可直接於 PowerShell 執行端到端驗證：

```powershell
# 1. 建立並取得一次性 API Key (TC-01)
$res = Invoke-RestMethod -Method Post -Uri "http://localhost:8080/api/v1/mail-clients" `
  -ContentType "application/json" `
  -Body '{"appId":"auth-service","appName":"會員認證中心","ownerEmail":"auth@company.com","maxPriority":"HIGH","rateLimitMaxRequests":300,"rateLimitWindowSeconds":60,"generateApiKey":true}'
$res | ConvertTo-Json -Depth 5

# 2. 查詢確認不回傳明文 (TC-03)
Invoke-RestMethod -Method Get -Uri "http://localhost:8080/api/v1/mail-clients/auth-service" | ConvertTo-Json

# 3. 輪換 API Key (TC-05)
$rotated = Invoke-RestMethod -Method Post -Uri "http://localhost:8080/api/v1/mail-clients/auth-service/rotate-api-key"
$rotated | ConvertTo-Json -Depth 5

# 4. 驗證新舊 Key 不同
Write-Host "Key Changed:" ($res.apiKey -ne $rotated.apiKey)

# 5. 清理測試資料 (TC-10)
Invoke-RestMethod -Method Delete -Uri "http://localhost:8080/api/v1/mail-clients/auth-service"
```
