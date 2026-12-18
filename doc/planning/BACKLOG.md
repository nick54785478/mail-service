# Mail Module — Backlog & 演進規劃

本文件記錄 `send-mail-module`（Mail Module）後續的架構演進、技術債與功能擴充待辦清單。

---

## 待辦項目 (Backlog)

### 1. 模組化事件註冊 (`List<EventTopicBinding>`)
- **狀態**：`Planned`
- **優先級**：中（視規模觸發）
- **觸發條件**：系統事件種類成長至 **10 種以上**，或拆分多個業務子模組由多人並行開發時。
- **說明**：將目前集中於 `EventMessageConfiguration` 的手動 `put(...)` 註冊，改為透過 Spring 集合注入 `List<EventTopicBinding>` 彙整，同時保留零反射、Clean Architecture 與啟動期重複衝突檢核。
- **設計參考**：[`modular-event-registration-design.md`](./modular-event-registration-design.md)

### 2. 演進為獨立 `MailService` 微服務（補入 `Domain Layer`）
- **狀態**：`Planned`
- **優先級**：低（依業務需求觸發）
- **說明**：目前定位為功能型 Mail Module（`Interface` / `Application` / `Infrastructure`）。未來若需承載業務規則（例如：多租戶寄信策略、收件人黑名單、寄信配額/限流、信件生命週期狀態機、模板審核與版本管理），直接補入 `Domain Layer` 即可無痛升級，既有 Outbox / Kafka / 冪等 / 排程基礎設施全數沿用。
- **設計參考**：[`README.md`](../../README.md#module-positioning--microservice-evolution-模組定位與微服務演進)

### 3. 導入 Schema Migration 工具（Flyway / Liquibase）
- **狀態**：`Planned`
- **優先級**：中（正式環境上線前）
- **說明**：目前正式環境 `application-prod.properties` 已設為 `ddl-auto=validate` 並以 `init-schema.sql` 作為參考。上線前建議導入 Flyway 或 Liquibase 進行版本化資料庫遷移。
- **設計參考**：[`entity-design.md`](../architecture/entity-design.md#4-schema-治理與環境策略)

### 4. 全集團級限流與防雪崩機制（Rate Limiting & Resilience）
- **狀態**：`In Progress`（已完成第一、二道防線；待補 SMTP 熔斷背壓與 DLT 告警節流）
- **優先級**：高（升級為全集團共用服務前必做）
- **說明**：
  - [x] **第一道防線**：Redis + Lua Script 入口多維度限流（`X-App-Id` + 同收件人防刷，`HTTP 429` + `Retry-After`，支援 Fail-Open）。
  - [x] **第二道防線**：優先級 Topic 分流（`high` / `normal` / `bulk`）與上游系統治理表（`MAIL_CLIENT_CONFIG` + Redis 快取 + Kill Switch + 直連 API Key + Outbox 優先級排序）。
    - 詳細規格：[`priority-routing-and-client-governance-design.md`](./priority-routing-and-client-governance-design.md)
  - [ ] **第三道防線**：SMTP 出口限流、熔斷器與 Kafka Consumer `pause/resume` 背壓。
  - [ ] **第四道防線**：DLT 告警節流聚合與獨立告警通道（Webhook）。
  - [x] **P1 限流補強**：細分 `429-CLIENT-QUOTA` / `429-RECIPIENT-FLOOD` 錯誤碼與 `X-RateLimit-*` 標準 Header。
  - [x] **P3 非同步削峰**：批次寄信 API（`/api/v1/mail/batch`）與 Kafka 直連接入（`topic.mail.inbound.bulk`）。
- **設計參考**：[`rate-limiting-and-resilience-design.md`](./rate-limiting-and-resilience-design.md) · [`redis-rate-limiter-design.md`](../architecture/redis-rate-limiter-design.md) · [`rate-limit-handling-proposal.md`](./rate-limit-handling-proposal.md) · [`rate-limit-p1-design.md`](./rate-limit-p1-design.md) · [`rate-limit-p3-design.md`](./rate-limit-p3-design.md)

### 5. 可觀測性與 Prometheus / Micrometer 指標告警（P2）
- **狀態**：`Backlog`（待環境建置 Prometheus 後實作）
- **優先級**：低（依監控基礎設施就緒時程）
- **說明**：目前環境尚未建置 Prometheus，先保留設計規格；待監控系統上線後引入 `spring-boot-starter-actuator` + `micrometer-registry-prometheus`，補上 `mail_rate_limit_rejected_total`、`mail_priority_downgraded_total` 與 `mail_dlt_messages_total` 指標與告警規則。
- **設計參考**：[`rate-limit-p2-design.md`](./rate-limit-p2-design.md)

### 6. Spring Boot 4 大版本升級評估
- **狀態**：`Backlog`
- **優先級**：低
- **說明**：目前穩定運行於 **Spring Boot 3.5.3 + SpringDoc 2.8.9**。未來進入下一個大版本週期時，再評估升級至 Spring Boot 4（包含 Jackson 2 → Jackson 3 `tools.jackson.*`、SpringDoc 3.x 與 Spring Kafka 4 遷移）。

---

## 近期已完成 (Done)

- [x] **Event ↔ Topic 註冊強化**：回傳不可變 Map、`TopicProperties` 預設空 Map 防 NPE、缺漏設定 Fail-Fast、統一 `@Qualifier("eventTopicMapping")` 注入。
- [x] **Outbox 可靠投遞強化**：`EventPublisherAdapter` 同步等待 Kafka Broker ACK；`OutboxRelayApplicationService` 改為逐筆發送隔離單筆失敗。
- [x] **消費端原子冪等與命名修正**：更名為 `EventIdempotentHelperAdapter`，改以 `INSERT IGNORE` 依賴複合主鍵防併發競爭。
- [x] **REST API 驗證與 OpenAPI 相容性修正**：引入 `spring-boot-starter-validation`、新增 `GlobalRestExceptionHandler`，並將 `springdoc-openapi` 升級至 `2.8.9`。
- [x] **環境與文件同步**：統一 `mail-service` 資料庫名稱（含 `D:\桌面\中間件\mail-service\docker-compose.yml`）、同步 `init-schema.sql`、建立 `doc/` 系列設計文件。
