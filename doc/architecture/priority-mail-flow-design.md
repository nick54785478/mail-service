# 分優先級寄信機制與端到端流程設計文件

> **定位**：現行已落地之「多優先級寄信控制（`HIGH` / `NORMAL` / `BULK`）」完整運作機制說明  
> **關聯文件**：[`mail-service-design.md`](./mail-service-design.md) · [`entity-design.md`](./entity-design.md) · [`adr-003-mandatory-api-key-with-sha256-direct-auth.md`](../adr/adr-003-mandatory-api-key-with-sha256-direct-auth.md) · [`priority-mail-control-test-scenarios.md`](../testing/priority-mail-control-test-scenarios.md)

---

## 1. 核心理念：全鏈路三段優先級隔離

要讓高優先級信件（如登入驗證碼 OTP）在系統塞入數萬封行銷信時依然能秒級送達，**只拆 Kafka Topic 是不夠的**。本服務在整個鏈路中落實了 **三段優先級隔離**：

1. **入口裁決隔離**：依 `MAIL_CLIENT_CONFIG` 驗證身分（`X-App-Id` + `X-Api-Key`），對超權請求自動降級，杜絕「所有系統都填 `HIGH`」的公地悲劇。
2. **資料庫 Outbox 排隊隔離**：`OUTBOX_MESSAGE` 記錄 `PRIORITY` 排序值（`1=HIGH`, `2=NORMAL`, `3=BULK`），透過複合索引 `idx_status_priority_occurred_at` 讓 `HIGH` 永遠優先插隊出隊，避免資料庫隊頭阻塞。
3. **Kafka 通道與消費執行緒隔離**：拆為 `high`、`normal`、`bulk` 三條獨立 Topic 與 Consumer Group，分配不同併發執行緒數（`5 / 3 / 1`），徹底隔離大流量批次信。

---

## 2. 端到端執行流程 (End-to-End Flow)

```mermaid
sequenceDiagram
    autonumber
    participant Caller as 上游系統
    participant Ctrl as SendMailController
    participant App as MailApplicationService
    participant Policy as CachedMailClientPolicyResolver
    participant RL as RedisMailRateLimiter
    participant Resolver as EventTopicResolverAdapter
    participant DB as MySQL (OUTBOX_MESSAGE)
    participant Relay as OutboxRelayJob (每 5 秒)
    participant Kafka as Kafka (high / normal / bulk)
    participant Consumer as MailSendRequestedEventHandler
    participant SMTP as SMTP Server

    %% 1. 入口與身分驗證
    Caller->>Ctrl: POST /api/v1/mail<br/>Headers: X-App-Id, X-Api-Key<br/>Body: priority (預設 NORMAL)
    Ctrl->>App: publishSentMailEvent(command)

    %% 2. 治理策略與防冒充
    App->>Policy: resolvePolicy(appId) (Redis 60s → MySQL)
    alt 嚴格模式且未註冊 / enabled == false (Kill Switch)
        App-->>Caller: 403 Forbidden
    else 已註冊但 X-Api-Key 缺失或 SHA-256 不符
        App-->>Caller: 401 Unauthorized
    end

    %% 3. 專屬限流
    App->>RL: checkAndAcquire(appId, email, customMax, customWindow)
    alt 超過系統專屬配額或收件人防刷上限
        RL-->>Caller: 429 Too Many Requests + Retry-After
    end

    %% 4. 優先級裁決與寫入 Outbox
    App->>App: effectivePriority = requested.capWith(maxAllowed)<br/>(超權自動降級並記錄 WARN)
    App->>Resolver: resolveTopic(MailSendRequestedEvent)
    Resolver-->>App: topic.send-mail.{high|normal|bulk}
    App->>DB: INSERT OUTBOX_MESSAGE (STATUS=INITIAL, PRIORITY=1|2|3)
    Ctrl-->>Caller: 200 OK ("寄信成功!")

    %% 5. Outbox 優先級插隊轉發
    loop Quartz 每 5 秒觸發
        Relay->>DB: SELECT Top 500 WHERE STATUS=INITIAL AND >2s<br/>ORDER BY PRIORITY ASC, OCCURRED_AT ASC<br/>FOR UPDATE SKIP LOCKED
        Relay->>Kafka: 逐筆發布至對應 Topic 並等待 Broker ACK
        Relay->>DB: 成功 → 歸檔 OUTBOX_MESSAGE_HISTORY (SENT) 並刪除主表
    end

    %% 6. 三通道獨立消費與寄信
    Kafka->>Consumer: 依通道分發 (high:5 / normal:3 / bulk:1)
    Consumer->>DB: INSERT IGNORE EVENT_IDEMPOTENT_LOG (原子冪等)
    Consumer->>App: sendMail(command) → 套用 base_layout.html
    App->>SMTP: JavaMailSender 發信
    Note over Kafka,Consumer: 消費失敗採指數退避重試 5 次，<br/>耗盡後轉入各自 .DLT 觸發管理員告警
```

---

## 3. 六大處理階段詳解

### 階段一：接收請求與防腐轉換
- `SendMailController` 接收 `POST /api/v1/mail`，讀取選填 Header `X-App-Id`（預設 `"default"`）、`X-Api-Key` 與 Body 中的 `priority`（預設 `NORMAL`）。
- 經 `@Valid` 驗證欄位後，透過 `MailResourceAssembler` 轉為純 Java Record `PublishAndSendMailCommand`。

### 階段二：上游治理策略、Kill Switch 與 API Key 驗證
- `MailApplicationService` 呼叫 `MailClientPolicyResolverPort`（底層 `CachedMailClientPolicyResolverAdapter` 先查 Redis `mail:client-policy:{appId}`，未命中才查 `MAIL_CLIENT_CONFIG` 並回填 60 秒快取；查無紀錄寫入 30 秒 `__NOT_FOUND__` 防穿透）。
- **Kill Switch**：若 `enabled == false` 立即拋出 `MailClientDisabledException`（`HTTP 403`）。
- **嚴格模式**：正式環境 `strict-mode=true` 時，未登記之 `X-App-Id` 直接回 `403`。
- **直連防冒充**：透過 `SecretEncoderPort`（`Sha256SecretEncoderAdapter`）以常數時間比對 `X-Api-Key` 與 `API_KEY_HASH`，不符回 `401`。

### 階段三：專屬配額 Redis 限流
- 呼叫 `MailRateLimiterPort`（`RedisMailRateLimiterAdapter` 執行原子 Lua Script），優先套用該 `appId` 在 `MAIL_CLIENT_CONFIG` 設定的專屬配額（`null` 則回退全域預設 100 次/60s），並同步檢核單一收件人防刷上限（5 封/60s）。超限回傳 `429` 與精確 `Retry-After` 秒數。

### 階段四：優先級上限裁決與 Outbox 寫入
- 透過 `MailPriority.capWith(maxAllowedPriority)` 進行裁決：
  - `HIGH(1) < NORMAL(2) < BULK(3)`（數值越小優先級越高）。
  - 若 `marketing-service`（上限 `BULK`）傳入 `HIGH`，系統不會報錯中斷，而是**自動降級為 `BULK`** 並記錄 `[PriorityControl]` `WARN` 日誌。
- `EventTopicResolverAdapter` 依裁決後的有效優先級回傳對應 Topic，`OutboxManagerAdapter` 將事件 JSON 與 `PRIORITY`（`1`/`2`/`3`）一併寫入 `OUTBOX_MESSAGE`。

### 階段五：Outbox 優先級插隊轉發
- `OutboxRelayJob` 每 5 秒觸發 `OutboxRelayApplicationService`。
- `OutboxMessageRepository` 執行 `findTop500ByStatusAndOccurredAtBeforeOrderByPriorityAscOccurredAtAsc`，命中複合索引 `idx_status_priority_occurred_at` 並加上 `FOR UPDATE SKIP LOCKED`（多節點並行不衝突）。
- `PRIORITY = 1` 的事件會優先於 `2` 與 `3` 被取出，逐筆送往 Kafka 並同步等待 Broker ACK，成功後即刻歸檔至 `OUTBOX_MESSAGE_HISTORY` 並從主表刪除。
- 底層 SQL、B-Tree 索引插隊原理、多節點 `SKIP LOCKED` 時序圖與維護注意事項詳見 👉 **[Outbox 優先級插隊轉發與高併發機制說明 (`outbox-priority-relay-design.md`)](./outbox-priority-relay-design.md)**。

### 階段六：三通道獨立消費、冪等與 DLT 告警
- `MailSendRequestedEventHandler` 宣告三個獨立的 `@KafkaListener`：

| 優先級 | Rank | Kafka Topic | Consumer Group | 併發數 (`concurrency`) | 對應 DLT Topic | 適用業務 |
| --- | --- | --- | --- | --- | --- | --- |
| **`HIGH`** | `1` | `topic.send-mail.high` | `group.send-mail.high` | `5` | `topic.send-mail.high.DLT` | OTP 驗證碼、密碼重設、安全告警 |
| **`NORMAL`** | `2` | `topic.send-mail.normal` | `group.send-mail.normal` | `3` | `topic.send-mail.normal.DLT` | 訂單通知、審核通知、一般業務信 |
| **`BULK`** | `3` | `topic.send-mail.bulk` | `group.send-mail.bulk` | `1` | `topic.send-mail.bulk.DLT` | 行銷電子報、活動推播、批次報表 |

- 三個監聽器共用同一套 `processRecord(...)`：反序列化 → `INSERT IGNORE` 原子冪等 → `MailApplicationService.sendMail(...)` 套用 `base_layout.html` → SMTP 寄出。
- 若消費失敗，經 `KafkaConfiguration` 指數退避重試 5 次後自動送入各自 `.DLT`，由 `MailDltEventHandler` 統一監聽三條 `.DLT` 發出管理員告警。

---

## 4. 關鍵程式碼元件對照

| 職責 | 類別 |
| --- | --- |
| 優先級列舉與降級規則 | `application.shared.vo.MailPriority` |
| 治理策略快取解析 | `infra.adapter.CachedMailClientPolicyResolverAdapter` |
| 金鑰 SHA-256 驗證 | `infra.adapter.Sha256SecretEncoderAdapter` |
| 專屬配額限流 | `infra.adapter.RedisMailRateLimiterAdapter` |
| 主流程編排與裁決 | `application.service.MailApplicationService` |
| 多優先級 Topic 路由 | `config.config.EventMessageConfiguration` · `infra.adapter.EventTopicResolverAdapter` |
| Outbox 優先級排序查詢 | `infra.persistence.outbox.repository.OutboxMessageRepository` |
| 三通道消費與 DLT 告警 | `iface.event.MailSendRequestedEventHandler` · `iface.event.MailDltEventHandler` |
