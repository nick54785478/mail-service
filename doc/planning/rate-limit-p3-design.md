# 限流補強設計（P3）：批次 API 與 Kafka 非同步直連（Pull-based 背壓）

> **狀態**：`✅ 已完成`  
> **目的**：針對行銷電子報、月結報表等單次發送數萬封的非同步大流量上游，提供「批次寄信 API」與「Kafka 事件直連（Pull-based 背壓）」兩種削峰方案，避免頻繁撞擊 HTTP 429 並保護 SMTP 出口與高優先級通道。  
> **關聯文件**：[`rate-limit-handling-proposal.md`](./rate-limit-handling-proposal.md) · [`rate-limit-p1-design.md`](./rate-limit-p1-design.md) · [`rate-limit-p2-design.md`](./rate-limit-p2-design.md) · [`rate-limit-p3-test-scenarios.md`](../testing/rate-limit-p3-test-scenarios.md)

---

## 1. 核心場景：大流量非同步上游的無 429 削峰架構

當同公司共用 Kafka 叢集的上游系統需要一次發送數萬封批次郵件時，若逐筆呼叫 `POST /api/v1/mail` 不僅會大量撞擊 `HTTP 429`，也會徒增 HTTP 連線與 DB 交易開銷。P3 提供從「輕量批次 HTTP」到「Kafka 直連背壓」的雙層解法：

```mermaid
flowchart LR
    U2["上游微服務<br/>(行銷/報表批次)"] -->|"直接投遞事件<br/>(免打 HTTP，不撞 429)"| K_IN["Kafka: topic.mail.inbound.bulk"]
    K_IN -->|"Pull-based 背壓<br/>(concurrency=1, max.poll.records=20)"| M2["mail-service<br/>Bulk Inbound Consumer"]
    M2 --> SMTP["依 SMTP 能力平滑寄出"]
```

| 比較項目 | P1：HTTP + 細分錯誤碼（[詳見 P1](./rate-limit-p1-design.md)） | P3：批次 API / Kafka 直連（本文件） |
| --- | --- | --- |
| **適用對象** | 全集團所有透過 HTTP 接入的同步/非同步系統 | 同公司共用 Kafka 叢集的大流量批次 / 行銷 / 報表系統 |
| **如何保證有下文** | 服務端給明確 `code` 與 `Retry-After`，上游 Consumer 走非阻塞延遲重試直到 `200` | 上游直接寫入 Kafka，`mail-service` 依自身能力 Pull 拉取，完全不觸發 HTTP 429 |
| **跨團隊耦合度** | 極低（標準 REST 合約） | 中（需共用 Kafka 叢集、ACL 權限與 Event JSON Schema） |

---

## 2. P3-A：批次寄信 API (`POST /api/v1/mail/batch`)

- **請求規格**：單次最多接受 `100` 筆寄信項目（`@Size(min = 1, max = 100)`），統一由單一 `X-App-Id` + `X-Api-Key` 驗證。
- **效能與限流優化**：
  - 單次驗證、單次交易批次寫入 `OUTBOX_MESSAGE`（`saveAll`），大幅降低 HTTP 連線數與 DB 交易開銷。
  - 批次請求之預設最大優先級強制上限為 `NORMAL` 或 `BULK`，避免批次 API 搶佔 `HIGH` 驗證碼通道。

---

## 3. P3-B：Kafka 事件直連接入 (`topic.mail.inbound.bulk`)

當上游系統與 `mail-service` 共用同一套 Kafka 叢集時，直接以事件匯流排解耦：

1. **上游投遞合約**：上游直接將標準 JSON 事件（含 `appId`, `email`, `subject`, `content`, `targetId`, `outboxMessageUuid`）發布至 `topic.mail.inbound.bulk`。
2. **Pull-based 背壓控速**：
   - `mail-service` 新增 `BulkInboundMailEventHandler` 監聽 `topic.mail.inbound.bulk`，配置低併發與小批次拉取（`concurrency = 1`、`max.poll.records = 20`）。
   - 就算上游 1 秒灌入 10 萬筆，訊息全部安全緩衝在 Kafka Partition 中，由 `mail-service` 依自身與 SMTP 的消化速度平穩拉取，**上游永遠不會收到 429、絕不丟信**。
3. **安全與治理邊界**：
   - 透過 **Kafka ACL / SASL** 控管哪些上游服務有權寫入 `topic.mail.inbound.bulk`。
   - `BulkInboundMailEventHandler` 消費時仍會透過 `CachedMailClientPolicyResolverAdapter` 檢查該 `appId` 的 `enabled`（Kill Switch）與 `EVENT_IDEMPOTENT_LOG` 原子冪等，確保停權與防重機制依然生效。

---

## 4. 實作檢核清單 (Implementation Checklist)

- [x] 實作 `POST /api/v1/mail/batch`（單次上限 100 筆、單次系統限流與批次寫入 Outbox）
- [x] 實作共用 Kafka 叢集之 `topic.mail.inbound.bulk` 事件合約與 `BulkInboundMailEventHandler`（`concurrency=1`, `max.poll.records=20`）
- [x] 補齊單元測試與 E2E 整合測試（詳見 [`rate-limit-p3-test-scenarios.md`](../testing/rate-limit-p3-test-scenarios.md)）
