# P3 非同步削峰接入（批次 API + Kafka 直連）— 測試與 E2E 驗證文件

> **測試對象**：`SendMailController#sendBatchMail` (`POST /api/v1/mail/batch`) · `MailApplicationService#publishBatchMailEvents` · `OutboxManagerAdapter#generateOutboxMessages` · `BulkInboundMailEventHandler` (`topic.mail.inbound.bulk`)  
> **自動化測試**：`MailBatchAndBulkInboundTest`（單元測試）· `MailBatchAndBulkInboundE2EIntegrationTest`（端到端 E2E 整合測試）  
> **關聯文件**：[`rate-limit-p3-design.md`](../planning/rate-limit-p3-design.md) · [`rate-limit-p1-test-scenarios.md`](./rate-limit-p1-test-scenarios.md)

---

## 1. 自動化測試執行方式

### 1.1 單元測試（免啟動任何外部容器）
```powershell
.\mvnw.cmd test '-Dtest=MailBatchAndBulkInboundTest'
```
涵蓋 5 項測試：
- 批次 API 最高優先級天花板鎖定為 `NORMAL`（不搶佔 `HIGH` 通道）、單次系統限流與 `generateOutboxMessages` 批次寫入
- 已停權系統（Kill Switch）呼叫批次 API 直接拒絕 `403`
- Kafka 直連消費正常流程（治理檢核 → 冪等 → 寄信）
- Kafka 直連消費命中 Kill Switch 停權略過
- Kafka 直連無效 Payload 拋出 `IllegalArgumentException` 直接送入 DLT

### 1.2 真實 E2E 整合測試（Spring Boot + MySQL + Redis + Kafka + Mailpit）
需先於 `D:\桌面\中間件\mail-service` 執行 `docker compose up -d`：
```powershell
.\mvnw.cmd test '-Dtest=MailBatchAndBulkInboundE2EIntegrationTest'
```
涵蓋 3 項端到端驗證：
1. `shouldAcceptBatchMailAndCapPriorityAtNormal`：真實 `MockMvc` 呼叫 `POST /api/v1/mail/batch`（3 筆含 `HIGH`），驗證回傳 `200`、`acceptedCount=3`、`effectivePriority="NORMAL"`。
2. `shouldRejectEmptyBatchRequestWith400`：送出空清單 `items: []`，驗證回傳 `400 Bad Request`。
3. `shouldConsumeDirectBulkInboundEventAndRecordIdempotencyE2E`：真實透過 `KafkaTemplate` 投遞 `BulkMailInboundEvent` 至 `topic.mail.inbound.bulk`，驗證 `BulkInboundMailEventHandler` 完成消費、寫入 MySQL `EVENT_IDEMPOTENT_LOG` 並於 Mailpit 寄出信件。

---

## 2. 人工 / QA 端到端（E2E）測試情境（TC-01 ~ TC-06）

| 編號 | 測試情境 | 入口 / 通道 | 預期結果 | 核心驗證重點 |
| --- | --- | --- | --- | --- |
| **TC-01** | 批次 API 正常寄信與優先級天花板 | `POST /api/v1/mail/batch`（`auth-service` 送 `HIGH` + `BULK`） | `200 OK`<br/>`effectivePriority: "NORMAL"` | 批次寫入 `OUTBOX_MESSAGE`，5 秒內轉發並於 Mailpit 收到全數信件，**沒有任何一筆進 `topic.send-mail.high`** |
| **TC-02** | 批次 API 筆數邊界檢查（0 筆 / 101 筆） | `POST /api/v1/mail/batch` | `400 Bad Request` | 攔截空陣列與超過 100 筆的請求 |
| **TC-03** | 批次 API 僅消耗 1 次系統限流配額 | `marketing-service`（配額 2/60s）送出 1 次 10 筆批次 | `200 OK`（剩餘配額 1） | 10 筆僅消耗 1 次 `mail:rate-limit:client:marketing-service` 計數，大幅減少 429 |
| **TC-04** | Kafka 直連 E2E（免打 HTTP，不撞 429） | Kafka UI 投遞 JSON 至 `topic.mail.inbound.bulk` | Mailpit 收到信件 | `EVENT_IDEMPOTENT_LOG` 新增 `BulkMailInboundEvent` 紀錄；不經 `OUTBOX_MESSAGE` |
| **TC-05** | Kafka 直連冪等防重 | Kafka UI 重送**相同 `outboxMessageUuid`** 的 JSON | 僅寄出 1 封信 | 第 2 次日誌印出 `[BulkInbound] 重複消費已略過`，Mailpit 不會收到重複信 |
| **TC-06** | Kafka 直連無效格式直進 DLT 告警 | Kafka UI 投遞缺 `email` 的 JSON 至 `topic.mail.inbound.bulk` | 進入 `topic.mail.inbound.bulk.DLT` | 不重試直接進 DLT，`MailDltEventHandler` 寄出管理員告警信至 Mailpit |

---

## 3. E2E 手動驗證操作範例

### 3.1 PowerShell 驗證 P3-A 批次 API（TC-01）
```powershell
$adminHeaders = @{ "X-Admin-Key" = "mail-admin-dev-key" }
$auth = Invoke-RestMethod -Method Post -Uri "http://localhost:8080/api/v1/mail-clients/auth-service/rotate-api-key" -Headers $adminHeaders

Invoke-RestMethod -Method Post -Uri "http://localhost:8080/api/v1/mail/batch" `
  -ContentType "application/json" `
  -Headers @{ "X-App-Id" = "auth-service"; "X-Api-Key" = $auth.apiKey } `
  -Body '{
    "items": [
      { "email": "e2e-1@example.com", "subject": "[P3-A] 批次信 1", "content": "<p>Batch 1</p>", "targetId": "BATCH-1", "priority": "HIGH" },
      { "email": "e2e-2@example.com", "subject": "[P3-A] 批次信 2", "content": "<p>Batch 2</p>", "targetId": "BATCH-2", "priority": "BULK" }
    ]
  }' | ConvertTo-Json
```
- **檢查點**：回應 `effectivePriority` 為 `NORMAL`；5 秒後至 Mailpit（`http://localhost:8025`）確認收到 2 封信，並至 Kafka UI（`http://localhost:8028`）確認進的是 `topic.send-mail.normal` 與 `topic.send-mail.bulk`（而非 `high`）。

### 3.2 Kafka UI 驗證 P3-B 直連通道（TC-04 / TC-05）
1. 打開 Kafka UI（`http://localhost:8028`）→ Topics → `topic.mail.inbound.bulk` → **Produce Message**。
2. Value 貼上以下 JSON 後送出：
   ```json
   {
     "appId": "marketing-service",
     "email": "kafka-direct@example.com",
     "subject": "[P3-B] Kafka 直連測試信",
     "content": "<p>直接由 topic.mail.inbound.bulk 消費寄出！</p>",
     "targetId": "EDM-20261218-001",
     "outboxMessageUuid": "11111111-2222-3333-4444-555555555555"
   }
   ```
3. **檢查點**：
   - Mailpit（`http://localhost:8025`）立即收到該封套好 `base_layout.html` 外框的信件。
   - 再重送一次**完全相同的 JSON**，確認 Mailpit 不會收到第 2 封（冪等生效）。
