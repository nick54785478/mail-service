# Mail Service 系統設計文件

> **專案名稱**：`mail-service`（工作目錄：`send-mail-module`）  
> **架構風格**：Hexagonal Architecture（六角架構 / Ports & Adapters）+ Transactional Outbox Pattern  
> **技術棧**：Java 17 · Spring Boot 3.5.3 · Spring Data JPA (MySQL 8) · Spring Data Redis (Redis 7) · Apache Kafka (KRaft) · Quartz Scheduler · Thymeleaf · Spring Mail · SpringDoc OpenAPI

---

## 1. 服務概述 (Service Overview)

`mail-service` 是一個**事件驅動（Event-Driven）的獨立郵件發送微服務**，負責承接外部或內部系統的寄信請求，透過 **Transactional Outbox Pattern**、**Kafka 非同步消費**、**消費端冪等控制（Idempotency）** 以及 **Dead Letter Topic (DLT) 告警機制**，確保在高併發或下游 SMTP / Broker 短暫異常情境下，仍能達成郵件投遞的**最終一致性（Eventual Consistency）**。

### 核心能力
- **非同步解耦寄信**：API 僅負責將事件持久化至 Outbox 表即快速回應，實際寄信由背景排程與 Kafka 消費者完成。
- **可靠投遞與補償重試**：透過 Quartz 排程 + `FOR UPDATE SKIP LOCKED` 批次掃描未發送事件，支援多節點水平擴展不重複發送。
- **主表輕量化封存（Archive-after-publish）**：發送成功（`SENT`）或超過重試上限（`FAILED`）的 Outbox 紀錄會立即歸檔至歷史表並從主表刪除。
- **消費端冪等保護**：透過資料庫複合主鍵紀錄已消費事件，避免 Kafka At-Least-Once 投遞造成重複寄信。
- **失敗退避與死信告警**：消費失敗時依指數退避重試，最終失敗轉入 `.DLT` 並自動寄出系統告警信件給管理員。
- **統一信件版型渲染**：整合 Thymeleaf，自動以共用的 `base_layout.html` 包裝信件內文。

---

## 2. 系統架構設計 (Architecture Design)

本服務採用 **Hexagonal Architecture（Clean Architecture）**，嚴格遵守**依賴反轉原則（Dependency Inversion Principle）**：所有依賴方向皆由外向內（`iface` / `infra` / `config` → `application`），確保核心應用層不依賴 Kafka、JPA、Quartz、Jackson 或 JavaMail 等外部框架細節。

### 2.1 分層架構圖

```mermaid
flowchart TB
    subgraph Iface["Interface Layer (iface)"]
        REST["SendMailController<br/>(POST /api/v1/mail)"]
        KAFKA_IN["MailSendRequestedEventHandler<br/>(@KafkaListener)"]
        DLT_IN["MailDltEventHandler<br/>(@KafkaListener .DLT)"]
        JOB_OUTBOX["OutboxRelayJob<br/>(Quartz, 每 5 秒)"]
    end

    subgraph App["Application Layer (application)"]
        MAIL_SVC["MailApplicationService"]
        RELAY_SVC["OutboxRelayApplicationService"]
        PORTS["Ports (8 Interfaces)<br/>MailSenderPort / OutboxManagerPort / OutboxRelayPort<br/>EventPublisherPort / EventTopicResolverPort<br/>EventIdempotentHelperPort / MailTemplateGeneratorPort<br/>MailRateLimiterPort"]
        SHARED["Shared Models (Java Records)<br/>BaseEvent / MailSendRequestedEvent<br/>Commands / OutboxRelayTask / Exceptions"]
    end

    subgraph Infra["Infrastructure Layer (infra)"]
        ADAPTERS["Adapters (8 Implementations)"]
        CODEC["EventJsonCodec + BaseEventMixIn"]
        JPA["JPA Repositories & Entities<br/>(Outbox / History / Idempotent)"]
        SCHED["ScheduleRegisterFactory &<br/>AutowiringSpringBeanJobFactory"]
    end

    subgraph External["External Systems"]
        MYSQL[(MySQL 8)]
        KAFKA[(Apache Kafka)]
        SMTP[(SMTP / Mailpit)]
    end

    REST --> MAIL_SVC
    KAFKA_IN --> MAIL_SVC
    KAFKA_IN --> PORTS
    DLT_IN --> MAIL_SVC
    JOB_OUTBOX --> RELAY_SVC

    MAIL_SVC --> PORTS
    RELAY_SVC --> PORTS
    ADAPTERS -.implements.-> PORTS
    ADAPTERS --> CODEC
    ADAPTERS --> JPA

    JPA --> MYSQL
    ADAPTERS --> KAFKA
    ADAPTERS --> SMTP
```

### 2.2 套件結構與職責

| 套件路徑 (`com.example.demo.*`) | 所屬分層 | 職責說明 |
| --- | --- | --- |
| `iface.rest` / `iface.resource.*` / `iface.assembler` | Interface (Driving) | REST API 控制器（含 OpenAPI 標註）、請求/回應 Resource (`in/` 與 `out/`) 與防腐層 Assembler |
| `iface.event` / `iface.exception` | Interface (Driving) | Kafka 消費者監聽器（主事件、DLT 告警）、REST 驗證錯誤處理 (`GlobalRestExceptionHandler`) 與全域消費錯誤紀錄 |
| `iface.scheduler` | Interface (Driving) | Quartz 排程任務入口（`OutboxRelayJob`） |
| `application.service` | Application Core | 用例編排與交易邊界控制（`MailApplicationService`、`OutboxRelayApplicationService`） |
| `application.port` | Application Core | 定義對外基礎設施的抽象介面（Driven Ports） |
| `application.shared.*` | Application Core | 純 Java `record` 定義的 Command、Event、DTO 與應用層例外 `MailSendException` |
| `infra.adapter` | Infrastructure (Driven) | 各 Port 的具體框架實作（Kafka、JPA、JavaMail、Thymeleaf） |
| `infra.event.*` | Infrastructure | `EventJsonCodec` 與 `BaseEventMixIn`，隔離 Jackson 多型序列化設定 |
| `infra.persistence.*` | Infrastructure | Outbox、Idempotent 之 JPA Entity 與 Repository |
| `infra.schedule.*` | Infrastructure | Quartz Job 註冊工廠與 Spring 依賴注入橋接 |
| `config.*` | Configuration | Spring Boot 配置（Kafka 重試與 DLT、事件與 Topic 顯式映射、Quartz 排程初始化） |

### 2.3 Ports & Adapters 對照表

| Port 介面 (`application.port`) | Adapter 實作 (`infra.adapter`) | 底層技術 / 職責 |
| --- | --- | --- |
| `EventTopicResolverPort` | `EventTopicResolverAdapter` | 依據 `EventMessageConfiguration` 映射表，將 `BaseEvent` 解析為目標 Topic |
| `OutboxManagerPort` | `OutboxManagerAdapter` | 序列化事件並建立 `OUTBOX_MESSAGE` 紀錄（初始狀態 `INITIAL`） |
| `OutboxRelayPort` | `OutboxRelayAdapter` | 使用 `SKIP LOCKED` 撈取待發送任務、更新重試次數、歸檔至歷史表並清除主表 |
| `EventPublisherPort` | `EventPublisherAdapter` | 透過 `KafkaTemplate` 執行事件發布並同步等待 Broker ACK（逾時 10 秒） |
| `EventIdempotentHelperPort` | `EventIdempotentHelperAdapter` | 透過 `INSERT IGNORE` 依賴複合主鍵原子寫入 `EVENT_IDEMPOTENT_LOG`，防止重複消費 |
| `MailSenderPort` | `MailSenderAdapter` | 透過 `JavaMailSender` 寄送 HTML 信件與附件，將框架例外轉為 `MailSendException` |
| `MailTemplateGeneratorPort` | `MailTemplateGeneratorAdapter` | 使用 Thymeleaf 渲染 HTML 模板並支援多語系資源讀取 |
| `MailRateLimiterPort` | `RedisMailRateLimiterAdapter` | 透過 Redis + Lua Script 執行來源系統 (`X-App-Id`) 與同收件人防刷雙維度原子限流 |

---

## 3. 核心業務流程 (Core Flows)

### 3.1 完整端到端發信流程 (End-to-End Flow)

```mermaid
sequenceDiagram
    autonumber
    participant Client
    participant Controller as SendMailController
    participant MailSvc as MailApplicationService
    participant DB as MySQL (Outbox / History / Idempotent)
    participant RelayJob as OutboxRelayJob (Quartz)
    participant RelaySvc as OutboxRelayApplicationService
    participant Kafka as Apache Kafka
    participant Handler as MailSendRequestedEventHandler
    participant SMTP as SMTP Server (Mailpit)

    %% 階段一：接收請求寫入 Outbox
    Client->>Controller: POST /api/v1/mail
    Controller->>MailSvc: publishSentMailEvent(PublishAndSendMailCommand)
    MailSvc->>MailSvc: 建立 MailSendRequestedEvent (產生 UUID)
    MailSvc->>MailSvc: EventTopicResolverPort 解析 Topic
    MailSvc->>DB: 寫入 OUTBOX_MESSAGE (status=INITIAL)
    Controller-->>Client: 200 OK ("寄信成功!")

    %% 階段二：Outbox 排程轉發
    loop 每 5 秒觸發 (0/5 * * * * ?)
        RelayJob->>RelaySvc: processOutboxRelay(maxRetry=5, delay=2000ms)
        RelaySvc->>DB: SELECT ... FOR UPDATE SKIP LOCKED (Top 500, >2s)
        alt 超過 maxRetry
            RelaySvc->>DB: 標記 FAILED 搬移至 OUTBOX_MESSAGE_HISTORY 並刪除主表
        else 正常發送（逐筆隔離）
            RelaySvc->>Kafka: EventPublisherPort.publish(command) + 等待 Broker ACK
            alt 發布成功
                RelaySvc->>DB: 標記 SENT 搬移至 OUTBOX_MESSAGE_HISTORY 並刪除主表
            else 發布失敗
                RelaySvc->>DB: retryCount++ (僅該筆留存主表待下次補償)
            end
        end
    end

    %% 階段三：消費與寄信
    Kafka->>Handler: 推送 topic.send-mail 訊息
    Handler->>Handler: EventJsonCodec 反序列化為 MailSendRequestedEvent
    Handler->>DB: EventIdempotentHelperPort 檢查/寫入 EVENT_IDEMPOTENT_LOG
    alt 已消費過
        Handler-->>Kafka: 忽略重複事件 (Ack)
    else 首次消費
        Handler->>MailSvc: sendMail(SendMailCommand)
        MailSvc->>MailSvc: Thymeleaf 套用 base_layout.html
        MailSvc->>SMTP: JavaMailSender 發送郵件
        Handler-->>Kafka: 消費成功 (AckMode.RECORD)
    end
```

### 3.2 Outbox 狀態機與補償策略

`OutboxRelayApplicationService` 配合 `OutboxMessageRepository` 的 `@Lock(LockModeType.PESSIMISTIC_WRITE)` 與 `@QueryHint(name = "jakarta.persistence.lock.timeout", value = "-2")`（對應 MySQL `FOR UPDATE SKIP LOCKED`），確保多節點併發撈取時不會互相阻塞或重複處理同一筆事件。

```mermaid
stateDiagram-v2
    state "主表 OUTBOX_MESSAGE" as Main {
        [*] --> INITIAL : API 請求寫入
        INITIAL --> INITIAL : Kafka 發布失敗 (retryCount++)
    }
    state "歷史表 OUTBOX_MESSAGE_HISTORY" as History {
        SENT
        FAILED
    }
    INITIAL --> SENT : 批次發布成功 (歸檔並從主表刪除)
    INITIAL --> FAILED : retryCount >= 5 (歸檔並從主表刪除)
```

- **延遲撈取（`DELAY_MILLIS = 2000L`）**：只撈取 `occurredAt < now - 2s` 的紀錄，避免讀取到尚未完全提交或正處於邊界狀態的交易紀錄。
- **單次批次上限**：每次最多撈取 500 筆（`findTop500...`），控制單次交易時間與記憶體佔用。

### 3.3 Kafka 消費重試與 DLT 告警機制

由 `KafkaConfiguration` 統一配置 `DefaultErrorHandler`：
- **Ack 模式**：`AckMode.RECORD`（每筆消費成功即提交 Offset）。
- **重試策略**：指數退避（`ExponentialBackOffWithMaxRetries`）：
  - 總嘗試次數：`MAX_ATTEMPTS = 5`（初次消費 + 4 次重試）
  - 初始間隔：`1000ms`，倍數：`2.0`，最大間隔：`30000ms`
- **不可重試例外**：`IllegalArgumentException`、`DeserializationException` 會直接跳過重試進入 DLT。
- **死信路由與告警**：
  1. 重試耗盡後由 `DeadLetterPublishingRecoverer` 呼叫 `GlobalKafkaExceptionHandler` 記錄錯誤，並轉發至 `<original-topic>.DLT`（即 `topic.send-mail.DLT`）。
  2. `MailDltEventHandler` 監聽 `topic.send-mail.DLT`，將原始 Topic、例外訊息與 Payload 渲染至 `email/dlt_alert.html`，**繞過 Outbox** 直接呼叫 `MailApplicationService.sendMail(...)` 寄出告警信給 `messaging.dlt.alert-email` 設定的管理員信箱。

---

## 4. 資料模型與資料庫設計 (Data Model & Schema)

本服務使用 MySQL 8，由以下 3 張核心資料表支撐 Outbox 與冪等機制。完整的 ER 圖、欄位規格、索引與併發鎖細節請參閱獨立文件 👉 **[Entity & Schema 設計文件 (`entity-design.md`)](./entity-design.md)**。

| 資料表 | 對應 Entity | 核心職責 |
| --- | --- | --- |
| `OUTBOX_MESSAGE` | `OutboxMessage` | 暫存待發送事件，含複合索引 `idx_status_occurred_at` 與 `SKIP LOCKED` 併發控制 |
| `OUTBOX_MESSAGE_HISTORY` | `OutboxMessageHistory` | 封存已成功（`SENT`）或放棄（`FAILED`）之歷史事件，維持主表輕量 |
| `EVENT_IDEMPOTENT_LOG` | `EventIdempotentLog` | 複合主鍵 `(EVENT_TYPE, UNIQUE_ID)` + `INSERT IGNORE` 原子防重複消費 |

---

## 5. 介面契約與事件規格 (API & Event Contracts)

### 5.1 REST API
- **OpenAPI / Swagger UI**：啟動後可透過 `http://localhost:8080/swagger-ui.html` 檢視互動式文件。
- **非同步處理**：`SendMailController` 採用 Reactor `Mono.fromCallable(...)` 搭配 `Schedulers.boundedElastic()`，避免阻塞呼叫端執行緒。

#### `POST /api/v1/mail` — 發送非同步郵件
- 支援 Jakarta Validation（`@Valid`）：`email` 必填且需符合 Email 格式、`subject` 與 `content` 不可為空；驗證失敗由 `GlobalRestExceptionHandler` 回傳 `400 Bad Request`。
- 支援 Redis 分散式限流：可傳入選填 Header `X-App-Id`（預設 `default`），針對來源系統與收件人分別檢核配額；超限由 `GlobalRestExceptionHandler` 回傳 `429 Too Many Requests` 並附帶 `Retry-After` Header。

**Request Body (`PublishAndSendMailResource`)：**
```json
{
  "email": "user@example.com",
  "subject": "這是一封系統通知信",
  "content": "<p>您好，感謝您的註冊。</p>",
  "targetId": "ORDER-20261201-001"
}
```

**Response (`200 OK`, `MailSentResource`)：**
```json
{
  "code": "200",
  "message": "寄信成功!"
}
```

### 5.2 Kafka Topic 與事件格式

| 用途 | 設定屬性 | 預設值 |
| --- | --- | --- |
| 寄信事件 Topic | `messaging.topics.send-mail` | `topic.send-mail` |
| 寄信事件 Consumer Group | `messaging.consumer-group.send-mail` | `group.send-mail` |
| 死信佇列 Topic | `messaging.topics.send-mail.dlt` | `topic.send-mail.DLT` |
| 死信佇列 Consumer Group | `messaging.consumer-group.send-mail.dlt` | `group.send-mail.DLT` |

#### 事件序列化規範 (`EventJsonCodec`)
- 領域/應用事件（如 `MailSendRequestedEvent`）為純 Java `record`，實作 `BaseEvent` 介面，不帶任何 Jackson 或 Lombok 標註。
- 透過 `infra.event.mixin.BaseEventMixIn` 掛載多型識別屬性 `type`，並由 `EventMessageConfiguration` 顯式註冊事件子類與 Topic 映射；反序列化端停用 `FAIL_ON_UNKNOWN_PROPERTIES` 以安全忽略 `type` 欄位。詳細機制與擴充方式請參閱 👉 **[Event ↔ Topic 註冊與路由設計文件 (`event-topic-registration-design.md`)](./event-topic-registration-design.md)**。

**JSON Payload 範例：**
```json
{
  "type": "MailSendRequestedEvent",
  "email": "user@example.com",
  "subject": "這是一封系統通知信",
  "content": "<p>您好，感謝您的註冊。</p>",
  "targetId": "ORDER-20261201-001",
  "outboxMessageUuid": "550e8400-e29b-41d4-a716-446655440000"
}
```

### 5.3 HTML 郵件模板 (`src/main/resources/email/`)
- `base_layout.html`：所有信件共用的外框版型，`MailApplicationService.sendMail(...)` 會自動將內文注入 `bodyContent` 變數中。
- `dlt_alert.html`：DLT 死信告警內容模板，接收 `originalTopic`、`exceptionMessage`、`payload`。
- `email-template.html`：通用業務信件範本。
- 設計動機、渲染管線與上游撰寫規範詳見 👉 **[郵件信紙外框與模板渲染設計文件 (`mail-template-and-layout-design.md`)](./mail-template-and-layout-design.md)**。

---

## 6. 排程任務設計 (Scheduled Jobs)

排程於系統啟動時透過 `JobScheduledRegistration`（`@PostConstruct`）交由 `ScheduleRegisterFactory` 統一註冊，並透過 `AutowiringSpringBeanJobFactory` 支援 Spring Bean 注入。

| Job 類別 | JobName / Group | Cron 表達式 | 執行頻率 | 併發控制與職責 |
| --- | --- | --- | --- | --- |
| `OutboxRelayJob` | `OutboxRelayJob` / `OutboxRelayGroup` | `0/5 * * * * ?` | 每 5 秒 | `@DisallowConcurrentExecution` + DB `SKIP LOCKED`；掃描並批次轉發 Outbox 事件（`MAX_RETRY=5`, `DELAY=2s`） |

---

## 7. 本地開發與基礎設施環境

實際執行環境的 `docker-compose.yml` 位於 `D:\桌面\中間件\mail-service\docker-compose.yml`（專案根目錄的 `docker-compose.yml` 為同步參考檔），可一鍵啟動完整本地依賴環境：

| 服務名稱 | Image | 本機 Port | 用途 |
| --- | --- | --- | --- |
| `mysql` | `mysql:8.0` | `3306` | 資料庫（`mail-service`，root / root） |
| `mailpit` | `axllent/mailpit` | `1025` (SMTP) / `8025` (Web UI) | 本地測試 SMTP 伺服器與收信檢視介面 |
| `kafka` | `confluentinc/cp-kafka:7.5.1` | `9092` | Kafka Broker（KRaft 模式，免 Zookeeper） |
| `kafka-ui` | `provectuslabs/kafka-ui:latest` | `8028` | Kafka Topic / Message 視覺化管理介面 |
| `redis` | `redis:7-alpine` | `6379` | 分散式限流、告警節流與快取 / 分散式鎖 |

### Profile 與 Schema 管理
- **預設開發環境 (`application.properties`)**：`spring.jpa.hibernate.ddl-auto=update`，避免重啟清空既有資料。
- **正式環境 (`application-prod.properties`)**：啟用 `--spring.profiles.active=prod` 後切換為 `ddl-auto=validate` 並調降 Kafka 日誌層級，Schema 結構以 `init-schema.sql` 或 Migration 工具管理。

---

## 8. 近期架構強化紀錄 (Completed Improvements)

以下為已完成修正並驗證之系統強化項目：

1. **DB 名稱與 `docker-compose.yml` 同步**：將 `D:\桌面\中間件\mail-service\docker-compose.yml` 與專案參考檔之 `MYSQL_DATABASE` 統一為 `mail-service`。
2. **`init-schema.sql` 同步現行 Entity**：補齊 `OUTBOX_MESSAGE`（含複合索引 `idx_status_occurred_at`）與 `OUTBOX_MESSAGE_HISTORY`，並將 `EVENT_IDEMPOTENT_LOG` 欄位對齊為 `UNIQUE_ID`。
3. **分環境 DDL 策略**：開發環境改為 `ddl-auto=update`，新增 `application-prod.properties` 採用 `ddl-auto=validate`。
4. **Outbox 可靠發布與失敗隔離**：`EventPublisherAdapter` 改為同步等待 Kafka Broker ACK（10 秒逾時）；`OutboxRelayApplicationService` 改為逐筆發布並隔離單筆失敗，避免整批重試造成重複投遞。
5. **原子級消費冪等與類別命名修正**：將 `EventIdemponentHelperAdapter` 更名為 `EventIdempotentHelperAdapter`，改用 `INSERT IGNORE` 依賴資料庫複合主鍵防併發競爭，且不影響外層交易於寄信失敗時 rollback。
6. **REST API 參數驗證**：引入 `spring-boot-starter-validation`，於 `PublishAndSendMailResource` 與 `SendMailController` 加上 `@Valid` / `@NotBlank` / `@Email`，並新增 `GlobalRestExceptionHandler` 回傳標準 `400 Bad Request`。
7. **清理冗餘程式碼與修正測試**：移除未使用的 `modelmapper` 依賴、`BaseDataTransformer` 與 `replace_imports.py`，並修正 `MailDltIntegrationTest` 的模擬例外型別為 `MailSendException`。
