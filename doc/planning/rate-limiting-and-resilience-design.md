# 全集團級 Mail Service — 限流與防雪崩設計文件

> **適用情境**：當 `send-mail-module` 升級為全集團共用的 `MailService` 微服務，承載多系統（高併發驗證碼、交易通知、批次行銷報表）同時發信需求時。  
> **關聯文件**：[`mail-service-design.md`](../architecture/mail-service-design.md) · [`BACKLOG.md`](./BACKLOG.md)

---

## 1. 現況風險分析 (Risk Assessment)

現行模組雖具備 Outbox 批次節流（每 5 秒最多 500 筆 / 節點）與 Kafka 重試機制，但在**全集團共用**場景下仍存在四個顯著風險：

| 風險點 | 現行行為 | 全集團高併發下可能後果 |
| --- | --- | --- |
| **API 入口無限流** | `SendMailController` 直接寫入 MySQL `OUTBOX_MESSAGE` | 單一上游系統異常迴圈或大量批次請求，會直接耗盡 MySQL IOPS 與 HikariCP 連線池 |
| **無優先級隔離** | 所有信件共用單一 `topic.send-mail` | 10 萬封行銷/報表信會阻塞登入驗證碼（OTP）與密碼重設信，造成嚴重的業務中斷 |
| **SMTP 無出口限流與熔斷** | `MailSenderAdapter` 依 `concurrency=5` 全速寄信 | 超出外部 SMTP（AWS SES / SendGrid / 公司 Exchange）每秒配額遭封鎖，或因大量超時引發雪崩 |
| **DLT 告警風暴** | `MailDltEventHandler` 每收到 1 筆死信就透過同一個 SMTP 寄 1 封告警信 | SMTP 故障期間，數千筆死信將觸發數千封告警信回打同一個故障 SMTP，擴大災情 |

---

## 2. 四道防線整體架構 (Defense in Depth)

```mermaid
flowchart TB
    CLIENT["集團各上游系統<br/>(Auth / Order / Marketing)"] --> L1

    subgraph L1["第一道防線：API 入口限流"]
        GW["Tenant / AppId Token Bucket<br/>+ 收件人防刷 (Redis + Bucket4j)"]
        R429["超額拒絕<br/>HTTP 429 + Retry-After"]
        GW -.超限.-> R429
    end

    GW -->|"通過"| OUTBOX[("MySQL OUTBOX_MESSAGE<br/>(含 priority 欄位)")]
    OUTBOX --> RELAY["OutboxRelayJob"]

    subgraph L2["第二道防線：優先級 Topic 分流"]
        T_HIGH["topic.send-mail.high<br/>(OTP / 安全驗證)"]
        T_NORM["topic.send-mail.normal<br/>(一般交易通知)"]
        T_BULK["topic.send-mail.bulk<br/>(行銷 / 批次報表)"]
    end

    RELAY --> T_HIGH
    RELAY --> T_NORM
    RELAY --> T_BULK

    subgraph L3["第三道防線：SMTP 出口限流 + 熔斷背壓"]
        CONS["Kafka Consumers<br/>(獨立 Concurrency)"]
        RES["Resilience4j<br/>RateLimiter + CircuitBreaker"]
        PAUSE["熔斷開啟 (OPEN)<br/>暫停 Consumer 拉取 (Pause)"]
        CONS --> RES
        RES -.連續失敗.-> PAUSE
    end

    T_HIGH --> CONS
    T_NORM --> CONS
    T_BULK --> CONS

    RES --> SMTP[("外部 SMTP / SES / SendGrid")]

    subgraph L4["第四道防線：DLT 告警聚合與通道隔離"]
        DLT["topic.send-mail.DLT"]
        AGG["告警節流聚合器<br/>(每 5 分鐘彙總 1 次)"]
        WEBHOOK["獨立告警通道<br/>(Slack / Teams / Webhook / Prometheus)"]
        DLT --> AGG --> WEBHOOK
    end

    CONS -.重試耗盡.-> DLT
```

---

## 3. 各防線詳細設計

### 3.1 第一道防線：API 入口多維度限流

在請求進入 `MailApplicationService` 與寫入資料庫之前，建立兩層限流規則：

| 維度 | 限流鍵 (Key) | 建議策略 | 目的 |
| --- | --- | --- | --- |
| **來源系統配額** | `rate:mail:app:{appId}` | Token Bucket（例如一般系統 50 req/s、突發上限 200） | 防止單一系統異常拖垮整個集團寄信服務 |
| **收件人防刷** | `rate:mail:rcpt:{email}:{templateId}` | Fixed/Sliding Window（例如每 60 秒最多 1~3 封） | 防止 OTP / 通知信遭惡意重送或郵件轟炸 |

- **技術選型**：
  - **單機 / 初期**：Resilience4j `RateLimiter` 或 Bucket4j (In-Memory)。
  - **多節點 / 集團正式環境**：**Redis + Bucket4j（或 API Gateway 如 Kong / Spring Cloud Gateway + Redis Lua）**，確保跨節點精準計數。
- **標準拒絕回應**：超額時由 `GlobalRestExceptionHandler` 回傳 `HTTP 429 Too Many Requests` 並附上 `Retry-After` Header，引導上游系統退避重試。
- **六角架構落點**：可在 `application.port` 定義 `MailRateLimiterPort`，由 `infra.adapter` 提供 Redis / Resilience4j 實作，不污染核心邏輯。
- **已落地實作文件**：👉 **[Redis 分散式入口限流實作設計文件 (`redis-rate-limiter-design.md`)](../architecture/redis-rate-limiter-design.md)**

---

### 3.2 第二道防線：業務優先級分流 (Priority Isolation)

利用本模組既有的 `EventTopicResolverPort` 抽象優勢，未來只需在 `MailSendRequestedEvent` 補上 `priority` 欄位（`HIGH` / `NORMAL` / `BULK`），由 `EventTopicResolverAdapter` 動態路由至不同 Topic：

| 優先級 | Topic 名稱 | 適用場景 | Consumer Concurrency | `max.poll.records` |
| --- | --- | --- | --- | --- |
| `HIGH` | `topic.send-mail.high` | 登入驗證碼 (OTP)、密碼重設、安全告警 | 較高（如 `5`） | 較小（如 `10`），追求低延遲 |
| `NORMAL` | `topic.send-mail.normal` | 訂單成立、審核通知、一般業務信 | 中等（如 `3`） | 中等（如 `50`） |
| `BULK` | `topic.send-mail.bulk` | 行銷電子報、每日統計報表 | 較低（如 `1~2`） | 配合出口限流控速 |

> 即使 `BULK` 積壓 50 萬封信，`HIGH` 通道的驗證碼依然能在 1 秒內送達。

---

### 3.3 第三道防線：SMTP 出口限流、熔斷與 Consumer 背壓

外部 SMTP 供應商通常有明確的 **Sending Rate Limit**（例如每秒 50 封）與 **每日配額**。

1. **出口 RateLimiter（平滑削峰）**：
   - 在 `MailSenderAdapter` 外層掛載 Resilience4j `RateLimiter`（例如 `limitForPeriod = 50`, `limitRefreshPeriod = 1s`, `timeoutDuration = 3s`），讓實際發信速率嚴格小於 SMTP 上限。
2. **熔斷器（CircuitBreaker）**：
   - 配置範例：滑動窗口最近 20 次呼叫中，若 `MailSendException` 失敗率超過 `50%`，切換至 `OPEN` 狀態，等待 `30s` 後進入 `HALF_OPEN` 探測恢復。
3. **Kafka Consumer 背壓連動（Pause / Resume）**：
   - 監聽 Resilience4j `CircuitBreakerOnStateTransitionEvent`：
     - 進入 `OPEN`：透過 `KafkaListenerEndpointRegistry` 呼叫 `container.pause()`，**暫停從 Kafka 拉取新訊息**（訊息安全留在 Kafka Partition，不會被白白打進 DLT）。
     - 回到 `CLOSED` / `HALF_OPEN`：呼叫 `container.resume()` 自動恢復消費。

---

### 3.4 第四道防線：DLT 告警防風暴與通道隔離

修正現行 `MailDltEventHandler` 在大規模異常時可能造成的雪崩：

1. **獨立告警通道**：
   - 死信告警**不應依賴同一台 SMTP 伺服器**，優先改發 **Webhook（Slack / Microsoft Teams / Line Notify）** 或暴露 Micrometer Counter 指標（`mail_dlt_messages_total`）交由 **Prometheus + Alertmanager** 統一告警與靜音抑制。
2. **時間窗口聚合（Alert Throttling）**：
   - 若仍需保留 Email 告警作為備援，應透過 Redis Key（如 `alert:dlt:throttle:{originalTopic}`，TTL 5 分鐘）或記憶體計數器節流：**每 5 分鐘最多發送 1 封彙總告警**，附帶區間內的錯誤筆數與代表性錯誤訊息。

---

## 4. 分階段落地路線 (Phased Rollout)

為避免初期過度設計，建議依系統流量成長分三階段導入：

| 階段 | 觸發規模 | 實施項目 | 複雜度 |
| --- | --- | --- | --- |
| **Phase 1（快速止血）** | 單一專案 / 初期上線 | 1. `MailDltEventHandler` 加上告警節流或改走 Webhook<br/>2. `MailSenderAdapter` 加上單機 Resilience4j `RateLimiter` + `CircuitBreaker` | 低（不需額外中介軟體） |
| **Phase 2（分散式防爆）** | 多節點部署 / 多系統共用 | 1. 導入 Redis + Bucket4j 實作 `appId` 與收件人入口限流（回傳 `429`）<br/>2. 熔斷器連動 Kafka Listener `pause/resume` | 中（需 Redis） |
| **Phase 3（全集團治理）** | 全集團核心基礎設施 | 1. 拆分 `high` / `normal` / `bulk` 優先級 Topic<br/>2. 補入 `Domain Layer` 管理多租戶配額、退信黑名單與多 SMTP 供應商自動切換（Failover） | 高（完整微服務治理） |
