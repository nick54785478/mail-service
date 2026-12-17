# 優先級 Topic 分流與上游系統治理表設計文件

> **定位**：全集團級 MailService 第二道防線（Priority Isolation）與多租戶接入申請治理規格  
> **關聯文件**：[`rate-limiting-and-resilience-design.md`](./rate-limiting-and-resilience-design.md) · [`redis-rate-limiter-design.md`](../architecture/redis-rate-limiter-design.md) · [`BACKLOG.md`](./BACKLOG.md)

---

## 1. 設計目標與實務背景 (Context & Goals)

在全集團共用寄信服務的實務場景中，面臨兩個必須同時解決的問題：

1. **避免批次信塞爆核心驗證信（Priority Isolation）**：
   - 單一 `topic.send-mail` 通道下，行銷系統一次灌入 10 萬封電子報會阻塞登入驗證碼（OTP）與密碼重設信。
   - 若僅拆 Kafka Topic 而未調整 Outbox 排序，大量 `BULK` 事件同樣會在 `OUTBOX_MESSAGE` 主表造成**資料庫隊頭阻塞（Head-of-Line Blocking）**。
2. **解決優先級濫用與動態開通申請（Client Governance）**：
   - 實務上各上游系統需透過「申請單」接入 MailService，申請核准項目通常包含：**最高可用優先級**、**專屬限流配額**與**負責聯絡窗口**。
   - 若將規則寫死在 `application.properties`，每次新系統接入、調整配額或緊急停權（Kill Switch）都必須重新部署服務。

因此本設計將 **上游系統治理表（`MAIL_CLIENT_CONFIG`）**、**Redis 快取**、**Outbox 優先級出隊** 與 **三條優先級 Kafka Topic** 整合為一致的治理架構。

---

## 2. 整體架構與資料流 (Architecture)

```mermaid
flowchart TB
    REQ["POST /api/v1/mail<br/>Header: X-App-Id<br/>Body: priority (選填, 預設 NORMAL)"] --> POLICY

    subgraph GOV["1. 上游系統治理與權限裁決"]
        POLICY["MailClientPolicyPort<br/>(Cache-Aside: Redis 60s → MySQL)"]
        DB_CFG[("MySQL<br/>MAIL_CLIENT_CONFIG")]
        REDIS_CFG[("Redis Cache<br/>mail:client-policy:{appId}")]
        POLICY --> REDIS_CFG
        REDIS_CFG -.Cache Miss.-> DB_CFG

        KILL{"enabled == true ?"}
        POLICY --> KILL
        KILL -.false.-> R403["403 Forbidden<br/>(系統已停權 / Kill Switch)"]
    end

    KILL -->|"true"| RL["2. Redis 入口限流<br/>(套用該 APP 專屬配額 + 收件人防刷)"]
    RL -.超限.-> R429["429 Too Many Requests"]
    RL -->|"通過"| CAP["3. 優先級上限裁決<br/>effectivePriority = downgradeIfExceed(req, maxPriority)"]

    CAP --> OUTBOX[("4. MySQL OUTBOX_MESSAGE<br/>索引: STATUS + PRIORITY + OCCURRED_AT")]
    OUTBOX -->|"Top 500 OrderBy Priority ASC, OccurredAt ASC<br/>(FOR UPDATE SKIP LOCKED)"| RELAY["OutboxRelayJob"]

    subgraph TOPICS["5. 優先級 Kafka 通道隔離"]
        T_HIGH["topic.send-mail.high<br/>(concurrency=5)"]
        T_NORM["topic.send-mail.normal<br/>(concurrency=3)"]
        T_BULK["topic.send-mail.bulk<br/>(concurrency=1)"]
    end

    RELAY --> T_HIGH
    RELAY --> T_NORM
    RELAY --> T_BULK

    T_HIGH --> HANDLER["MailSendRequestedEventHandler<br/>(共用反序列化 / 冪等 / 寄信邏輯)"]
    T_NORM --> HANDLER
    T_BULK --> HANDLER
```

---

## 3. 上游系統治理表設計 (`MAIL_CLIENT_CONFIG`)

### 3.1 資料表欄位與 DDL

| 欄位名稱 | DB 型別 | 約束 | 說明 |
| --- | --- | --- | --- |
| `APP_ID` | `VARCHAR(64)` | PK | 上游系統唯一識別碼（申請核准時配發，對應 `X-App-Id`，如 `auth-service`） |
| `API_KEY_HASH` | `VARCHAR(128)` | NOT NULL | 強制配發之直連 `API_KEY` SHA-256 雜湊值（絕不存明文，詳見 [ADR-003](../adr/adr-003-mandatory-api-key-with-sha256-direct-auth.md)） |
| `APP_NAME` | `VARCHAR(100)` | NOT NULL | 系統顯示名稱（如「會員認證中心」） |
| `OWNER_EMAIL` | `VARCHAR(150)` | NOT NULL | 系統負責團隊聯絡信箱（異常或 DLT 告警通知用） |
| `MAX_PRIORITY` | `VARCHAR(16)` | NOT NULL | 核准的最高優先級：`HIGH` / `NORMAL` / `BULK` |
| `RATE_LIMIT_MAX_REQUESTS` | `INT` | Nullable | 該系統專屬限流上限（`NULL` 時回退全域預設 `100`） |
| `RATE_LIMIT_WINDOW_SECONDS` | `BIGINT` | Nullable | 該系統限流視窗秒數（`NULL` 時回退全域預設 `60`） |
| `ENABLED` | `TINYINT(1)` | NOT NULL, Default `1` | **緊急開關（Kill Switch）**：設為 `0` 立即拒絕該系統所有請求 |
| `CREATED_AT` | `DATETIME` | NOT NULL | 建立時間（JPA Auditing） |
| `UPDATED_AT` | `DATETIME` | NOT NULL | 最後異動時間（JPA Auditing） |

```sql
CREATE TABLE IF NOT EXISTS `MAIL_CLIENT_CONFIG` (
  `APP_ID` VARCHAR(64) NOT NULL,
  `API_KEY_HASH` VARCHAR(128) NOT NULL,
  `APP_NAME` VARCHAR(100) NOT NULL,
  `OWNER_EMAIL` VARCHAR(150) NOT NULL,
  `MAX_PRIORITY` VARCHAR(16) NOT NULL DEFAULT 'NORMAL',
  `RATE_LIMIT_MAX_REQUESTS` INT DEFAULT NULL,
  `RATE_LIMIT_WINDOW_SECONDS` BIGINT DEFAULT NULL,
  `ENABLED` TINYINT(1) NOT NULL DEFAULT 1,
  `CREATED_AT` DATETIME NOT NULL,
  `UPDATED_AT` DATETIME NOT NULL,
  PRIMARY KEY (`APP_ID`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci;
```

### 3.2 未登記 `APP_ID` 的處理模式（可配置）
透過設定 `mail.client-policy.strict-mode` 控制：
- **寬鬆模式（`false`，開發/過渡期預設）**：未登記的 `APP_ID` 套用預設策略（`enabled=true`、`maxPriority=NORMAL`、全域預設限流配額），確保既有呼叫端平滑過渡。
- **嚴格模式（`true`，全集團正式環境推薦）**：未經申請登記的 `APP_ID` 直接回傳 `HTTP 403 Forbidden`，強制所有接入系統完成申請流程。

### 3.3 Redis Cache-Aside 快取策略（保護 MySQL 效能）
- **Key 格式**：`mail:client-policy:{appId}`
- **TTL**：`60 秒`（搭配隨機 0~5 秒 Jitter 避免快取雪崩）。
- **防快取穿透**：若查無該 `APP_ID`，將「未登記標記（`NOT_FOUND`）」寫入 Redis 並設短 TTL（如 `30 秒`），避免惡意隨機 `X-App-Id` 直接打穿 MySQL。
- **即時生效（Cache Eviction）**：未來提供管理 API 或人工審核更新 `MAIL_CLIENT_CONFIG`（例如緊急停權）時，同步執行 `DEL mail:client-policy:{appId}` 即可秒級生效。

### 3.4 `APP_ID` 配發與強制防冒充驗證機制 (Anti-Spoofing)
`APP_ID` 由平台於上游系統提交接入申請並審核通過時配發。由於目前**無 API Gateway 規劃**，本服務統一採用**強制直連 API Key + SHA-256 單向雜湊驗證**（詳見 [ADR-003](../adr/adr-003-mandatory-api-key-with-sha256-direct-auth.md)）：

- **註冊一律配發金鑰**：開通時自動產生 256-bit 隨機明文 `apiKey`（`mk_` 前綴，僅當次回傳一次），資料庫 `API_KEY_HASH` 強制寫入 64 碼 SHA-256 Hex 雜湊。
- **寄信一律驗證 `X-Api-Key`**：命中已註冊 `APP_ID` 時透過 `SecretEncoderPort` 執行常數時間比對，缺失或錯誤直接回傳 `HTTP 401 Unauthorized`。
- **管理端 `X-Admin-Key` 保護**：`/api/v1/mail-clients/**` 維護 API 由 `AdminApiKeyInterceptor` 攔截驗證（支援設定檔存放 `sha256:` 密文）。

---

## 4. 優先級裁決與防濫用規則

### 4.1 `MailPriority` 列舉 (`application.shared.vo`)

| Enum | 資料庫排序值 (`rank`) | 適用場景 |
| --- | --- | --- |
| `HIGH` | `1` | 登入驗證碼 (OTP)、密碼重設、帳號安全告警 |
| `NORMAL` | `2`（預設） | 訂單成立、審核通知、一般業務互動信 |
| `BULK` | `3` | 行銷電子報、活動推廣、批次統計報表 |

### 4.2 裁決邏輯（Downgrade Strategy）
- 呼叫端於 `PublishAndSendMailResource` 傳入選填欄位 `priority`（未傳預設 `NORMAL`）。
- 服務端依據該 `APP_ID` 的 `maxPriority` 進行裁決：
  ```java
  // rank 越小代表優先級越高（HIGH=1 < NORMAL=2 < BULK=3）
  MailPriority effective = requested.getRank() < policy.maxPriority().getRank()
          ? policy.maxPriority()
          : requested;
  ```
- 若發生自動降級（例如 `marketing-service` 傳入 `HIGH` 被降為 `BULK`），系統記錄 `WARN` 審計日誌並以 `effective` 繼續執行，不中斷合法寄信但徹底杜絕搶佔高優先通道。

---

## 5. Outbox 防隊頭阻塞設計

為防止大量 `BULK` 事件塞滿 `OUTBOX_MESSAGE` 導致 `HIGH` 無法即時轉發至 Kafka：

1. **`OutboxMessage` / `OutboxMessageHistory` 新增欄位**：
   - `PRIORITY INT NOT NULL DEFAULT 2`（對應 `MailPriority.rank`：`1=HIGH`, `2=NORMAL`, `3=BULK`）。
2. **複合索引升級**：
   - 將原索引 `idx_status_occurred_at (SEND_QUEUE_STATUS, OCCURRED_AT)` 升級為：
     ```sql
     KEY `idx_status_priority_occurred_at` (`SEND_QUEUE_STATUS`, `PRIORITY`, `OCCURRED_AT`)
     ```
3. **排程查詢升級**：
   - `OutboxMessageRepository` 改為：
     `findTop500ByStatusAndOccurredAtBeforeOrderByPriorityAscOccurredAtAsc(OutboxStatus.INITIAL, timeout)`
   - 保留 `FOR UPDATE SKIP LOCKED`，每次輪詢會優先將所有 `HIGH (1)` 事件送出，再依序處理 `NORMAL (2)` 與 `BULK (3)`。

---

## 6. Kafka 多優先級通道與配置設計

### 6.1 Topic 與 Consumer 配置表

| 優先級 | Topic (`messaging.topics.*`) | Consumer Group | 建議 Concurrency | DLT Topic（自動對應） |
| --- | --- | --- | --- | --- |
| `HIGH` | `topic.send-mail.high` | `group.send-mail.high` | `5` | `topic.send-mail.high.DLT` |
| `NORMAL` | `topic.send-mail.normal` | `group.send-mail.normal` | `3` | `topic.send-mail.normal.DLT` |
| `BULK` | `topic.send-mail.bulk` | `group.send-mail.bulk` | `1` | `topic.send-mail.bulk.DLT` |

### 6.2 元件擴充方式
- **`EventTopicResolverAdapter`**：針對 `MailSendRequestedEvent`，依 `event.priority()` 查找對應優先級 Topic；`EventJsonCodec` 仍維持單一 `MailSendRequestedEvent.class` 多型註冊，無須重複註冊子類。
- **`MailSendRequestedEventHandler`**：宣告三個 `@KafkaListener` 分別綁定 `high` / `normal` / `bulk` Topic 與對應 `concurrency`，內部共用同一支 `processRecord(ConsumerRecord, String topic)` 方法，確保反序列化與冪等邏輯不重複。
- **`MailDltEventHandler`**：透過 `@KafkaListener(topics = { ...high.dlt, ...normal.dlt, ...bulk.dlt })` 統一接收三條通道的死信。

---

## 7. 六角架構 Port 抽象與未來演進

```text
Application Layer:
  ├── MailClientPolicyPort          (查詢 appId 的治理規則，隔離 DB 與 Redis)
  │     └── ClientPolicy (Record: appId, maxPriority, rateLimitMax, rateLimitWindow, enabled)
  ├── MailRateLimiterPort           (擴充支援帶入 ClientPolicy 的客製配額)
  └── EventTopicResolverPort        (依 event.priority() 解析優先級 Topic)

Infrastructure Layer:
  ├── CachedMailClientPolicyAdapter (Redis Cache-Aside + MailClientConfigRepository)
  └── MailClientConfig (JPA Entity) + MailClientConfigRepository
```

> **未來升級 `MailService`（補入 `Domain Layer`）時**：若進一步導入模板管理表（`MAIL_TEMPLATE`），可將優先級決策升級為「由 `templateCode` 綁定預設優先級，再受 `MAIL_CLIENT_CONFIG.MAX_PRIORITY` 上限約束」，既有表結構與通道設計完全沿用。

---

## 8. 實作檢核清單 (Implementation Checklist)

- [ ] 新增 `MailPriority` 列舉與 `ClientPolicy` Record（`application.shared`）
- [ ] 新增 `MailClientPolicyPort`、`MailClientDisabledException`（對應 `HTTP 403`）
- [ ] 新增 `MailClientConfig` Entity / Repository 與 `CachedMailClientPolicyAdapter`（Redis Cache-Aside）
- [ ] 更新 `RedisMailRateLimiterAdapter` 支援套用該 `APP_ID` 的專屬配額
- [ ] `OutboxMessage` / `OutboxMessageHistory` / `init-schema.sql` 補上 `PRIORITY` 欄位與複合索引
- [ ] 擴充 `EventMessageConfiguration`、`EventTopicResolverAdapter` 與 `application.properties` 三條優先級 Topic
- [ ] 更新 `SendMailController`、`MailSendRequestedEventHandler`（3 Listeners）與 `MailDltEventHandler`（3 DLT Topics）
- [ ] 補齊單元測試（權限停權、優先級自動降級、快取命中與穿透防護、三通道 Topic 路由）
