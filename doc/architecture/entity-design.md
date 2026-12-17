# Mail Service — Entity & Schema 設計文件

> **資料庫**：MySQL 8.0 (`mail-service`，`utf8mb4` / `utf8mb4_unicode_ci`)  
> **持久化層**：Spring Data JPA + Hibernate (`AuditingEntityListener`)  
> **Schema 參考檔**：[`init-schema.sql`](../../init-schema.sql)  
> **主設計文件**：[`mail-service-design.md`](./mail-service-design.md)

---

## 1. 總覽與 ER 圖 (Overview & ER Diagram)

本服務的資料表皆歸屬在 Infrastructure 持久化層（`com.example.demo.infra.persistence.*`），共包含 **4 張核心資料表**，分別支撐：
1. **Transactional Outbox 機制**（`OUTBOX_MESSAGE` + `OUTBOX_MESSAGE_HISTORY`）
2. **消費端冪等保護**（`EVENT_IDEMPOTENT_LOG`）
3. **上游系統治理與配額管理**（`MAIL_CLIENT_CONFIG`）

```mermaid
erDiagram
    OUTBOX_MESSAGE {
        BIGINT ID PK "Auto Increment"
        VARCHAR UUID UK "事件唯一識別碼 (BaseEvent.outboxMessageUuid)"
        VARCHAR USER_ID "觸發者帳號 (預設 System)"
        VARCHAR EVENT_CLASS_NAME "事件完整類別名稱"
        DATETIME OCCURRED_AT "事件建立時間 (@CreatedDate)"
        VARCHAR TARGET_ID "外部業務關聯代碼"
        TEXT BODY "序列化後 JSON Payload"
        VARCHAR TOPIC "目標 Kafka Topic"
        INT RETRY_COUNT "重試次數 (預設 0)"
        VARCHAR FAIL_REASON "失敗原因"
        VARCHAR SEND_QUEUE_STATUS "INITIAL / SENT / FAILED"
    }

    OUTBOX_MESSAGE_HISTORY {
        BIGINT ID PK "Auto Increment"
        VARCHAR UUID "原 Outbox 主表 UUID"
        VARCHAR USER_ID "觸發者帳號"
        VARCHAR EVENT_CLASS_NAME "事件完整類別名稱"
        DATETIME OCCURRED_AT "原事件發生時間"
        VARCHAR TARGET_ID "外部業務關聯代碼"
        TEXT BODY "序列化後 JSON Payload"
        VARCHAR TOPIC "目標 Kafka Topic"
        INT RETRY_COUNT "最終累積重試次數"
        VARCHAR FAIL_REASON "最終失敗原因"
        VARCHAR SEND_QUEUE_STATUS "SENT / FAILED"
        DATETIME ARCHIVED_AT "歸檔寫入時間 (@CreatedDate)"
    }

    EVENT_IDEMPOTENT_LOG {
        VARCHAR EVENT_TYPE PK "事件完整類別名稱 (複合主鍵)"
        VARCHAR UNIQUE_ID PK "對應 OutboxMessage.UUID (複合主鍵)"
        VARCHAR TARGET_ID "外部業務目標代碼"
        TIMESTAMP CREATED_DATE "首次消費時間 (@CreatedDate)"
    }

    MAIL_CLIENT_CONFIG {
        VARCHAR APP_ID PK "上游系統識別碼 (X-App-Id)"
        VARCHAR API_KEY_HASH "直連 API Key SHA-256 雜湊"
        VARCHAR APP_NAME "系統顯示名稱"
        VARCHAR OWNER_EMAIL "負責團隊聯絡信箱"
        VARCHAR MAX_PRIORITY "HIGH / NORMAL / BULK"
        INT RATE_LIMIT_MAX_REQUESTS "專屬限流上限 (Nullable)"
        BIGINT RATE_LIMIT_WINDOW_SECONDS "專屬限流視窗秒數 (Nullable)"
        TINYINT ENABLED "緊急開關 (Kill Switch)"
        DATETIME CREATED_AT "建立時間"
        DATETIME UPDATED_AT "最後異動時間"
    }

    OUTBOX_MESSAGE ||..o| OUTBOX_MESSAGE_HISTORY : "歸檔搬移 (by UUID)"
    OUTBOX_MESSAGE_HISTORY ||..o| EVENT_IDEMPOTENT_LOG : "消費冪等對照 (UUID = UNIQUE_ID)"
```

> **設計說明**：資料表之間不建立實體 Foreign Key 約束，以邏輯關聯（`UUID`）維繫；原因為 `OUTBOX_MESSAGE` 紀錄於歸檔後會立即從主表刪除，避免外鍵約束影響高併發刪除與歸檔效能。

---

## 2. Entity 詳細設計

### 2.1 `OutboxMessage`（Outbox 主表）

- **資料表名稱**：`OUTBOX_MESSAGE`
- **類別路徑**：`com.example.demo.infra.persistence.outbox.entity.OutboxMessage`
- **對應 Repository**：`OutboxMessageRepository`
- **定位**：暫存尚未成功發布至 Kafka 的事件；成功發布或超過重試上限後會搬移至歷史表並立即從主表刪除，確保輪詢查詢維持極小資料量。

#### 欄位規格

| Java 屬性 | DB 欄位名稱 | Java 型別 | DB 型別 | 約束 / 註解 | 說明 |
| --- | --- | --- | --- | --- | --- |
| `id` | `ID` | `Long` | `BIGINT(20)` | PK, `IDENTITY` | 自動遞增流水號 |
| `uuid` | `UUID` | `String` | `VARCHAR(36)` | NOT NULL, UK | 事件唯一識別碼（對應 `BaseEvent.outboxMessageUuid()`） |
| `userId` | `USER_ID` | `String` | `VARCHAR(32)` | NOT NULL | 觸發事件的使用者帳號（預設 `"System"`） |
| `className` | `EVENT_CLASS_NAME` | `String` | `VARCHAR(255)` | NOT NULL | 事件完整類別名稱 |
| `occurredAt` | `OCCURRED_AT` | `Date` | `DATETIME` | `@CreatedDate` | 事件建立時間（JPA Auditing 自動帶入） |
| `targetId` | `TARGET_ID` | `String` | `VARCHAR(36)` | Nullable | 外部業務關聯代碼（如訂單號） |
| `body` | `BODY` | `String` | `TEXT` (`@Lob`) | NOT NULL | `EventJsonCodec` 序列化後的事件 JSON |
| `topic` | `TOPIC` | `String` | `VARCHAR(100)` | NOT NULL | 目標 Kafka Topic 名稱 |
| `priority` | `PRIORITY` | `Integer` | `INT` | NOT NULL, Default `2` | 排隊優先級排序值（`1=HIGH`, `2=NORMAL`, `3=BULK`） |
| `retryCount` | `RETRY_COUNT` | `Integer` | `INT` | NOT NULL, Default `0` | 累積重試次數 |
| `failReason` | `FAIL_REASON` | `String` | `VARCHAR(500)` | Nullable | 發送失敗原因 |
| `status` | `SEND_QUEUE_STATUS` | `OutboxStatus` | `VARCHAR(30)` | `@Enumerated(STRING)` | 狀態：`INITIAL` / `SENT` / `FAILED` |

#### 索引與併發鎖設計
- **複合索引**：`idx_status_priority_occurred_at (SEND_QUEUE_STATUS, PRIORITY, OCCURRED_AT)`  
  對應排程查詢 `findTop500ByStatusAndOccurredAtBeforeOrderByPriorityAscOccurredAtAsc(INITIAL, timeout)`，直接命中索引並確保 `HIGH` 事件永遠優先出隊。
- **唯一索引**：`uk_outbox_message_uuid (UUID)`，防止同一事件重複寫入 Outbox。
- **高併發悲觀鎖**：Repository 查詢掛載 `@Lock(LockModeType.PESSIMISTIC_WRITE)` 與 `@QueryHint(name = "jakarta.persistence.lock.timeout", value = "-2")`，在 MySQL 轉譯為 `FOR UPDATE SKIP LOCKED`，讓多節點同時輪詢時自動跳過已被鎖定的列。

#### 領域行為方法
- `@PrePersist prePersist()`：若 `status` 為 `null`，預設設為 `OutboxStatus.INITIAL`。
- `create(CreateOutboxMessageCommand)`：填充初始欄位並將 `retryCount` 設為 `0`。
- `publish()`：狀態轉為 `OutboxStatus.SENT`。
- `increaseRetry()`：將 `retryCount` 遞增 `1`（不改變狀態，保留 `INITIAL` 待下次補償）。
- `fail(String reason)`：記錄 `failReason` 並將狀態轉為 `OutboxStatus.FAILED`。

---

### 2.2 `OutboxMessageHistory`（Outbox 歷史歸檔表）

- **資料表名稱**：`OUTBOX_MESSAGE_HISTORY`
- **類別路徑**：`com.example.demo.infra.persistence.outbox.entity.OutboxMessageHistory`
- **對應 Repository**：`OutboxMessageHistoryRepository`
- **定位**：永久保存已完成處理（`SENT`）或確定放棄（`FAILED`）的 Outbox 紀錄，提供稽核追蹤與問題排查，與主表分離以維持主表效能。

#### 欄位規格

| Java 屬性 | DB 欄位名稱 | Java 型別 | DB 型別 | 約束 / 註解 | 說明 |
| --- | --- | --- | --- | --- | --- |
| `id` | `ID` | `Long` | `BIGINT(20)` | PK, `IDENTITY` | 歷史表流水號主鍵 |
| `uuid` | `UUID` | `String` | `VARCHAR(36)` | Index (`idx_history_uuid`) | 關聯原主表的唯一識別碼 |
| `userId` | `USER_ID` | `String` | `VARCHAR(32)` | NOT NULL | 觸發者帳號 |
| `className` | `EVENT_CLASS_NAME` | `String` | `VARCHAR(255)` | NOT NULL | 事件完整類別名稱 |
| `occurredAt` | `OCCURRED_AT` | `Date` | `DATETIME` | NOT NULL | 原事件最初發生時間 |
| `targetId` | `TARGET_ID` | `String` | `VARCHAR(36)` | Nullable | 外部業務目標代碼 |
| `body` | `BODY` | `String` | `TEXT` (`@Lob`) | NOT NULL | 事件 JSON 內容 |
| `topic` | `TOPIC` | `String` | `VARCHAR(100)` | NOT NULL | 發布的目標 Topic |
| `retryCount` | `RETRY_COUNT` | `Integer` | `INT` | NOT NULL | 最終累積的重試次數 |
| `failReason` | `FAIL_REASON` | `String` | `VARCHAR(500)` | Nullable | 若為 `FAILED`，記錄最後失敗原因 |
| `status` | `SEND_QUEUE_STATUS` | `OutboxStatus` | `VARCHAR(30)` | `@Enumerated(STRING)` | 歸檔狀態（`SENT` / `FAILED`） |
| `archivedAt` | `ARCHIVED_AT` | `Date` | `DATETIME` | `@CreatedDate`, Index (`idx_history_archived_at`) | 歸檔寫入時間（JPA Auditing 自動帶入） |

#### 工廠方法
- `OutboxMessageHistory.from(OutboxMessage source, OutboxStatus overrideStatus)`：將主表實體複製為歷史表實體；若提供 `overrideStatus`（如 `SENT`）則覆寫狀態，傳入 `null` 則沿用來源狀態（如 `FAILED`）。

---

### 2.3 `EventIdempotentLog`（消費端冪等紀錄表）

- **資料表名稱**：`EVENT_IDEMPOTENT_LOG`
- **類別路徑**：`com.example.demo.infra.persistence.idempotent.entity.EventIdempotentLog`
- **複合主鍵類別**：`EventIdempotentLog.EventIdempotentLogId` (`@IdClass`)
- **對應 Repository**：`EventIdempotentLogRepository`
- **定位**：記錄已消費的 Kafka 事件，避免 Broker At-Least-Once 投遞或 Rebalance 造成重複寄信。

#### 欄位規格

| Java 屬性 | DB 欄位名稱 | Java 型別 | DB 型別 | 約束 / 註解 | 說明 |
| --- | --- | --- | --- | --- | --- |
| `eventType` | `EVENT_TYPE` | `String` | `VARCHAR(190)` | Composite PK, Index (`idx_type_key`) | 事件完整類別名稱 |
| `uniqueKey` | `UNIQUE_ID` | `String` | `VARCHAR(64)` | Composite PK | 對應 `OutboxMessage.UUID` |
| `targetId` | `TARGET_ID` | `String` | `VARCHAR(36)` | Nullable | 外部業務目標代碼 |
| `createdDate` | `CREATED_DATE` | `Date` | `TIMESTAMP` | `@CreatedDate` | 首次消費時間 |

#### 冪等寫入策略
- `EventIdempotentHelperAdapter` 呼叫 `EventIdempotentLogRepository.insertIgnore(...)`，底層執行 MySQL `INSERT IGNORE INTO event_idempotent_log (...)`。
- **原子防重**：由複合主鍵 `(EVENT_TYPE, UNIQUE_ID)` 在資料庫層級保證唯一性，消除高併發下的 Check-Then-Act 競爭條件。
- **交易連動**：運行於外層消費者 `@Transactional` 中（`Propagation.REQUIRED`）。首次消費回傳影響筆數 `1`，若後續 SMTP 寄信拋出 `MailSendException`，會隨外層交易一同 rollback，確保 Kafka 重試能正常再次消費；重複消費則回傳 `0` 且不拋出例外、不污染交易。

---

### 2.4 `MailClientConfigEntity`（上游系統治理表）

- **資料表名稱**：`MAIL_CLIENT_CONFIG`
- **類別路徑**：`com.example.demo.infra.persistence.client.entity.MailClientConfigEntity`
- **對應 Repository**：`MailClientConfigRepository`
- **對應維護 API**：`/api/v1/mail-clients`（`MailClientConfigController`）
- **定位**：管理經申請審核通過的上游系統配額、核准最高優先級、聯絡窗口、直連 API Key 雜湊與緊急停權開關（Kill Switch），異動時自動清除 Redis 快取 `mail:client-policy:{appId}`。

#### 欄位規格

| Java 屬性 | DB 欄位名稱 | Java 型別 | DB 型別 | 約束 / 註解 | 說明 |
| --- | --- | --- | --- | --- | --- |
| `appId` | `APP_ID` | `String` | `VARCHAR(64)` | PK | 上游系統唯一識別碼（對應 `X-App-Id`） |
| `apiKeyHash` | `API_KEY_HASH` | `String` | `VARCHAR(128)` | NOT NULL | 強制配發直連 API Key 之 SHA-256 Hex 雜湊（不存明文） |
| `appName` | `APP_NAME` | `String` | `VARCHAR(100)` | NOT NULL | 系統顯示名稱 |
| `ownerEmail` | `OWNER_EMAIL` | `String` | `VARCHAR(150)` | NOT NULL | 負責團隊聯絡信箱 |
| `maxPriority` | `MAX_PRIORITY` | `MailPriority` | `VARCHAR(16)` | `@Enumerated(STRING)` | 核准最高優先級（`HIGH` / `NORMAL` / `BULK`） |
| `rateLimitMaxRequests` | `RATE_LIMIT_MAX_REQUESTS` | `Integer` | `INT` | Nullable | 專屬限流上限（`null` 回退全域預設） |
| `rateLimitWindowSeconds` | `RATE_LIMIT_WINDOW_SECONDS` | `Long` | `BIGINT` | Nullable | 專屬限流視窗秒數（`null` 回退全域預設） |
| `enabled` | `ENABLED` | `boolean` | `TINYINT(1)` | NOT NULL | 緊急開關（`false` 停權） |
| `createdAt` | `CREATED_AT` | `LocalDateTime` | `DATETIME` | `@CreatedDate` | 建立時間 |
| `updatedAt` | `UPDATED_AT` | `LocalDateTime` | `DATETIME` | `@LastModifiedDate` | 最後異動時間 |

---

## 3. Value Object 與狀態列舉

### `OutboxStatus`
路徑：`com.example.demo.infra.persistence.outbox.vo.OutboxStatus`

| Enum 名稱 | 數值 (`value`) | 資料庫儲存值 (`STRING`) | 所屬資料表 | 意義 |
| --- | --- | --- | --- | --- |
| `INITIAL` | `0` | `"INITIAL"` | `OUTBOX_MESSAGE` | 剛建立或發布失敗待重試 |
| `SENT` | `1` | `"SENT"` | `OUTBOX_MESSAGE_HISTORY` | 已成功取得 Kafka ACK 並完成歸檔 |
| `FAILED` | `2` | `"FAILED"` | `OUTBOX_MESSAGE_HISTORY` | 達最大重試次數（`MAX_RETRY = 5`）後放棄並歸檔 |

---

## 4. Schema 治理與環境策略

- **JPA Auditing**：透過 `CustomAuditorAware` 與 `@EntityListeners(AuditingEntityListener.class)` 自動維護 `OCCURRED_AT`、`ARCHIVED_AT`、`CREATED_DATE`。
- **開發環境（`application.properties`）**：`spring.jpa.hibernate.ddl-auto=update`，保留本機資料同時自動同步新增欄位。
- **正式環境（`application-prod.properties`）**：`spring.jpa.hibernate.ddl-auto=validate`，啟動時僅檢核 Schema 一致性，實際 DDL 變更統一由 [`init-schema.sql`](../../init-schema.sql) 或 Migration 工具（如 Flyway / Liquibase）控管。
