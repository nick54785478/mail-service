# Event-Driven Mail Module (`mail-service`)

本專案是一個高度解耦、支援異步事件驅動的企業級寄信模組，採用「高可靠投遞 + 分散式限流 + 優先級隔離 + 非同步削峰 + 冪等消費」架構，旨在解决各業務系統在寄送驗證碼、通知信、交易郵件及行銷電子報時常遇到的「發送延遲、郵件遺失、重複發送、系統串流暴衝、收件人被洗爆」等痛點。系統內建 Dual-Circuit Breaker (Fail-Open/Fail-Closed)、Transactional Outbox Pattern、Quartz 排程式補償、Redis 雙維度限流 (Client Quota + Recipient Flood)、高並發下 SKIP LOCKED 鎖定、消費端 `INSERT IGNORE` 冪等、以及可配置的 Priority-based Routing，確保企業郵件服務在面對高併發、突發異常及大流量衝擊時依然保持極高可靠性與一致性。

> 企業級共用郵件服務——提供高可靠、分級不塞車、不重複且具防暴衝保護的統一寄信中心。

---

## 一分鐘看懂：這個系統在解決什麼問題？（給非技術夥伴）

當公司有多個系統（會員中心、訂單系統、行銷系統、帳務系統）都要寄信給客戶時，如果各自直接寄信，常會遇到「行銷信塞爆郵件伺服器，導致客戶收不到驗證碼」、「系統出錯狂寄 100 封重複信給同一位用戶」或「網路瞬斷導致訂單通知憑空消失」等問題。

本系統就像一個**集中管理的智慧郵件總控中心**，提供五大保障：

| 常見痛點 | 本系統如何處理 | 帶來的業務價值 |
| --- | --- | --- |
| **驗證碼被行銷信卡住** | **分級專屬通道**：自動區分「急件（驗證碼）」、「一般（訂單）」與「大宗（行銷電子報）」三條車道，急件永遠優先插隊處理 | 就算行銷部同時寄 10 萬封促銷信，客戶收登入驗證碼依然秒到 |
| **系統異常導致漏信或重複寄信** | **先登記再派送 + 自動補寄 + 防重複檢查**：每封信都有唯一編號，寄失敗會自動重試，寄過的絕不重複寄出 | 確保重要通知「不漏信、不連環轟炸」 |
| **某個系統暴走把信箱寄爆** | **專屬通行證與額度控管 + 一鍵煞車**：每個系統須申請通行證與發信上限，並限制同一收件人短時間內最多收幾封；異常時維運可立即停權該系統 | 單一系統出包不會拖垮全公司寄信服務 |
| **電子報／帳單一次要寄數萬封** | **批次寄信與大流量專用入口**：支援一次打包寄送，或交由大流量緩衝通道依系統負荷平穩消化 | 大量寄信不卡頓、不影響日常營運 |
| **信件版面不一、寄失敗沒人知道** | **統一品牌信紙 + 異常自動通報**：所有信件自動套用公司統一外框；多次補寄仍失敗時自動通知維運團隊排查 | 維持品牌一致形象，異常即時有人介入 |

---

> 👇 **以下為工程與維運人員技術說明**

---

## 技術棧與核心能力

- **技術棧**：Java 17 · Spring Boot 3.5.3 · MySQL 8 · Redis 7 · Apache Kafka (KRaft) · Quartz Scheduler · Thymeleaf · SpringDoc OpenAPI 2.8.9

- **可靠投遞與補償（Transactional Outbox + Quartz）**：寫入 `OUTBOX_MESSAGE` 並以 Quartz 排程搭配 MySQL `FOR UPDATE SKIP LOCKED` 優先級插隊轉發，送出後自動封存至 `OUTBOX_MESSAGE_HISTORY`。
- **分散式入口限流與語意 429（P1）**：Redis + 原子 Lua Script 實作「系統配額 + 同收件人防刷」雙維度限流，回傳 `429-CLIENT-QUOTA` / `429-RECIPIENT-FLOOD` 與 `Retry-After` / `X-RateLimit-*` 標準 Header，支援 Fail-Open。
- **優先級分流與上游系統治理**：`MAIL_CLIENT_CONFIG` 治理表統一控管 `X-App-Id`、SHA-256 直連 `X-Api-Key`、`maxPriority` 超權自動降級、Kill Switch 一鍵停權與 Redis Cache-Aside 快取（含 `__NOT_FOUND__` 空值防穿透與隨機 Jitter）；透過 `HIGH` / `NORMAL` / `BULK` 三通道隔離避免批次信阻塞驗證碼。
- **非同步削峰接入（P3）**：
  - **P3-A 批次寄信 API (`POST /api/v1/mail/batch`)**：單次最多 100 筆、單一交易寫入 Outbox、最高優先級鎖定 `NORMAL`。
  - **P3-B Kafka 事件直連 (`topic.mail.inbound.bulk`)**：供同叢集萬級大流量上游直推，以 `concurrency=1` + `max.poll.records=20` 實現 Pull-based 背壓，完全不撞 HTTP 429。
- **消費端冪等與死信告警**：資料庫複合主鍵 `INSERT IGNORE` 原子防重、指數退避重試與 DLT 死信自動寄送告警信。
- **統一信紙外框**：透過 Thymeleaf `base_layout.html` 自動裝飾所有寄出郵件。

---

## Module Positioning & Microservice Evolution (模組定位與微服務演進)

本專案目前的定位為 **Mail Module（功能型寄信模組）**，專注於解決「可靠投遞、非同步解耦、限流治理、冪等消費與失敗補償」等技術核心，因此目前分層僅包含 `iface`（Presentation）、`application`、`infra`（Infrastructure）與 `config`。

**未來若需升級為獨立的 `MailService` 微服務，只需補入 `Domain Layer` 即可無痛演進：**

```text
目前 (Mail Module)                 升級後 (MailService Microservice)
─────────────────────────          ──────────────────────────────────
Presentation (iface/)              Presentation (iface/)
    ↓                                  ↓
Application (application/)         Application (application/) — 用例編排
    ↓                                  ↓
(透過 Ports 呼叫)                  Domain (domain/)  ← ★ 僅需新增此層
    ↓                              (Aggregate / VO / 黑名單 / 配額 / 模板審核)
Infrastructure (infra/)                ↓
                                   Infrastructure (infra/) — 既有 Outbox / Kafka / Redis / SMTP Adapter 全數沿用
```

- **無需重寫基礎設施**：既有的 Outbox Pattern、優先級 Kafka 通道、Redis 限流快取、消費端冪等、Quartz 排程與 Ports & Adapters 設計皆可直接沿用。
- **核心業務自然收斂**：未來擴充複雜商業規則時直接封裝於 `domain/`，由既有 `ApplicationService` 協調即可。

---

## Architecture Overview（六角形架構與模組結構）

```text
src/main/java/com/example/demo/
├── iface/                                  # Presentation Layer (Inbound Adapters)
│   ├── rest/                               # SendMailController, MailClientConfigController
│   ├── resource/in/ & out/                 # 純資料載體 (Request / Response Resource)
│   ├── assembler/                          # MailResourceAssembler, MailClientResourceAssembler
│   ├── event/                              # MailSendRequestedEventHandler, BulkInboundMailEventHandler, MailDltEventHandler
│   ├── scheduler/                          # OutboxRelayJob (Quartz)
│   └── exception/                          # GlobalRestExceptionHandler, GlobalKafkaExceptionHandler
│
├── application/                            # Application Layer (Use Cases & Ports)
│   ├── service/                            # MailApplicationService, OutboxRelayApplicationService, MailClientConfigApplicationService
│   ├── port/                               # EventTopicResolverPort, EventPublisherPort, OutboxManagerPort, OutboxRelayPort,
│   │                                       # EventIdempotentHelperPort, MailSenderPort, MailTemplateGeneratorPort,
│   │                                       # MailRateLimiterPort, MailClientManagerPort, MailClientPolicyResolverPort, SecretEncoderPort
│   └── shared/                             # command/, dto/, event/ (BaseEvent, MailSendRequestedEvent, BulkMailInboundEvent), vo/, exception/
│
├── infra/                                  # Infrastructure Layer (Outbound Adapters)
│   ├── adapter/                            # 實作 application/port/ 的所有 Adapter (Redis Lua 限流、政策快取、SHA-256、Outbox、Kafka、SMTP)
│   ├── persistence/                        # outbox/, client/, idempotency/ (Entity + Spring Data JPA Repository)
│   ├── event/                              # EventJsonCodec, BaseEventMixIn
│   └── scheduler/                          # ScheduleRegisterFactory, JobScheduledRegistration
│
└── config/                                 # Configuration Layer (The Dirtiest Layer)
    ├── config/                             # EventMessageConfiguration, KafkaConfiguration, WebMvcConfiguration, OpenApiConfiguration, ...
    ├── properties/                         # TopicProperties, MailRateLimitProperties, MailClientPolicyProperties, MailAdminProperties
    ├── interceptor/                        # AdminApiKeyInterceptor (X-Admin-Key)
    └── init/                               # MailClientDataInitializer (開發環境範例資料初始化)
```

---

## 核心端到端流程 (End-to-End Flow)

```mermaid
flowchart LR
    subgraph Inbound["上游接入方式"]
        A1["單筆 API (P1)<br/>POST /api/v1/mail"]
        A2["批次 API (P3-A)<br/>POST /api/v1/mail/batch"]
        A3["Kafka 直連 (P3-B)<br/>topic.mail.inbound.bulk"]
    end

    subgraph Guard["治理與限流防線"]
        G1["政策快取與驗證<br/>(API Key + Kill Switch + maxPriority)"]
        G2["Redis Lua 限流<br/>(429-CLIENT-QUOTA / FLOOD)"]
    end

    subgraph OutboxFlow["Outbox 優先級轉發"]
        DB[("OUTBOX_MESSAGE<br/>ORDER BY PRIORITY, OCCURRED_AT")]
        Q["Quartz Relay<br/>SKIP LOCKED"]
        KH["topic.send-mail.high (c=5)"]
        KN["topic.send-mail.normal (c=3)"]
        KB["topic.send-mail.bulk (c=1)"]
    end

    subgraph Consumer["消費與寄送"]
        C1["MailSendRequestedEventHandler"]
        C2["BulkInboundMailEventHandler<br/>(c=1, max.poll.records=20)"]
        IDEMP[("EVENT_IDEMPOTENT_LOG<br/>INSERT IGNORE")]
        SMTP["Thymeleaf Layout + SMTP"]
        DLT["*.DLT → 維運告警信"]
    end

    A1 --> G1 --> G2 --> DB
    A2 --> G1
    DB --> Q
    Q --> KH & KN & KB
    KH & KN & KB --> C1 --> IDEMP --> SMTP
    A3 --> C2 --> IDEMP
    C1 & C2 -.失敗/格式錯誤.-> DLT
```

---

## 主要 API 端點總覽

| Method & Path | 驗證 Header | 用途 |
| --- | --- | --- |
| `POST /api/v1/mail` | `X-App-Id`, `X-Api-Key` | 單筆非同步寄信（支援 `HIGH` / `NORMAL` / `BULK` 與 P1 429 語意錯誤碼） |
| `POST /api/v1/mail/batch` | `X-App-Id`, `X-Api-Key` | P3-A 批次非同步寄信（單次 1～100 筆，最高優先級鎖定 `NORMAL`） |
| `GET / POST / PUT / DELETE /api/v1/mail-clients` | `X-Admin-Key` | 管理上游系統配額、權限上限與 Kill Switch（變更自動清快取） |
| `POST /api/v1/mail-clients/{appId}/rotate-key` | `X-Admin-Key` | 輪換並回傳新的一次性明文 `X-Api-Key` |
| `GET /swagger-ui/index.html` | 無 | OpenAPI / Swagger 互動式介面（支援於 `Authorize` 輸入 `X-Admin-Key`） |

---

## 快速啟動與測試 (Quick Start & Testing)

### 1. 啟動基礎設施（MySQL / Redis / Kafka / Mailpit）
```powershell
docker compose up -d
```
- Mailpit 測試信箱 Web UI：`http://localhost:8025`
- Swagger UI：`http://localhost:8080/swagger-ui/index.html`

### 2. 啟動應用程式
```powershell
# 開發環境（預設啟用範例系統初始化，預設 X-Admin-Key 為 mail-admin-dev-key）
.\mvnw.cmd spring-boot:run

# 正式環境（啟用 ddl-auto=validate、strict-mode=true、關閉範例初始化）
.\mvnw.cmd spring-boot:run -Dspring-boot.run.profiles=prod
```

### 3. 執行測試
```powershell
# 執行全部純單元測試（不需外部中介軟體）
.\mvnw.cmd test '-Dtest=*Test,!*IntegrationTest'

# 執行 P1 限流端到端整合測試（需啟動 MySQL / Redis）
.\mvnw.cmd test '-Dtest=MailRateLimitP1IntegrationTest'

# 執行 P3 批次與 Kafka 直連 E2E 整合測試（需啟動 MySQL / Redis / Kafka / Mailpit）
.\mvnw.cmd test '-Dtest=MailBatchAndBulkInboundE2EIntegrationTest'
```

---

## 技術文件導覽索引 (`doc/`)

完整設計、接入指南、架構決策與測試文件已依職責收錄於 **[技術文件總覽 (`doc/README.md`)](./doc/README.md)**：

| 分類 | 文件 | 說明 |
| --- | --- | --- |
| **系統架構 (`architecture/`)** | [Mail Service 系統設計](./doc/architecture/mail-service-design.md) · [Entity & Schema](./doc/architecture/entity-design.md) | 整體六角架構、3 張核心資料表與 `SKIP LOCKED` / `INSERT IGNORE` 機制 |
| | [Event ↔ Topic 註冊](./doc/architecture/event-topic-registration-design.md) · [信紙外框與模板渲染](./doc/architecture/mail-template-and-layout-design.md) | 零反射事件註冊、`base_layout.html` 外框裝飾與降級策略 |
| | [Redis 分散式限流](./doc/architecture/redis-rate-limiter-design.md) · [上游策略快取](./doc/architecture/client-policy-cache-design.md) | Redis Lua 雙維度限流、Cache-Aside 與 `__NOT_FOUND__` 空值防穿透 |
| | [分優先級寄信流程](./doc/architecture/priority-mail-flow-design.md) · [Outbox 優先級插隊轉發](./doc/architecture/outbox-priority-relay-design.md) | 三通道隔離、Outbox 複合索引插隊原理與高併發注意事項 |
| **外部接入與操作 (`operations/`)** | [外部微服務接入指南（P1）](./doc/operations/rate-limit-p1-client-guide.md) | 憑證配置、429 子錯誤碼處理矩陣、`RestClient` 與 `@RetryableTopic` 範例 |
| | [外部微服務接入指南（P3）](./doc/operations/rate-limit-p3-client-guide.md) | P3-A 批次 API 分片呼叫、P3-B Kafka Producer 配置、ACL 與冪等鍵設計 |
| **架構決策 (`adr/`)** | [ADR-001](./doc/adr/adr-001-remove-db-distributed-lock.md) · [ADR-002](./doc/adr/adr-002-redis-lua-over-redisson-rate-limiter.md) · [ADR-003](./doc/adr/adr-003-mandatory-api-key-with-sha256-direct-auth.md) | 廢棄 DB 分散式鎖、選用 Redis Lua 而非 Redisson、強制直連 API Key (SHA-256) |
| **演進規劃 (`planning/`)** | [Backlog](./doc/planning/BACKLOG.md) · [P1](./doc/planning/rate-limit-p1-design.md) · [P2](./doc/planning/rate-limit-p2-design.md) · [P3](./doc/planning/rate-limit-p3-design.md) | 專案演進待辦、限流補強分階段設計與 [防雪崩總藍圖](./doc/planning/rate-limiting-and-resilience-design.md) |
| | [上游治理設計](./doc/planning/priority-routing-and-client-governance-design.md) · [429 應對建議書](./doc/planning/rate-limit-handling-proposal.md) · [Redis Sentinel 指南](./doc/planning/redis-sentinel-ha-guide.md) · [模組化事件註冊](./doc/planning/modular-event-registration-design.md) | 治理表設計、非同步呼叫端退避建議、Redis 高可用與未來擴充參考 |
| **測試情境 (`testing/`)** | [API Key 測試](./doc/testing/mail-client-api-key-test-scenarios.md) · [優先級控制測試](./doc/testing/priority-mail-control-test-scenarios.md) · [P1 測試](./doc/testing/rate-limit-p1-test-scenarios.md) · [P3 E2E 測試](./doc/testing/rate-limit-p3-test-scenarios.md) | 單元測試、整合測試、E2E 驗證腳本與 PowerShell 操作範例 |
