# 優先級寄信控制與上游系統治理 — 測試情境文件

> **測試對象**：`SendMailController` (`/api/v1/mail`) · `MailApplicationService` · `CachedMailClientPolicyResolverAdapter` · `EventTopicResolverAdapter` · `OutboxRelayJob` · `MailSendRequestedEventHandler`  
> **測試環境**：`http://localhost:8080` · Swagger UI `http://localhost:8080/swagger-ui.html` · Kafka UI `http://localhost:8028` · Mailpit `http://localhost:8025`  
> **關聯文件**：[`priority-routing-and-client-governance-design.md`](../planning/priority-routing-and-client-governance-design.md) · [`mail-client-api-key-test-scenarios.md`](./mail-client-api-key-test-scenarios.md)

---

## 1. 測試前置條件

1. 於 `D:\桌面\中間件\mail-service` 啟動全部依賴容器：
   ```powershell
   docker compose up -d
   ```
2. 啟動 `mail-service`（預設 `mail.client-policy.strict-mode=false`）。
3. 系統啟動時 `MailClientDataInitializer`（`mail.admin.init-sample-clients=true`）會自動冪等建立以下三個預設上游系統（依 [ADR-003](../adr/adr-003-mandatory-api-key-with-sha256-direct-auth.md)，三者皆強制配發直連 API Key）：
   - `auth-service`：`maxPriority = HIGH`、`rateLimitMaxRequests = 300`
   - `order-service`：`maxPriority = NORMAL`、`rateLimitMaxRequests = 150`
   - `marketing-service`：`maxPriority = BULK`、`rateLimitMaxRequests = 50`（測試 TC-07 時可改為 `2`）

### 1.1 金鑰分工與如何取得明文 `X-Api-Key`

| Header | 適用 API | 來源與用途 |
| --- | --- | --- |
| **`X-Admin-Key`** | `/api/v1/mail-clients/**`（管理維護） | 設定於 `application.properties` 的 `mail.admin.api-key`（開發預設 `mail-admin-dev-key`），**與寄信 API 無關** |
| **`X-Api-Key`** | `POST /api/v1/mail`（上游寄信） | 各上游系統專屬直連金鑰（`mk_...`），搭配 `X-App-Id` 使用；**DB 僅存 SHA-256 單向雜湊，無法反推明文** |

**取得可用明文 `X-Api-Key` 的 3 種方式：**
1. **對既有系統重發（最快）**：在 Swagger UI 右上角點 **Authorize** 輸入 `mail-admin-dev-key`，呼叫 `POST /api/v1/mail-clients/{appId}/rotate-api-key`，回應 JSON 的 `apiKey` 即為全新明文（舊 Key 立即失效並自動清除 Redis 快取）。
2. **註冊新系統時取得**：帶 `X-Admin-Key` 呼叫 `POST /api/v1/mail-clients`，回應 JSON 會一次性回傳 `apiKey`。
3. **全新資料庫首次啟動時**：若 `MAIL_CLIENT_CONFIG` 尚無預設資料，`MailClientDataInitializer` 會於啟動 Console Log 印出一次 `一次性開發用 X-Api-Key=mk_...`。

---

## 2. 測試情境總覽表

| 編號 | 測試情境 | 關鍵條件 | 預期 HTTP 狀態碼 | 核心驗證重點 |
| --- | --- | --- | --- | --- |
| **TC-01** | `HIGH` 權限 + 正確 `X-Api-Key` 發信 | `auth-service` 請求 `HIGH` | `200 OK` | Outbox `PRIORITY=1`、進入 `topic.send-mail.high`、Mailpit 收到信 |
| **TC-02** | 超權請求自動降級（防濫用） | `marketing-service` 請求 `HIGH` | `200 OK` | 自動降級為 `BULK`（`PRIORITY=3`）、進入 `topic.send-mail.bulk`、印出 `WARN` 日誌 |
| **TC-03** | 未傳 `priority` 套用預設值 | `order-service` 不帶 `priority` | `200 OK` | 預設 `NORMAL`（`PRIORITY=2`）、進入 `topic.send-mail.normal` |
| **TC-04** | 直連 API Key 缺失或錯誤 | `auth-service` 缺/錯 `X-Api-Key` | `401 Unauthorized` | 拒絕請求、不寫入 Outbox、不消耗限流配額 |
| **TC-05** | Kill Switch 緊急停權即時生效 | `PATCH .../status` 設 `enabled=false` | `403 Forbidden` | Redis 快取立即失效，下一次發信立刻被拒 |
| **TC-06** | 未註冊 `APP_ID`（寬鬆 vs 嚴格模式） | `unknown-app` 請求 `HIGH` | 寬鬆 `200` / 嚴格 `403` | 寬鬆模式降級為 `NORMAL`；嚴格模式回 `403 Forbidden` |
| **TC-07** | 上游系統專屬限流配額覆寫 | `marketing-service` 連發 3 筆 | 第 3 筆 `429` | 覆蓋全域預設 100，第 3 筆回 `429` + `Retry-After` Header |
| **TC-08** | Outbox 優先級插隊（防隊頭阻塞） | 同時寫入 `BULK` 與 `HIGH` | `200 OK` | 排程查詢依 `PRIORITY ASC, OCCURRED_AT ASC`，`HIGH` 優先轉發 |
| **TC-09** | Redis 策略快取與防穿透哨兵 | 查已存在與不存在 `APP_ID` | — | Redis 存在 `mail:client-policy:{appId}` JSON 與 `__NOT_FOUND__` (30s) |
| **TC-10** | 三通道各自 DLT 死信告警 | 模擬消費失敗耗盡 5 次重試 | — | 訊息進入 `<原 Topic>.DLT` 並由 `MailDltEventHandler` 寄出告警信 |

---

## 3. 詳細測試步驟與驗收標準

### TC-01：授權系統帶正確 `X-Api-Key` 發送 `HIGH` 優先信
- **請求**：
  ```http
  POST /api/v1/mail
  Content-Type: application/json
  X-App-Id: auth-service
  X-Api-Key: <TC 建立時回傳的 mk_... 明文>

  {
    "email": "vip@example.com",
    "subject": "登入驗證碼",
    "content": "<p>您的驗證碼為 <b>884129</b></p>",
    "targetId": "OTP-001",
    "priority": "HIGH"
  }
  ```
- **驗收點**：
  - HTTP 回傳 `200 OK`。
  - 5 秒內查詢 `OUTBOX_MESSAGE_HISTORY`：`TOPIC = 'topic.send-mail.high'`、`PRIORITY = 1`、`SEND_QUEUE_STATUS = 'SENT'`。
  - Kafka UI（`http://localhost:8028`）中 `topic.send-mail.high` 出現該筆事件 JSON（含 `"priority": "HIGH"`）。
  - Mailpit（`http://localhost:8025`）收到套用 `base_layout.html` 外框的驗證碼信件。

---

### TC-02：超權請求自動降級（防公地悲劇）
- **請求**：以 `X-App-Id: marketing-service`（核准上限 `BULK`）送出 `"priority": "HIGH"`。
- **驗收點**：
  - HTTP 回傳 `200 OK`（不中斷合法寄信）。
  - 應用程式日誌印出：`[PriorityControl] 上游系統請求優先級超過核准上限，已自動降級。appId=marketing-service, requested=HIGH, effective=BULK`。
  - `OUTBOX_MESSAGE_HISTORY`：`TOPIC = 'topic.send-mail.bulk'`、`PRIORITY = 3`。

---

### TC-03：未指定 `priority` 時套用預設 `NORMAL`
- **請求**：以 `X-App-Id: order-service` 呼叫 `POST /api/v1/mail`，Body 不傳 `priority` 欄位。
- **驗收點**：
  - `OUTBOX_MESSAGE_HISTORY`：`TOPIC = 'topic.send-mail.normal'`、`PRIORITY = 2`。

---

### TC-04：直連 API Key 驗證失敗（401）
- **請求**：以 `X-App-Id: auth-service` 呼叫 `POST /api/v1/mail`，分別測試：
  1. 不帶 `X-Api-Key` Header
  2. 帶入錯誤的 `X-Api-Key: mk_wrong_key`
- **驗收點**：
  - 皆回傳 `401 Unauthorized`（`code: "401"`）。
  - 資料庫 `OUTBOX_MESSAGE` 與 `OUTBOX_MESSAGE_HISTORY` 皆無新增紀錄。

---

### TC-05：Kill Switch 緊急停權即時生效（403）
1. 呼叫 `PATCH /api/v1/mail-clients/order-service/status`，Body：`{"enabled": false}`。
2. 立即（不需等待 60 秒）以 `X-App-Id: order-service` 呼叫 `POST /api/v1/mail`。
- **驗收點**：
  - 立即回傳 `403 Forbidden`（`code: "403"`，訊息含「上游系統已停權」）。
3. 恢復啟用：`PATCH /api/v1/mail-clients/order-service/status`，Body：`{"enabled": true}`，再次寄信立即恢復 `200 OK`。

---

### TC-06：未註冊 `X-App-Id` 寬鬆模式與嚴格模式
- **寬鬆模式（預設 `mail.client-policy.strict-mode=false`）**：
  - 以 `X-App-Id: guest-app` 請求 `priority: "HIGH"` → 回傳 `200 OK`，自動降級為 `NORMAL` 並送入 `topic.send-mail.normal`。
- **嚴格模式（啟動參數 `--mail.client-policy.strict-mode=true`）**：
  - 以 `X-App-Id: guest-app` 呼叫 `POST /api/v1/mail` → 回傳 `403 Forbidden`（訊息含「未註冊的上游系統」）。

---

### TC-07：上游系統專屬限流配額覆寫（429）
- **前提**：`marketing-service` 設定 `rateLimitMaxRequests = 2`, `rateLimitWindowSeconds = 60`。
- **請求**：60 秒內以 `X-App-Id: marketing-service` 對不同收件人連續呼叫 `POST /api/v1/mail` 3 次。
- **驗收點**：
  - 前 2 次回傳 `200 OK`。
  - 第 3 次回傳 `429 Too Many Requests`，且回應 Header 包含 `Retry-After`（`1` ~ `60` 秒）。

---

### TC-08：Outbox 優先級插隊驗證
- **SQL 查驗**：於排程觸發前（或高頻併發壓測時）觀察 `OUTBOX_MESSAGE` 與 `OUTBOX_MESSAGE_HISTORY`：
  ```sql
  SELECT UUID, TOPIC, PRIORITY, OCCURRED_AT, ARCHIVED_AT, SEND_QUEUE_STATUS
  FROM OUTBOX_MESSAGE_HISTORY
  ORDER BY ID DESC LIMIT 10;
  ```
- **驗收點**：同一批次撈取中，`PRIORITY = 1`（`HIGH`）永遠早於 `PRIORITY = 2`（`NORMAL`）與 `PRIORITY = 3`（`BULK`）被發送至 Kafka。

---

### TC-09：Redis 快取命中與防穿透驗證
於終端機檢查 Redis 容器：
```powershell
# 查看已註冊系統快取（應為 JSON 字串，TTL 約 60~65 秒）
docker exec -it mail-service-redis redis-cli GET "mail:client-policy:auth-service"
docker exec -it mail-service-redis redis-cli TTL "mail:client-policy:auth-service"

# 呼叫未註冊系統後查看防穿透哨兵（應為 __NOT_FOUND__，TTL <= 30 秒）
docker exec -it mail-service-redis redis-cli GET "mail:client-policy:guest-app"
docker exec -it mail-service-redis redis-cli TTL "mail:client-policy:guest-app"
```

---

### TC-10：自動化單元測試驗證（免啟動外部容器）
```powershell
.\mvnw.cmd test '-Dtest=MailPriorityControlTest,EventTopicResolverAdapterTest,MailClientConfigApplicationServiceTest,RedisMailRateLimiterAdapterTest'
```
- **預期**：全部 17 項測試通過（`Failures: 0, Errors: 0, BUILD SUCCESS`）。

---

## 4. PowerShell 端到端快速測試腳本

```powershell
$adminHeaders = @{ "X-Admin-Key" = "mail-admin-dev-key" }

# 1. 對既有三個預設系統輪換並取得明文 X-Api-Key（若尚未建立請改用 POST /api/v1/mail-clients）
$auth = Invoke-RestMethod -Method Post -Uri "http://localhost:8080/api/v1/mail-clients/auth-service/rotate-api-key" -Headers $adminHeaders
$order = Invoke-RestMethod -Method Post -Uri "http://localhost:8080/api/v1/mail-clients/order-service/rotate-api-key" -Headers $adminHeaders
$mkt = Invoke-RestMethod -Method Post -Uri "http://localhost:8080/api/v1/mail-clients/marketing-service/rotate-api-key" -Headers $adminHeaders

# 2. TC-01: HIGH 權限 + 正確 X-Api-Key
Invoke-RestMethod -Method Post -Uri "http://localhost:8080/api/v1/mail" `
  -ContentType "application/json" `
  -Headers @{ "X-App-Id" = "auth-service"; "X-Api-Key" = $auth.apiKey } `
  -Body '{"email":"vip@example.com","subject":"[TC-01] OTP 驗證碼","content":"<p>驗證碼：884129</p>","targetId":"OTP-001","priority":"HIGH"}'

# 3. TC-02: 行銷系統請求 HIGH -> 自動降級為 BULK
Invoke-RestMethod -Method Post -Uri "http://localhost:8080/api/v1/mail" `
  -ContentType "application/json" `
  -Headers @{ "X-App-Id" = "marketing-service"; "X-Api-Key" = $mkt.apiKey } `
  -Body '{"email":"user1@example.com","subject":"[TC-02] 促銷通知","content":"<p>限時優惠</p>","targetId":"MKT-001","priority":"HIGH"}'

# 4. TC-03: 訂單系統未傳 priority -> 預設 NORMAL
Invoke-RestMethod -Method Post -Uri "http://localhost:8080/api/v1/mail" `
  -ContentType "application/json" `
  -Headers @{ "X-App-Id" = "order-service"; "X-Api-Key" = $order.apiKey } `
  -Body '{"email":"buyer@example.com","subject":"[TC-03] 訂單成立","content":"<p>訂單已成立</p>","targetId":"ORD-001"}'

# 5. TC-05: Kill Switch 停權測試（應回傳 403）
Invoke-RestMethod -Method Patch -Uri "http://localhost:8080/api/v1/mail-clients/order-service/status" `
  -ContentType "application/json" -Headers $adminHeaders -Body '{"enabled":false}' | Out-Null

try {
  Invoke-RestMethod -Method Post -Uri "http://localhost:8080/api/v1/mail" `
    -ContentType "application/json" `
    -Headers @{ "X-App-Id" = "order-service"; "X-Api-Key" = $order.apiKey } `
    -Body '{"email":"buyer@example.com","subject":"[TC-05] 應被拒","content":"<p>blocked</p>"}'
} catch {
  Write-Host "TC-05 Expected 403 ->" $_.Exception.Response.StatusCode.value__
}

# 6. 恢復 order-service 啟用狀態
Invoke-RestMethod -Method Patch -Uri "http://localhost:8080/api/v1/mail-clients/order-service/status" `
  -ContentType "application/json" -Headers $adminHeaders -Body '{"enabled":true}' | Out-Null
```
