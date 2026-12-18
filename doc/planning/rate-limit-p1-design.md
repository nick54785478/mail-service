# 限流補強設計（P1）：細分 429 語意錯誤碼與標準 RateLimit Header

> **狀態**：`✅ 已完成`  
> **目的**：針對「外部微服務（特別是非同步 Kafka Consumer）呼叫 `POST /api/v1/mail` 觸發 `HTTP 429` 後如何避免沒有下文」，透過細分錯誤碼與標準化回應 Header，讓呼叫端能精準區分「可重試」與「不可重試」情境。  
> **關聯文件**：[`rate-limit-handling-proposal.md`](./rate-limit-handling-proposal.md) · [`redis-rate-limiter-design.md`](../architecture/redis-rate-limiter-design.md) · [`rate-limit-p2-design.md`](./rate-limit-p2-design.md) · [`rate-limit-p3-design.md`](./rate-limit-p3-design.md) · [`rate-limit-p1-test-scenarios.md`](../testing/rate-limit-p1-test-scenarios.md)

---

## 1. 核心場景：上游 Kafka Consumer 撞 429 的通用解法

當上游微服務（例如訂單服務）消費自己的 Kafka Topic 並呼叫 `POST /api/v1/mail` 時，若觸發 `HTTP 429` 卻將例外吞掉並 Commit Offset，就會導致該封信件**靜默遺失（沒有下文）**。

P1 作為**全集團所有透過 HTTP 接入之同步／非同步系統的通用解**，由服務端給出明確的子錯誤碼與 `Retry-After`，讓上游 Consumer 走非阻塞延遲重試直到成功；若屬大流量批次系統，則可另採 [P3 批次 API / Kafka 直連](./rate-limit-p3-design.md)。

```mermaid
flowchart LR
    U1["上游 Kafka Consumer"] -->|"POST /api/v1/mail"| M1["mail-service"]
    M1 -.429-CLIENT-QUOTA + Retry-After.-> U1
    U1 -->|"不吞例外，轉入延遲重試 Topic<br/>(@RetryableTopic + Jitter)"| RETRY["上游 Retry Topic"]
    RETRY -.到期重送.-> U1
    M1 -.429-RECIPIENT-FLOOD.-> U1
    U1 -->|"不可重試"| UDLT["上游 DLT (人工排查 Bug)"]
```

| 比較項目 | P1：HTTP + 細分錯誤碼（本文件） | P3：批次 API / Kafka 直連（[詳見 P3](./rate-limit-p3-design.md)） |
| --- | --- | --- |
| **適用對象** | 全集團所有透過 HTTP 接入的同步/非同步系統 | 同公司共用 Kafka 叢集的大流量批次 / 行銷 / 報表系統 |
| **如何保證有下文** | 服務端給明確 `code` 與 `Retry-After`，上游 Consumer 走非阻塞延遲重試直到 `200` | 上游直接寫入 Kafka，`mail-service` 依自身能力 Pull 拉取，完全不觸發 HTTP 429 |
| **跨團隊耦合度** | 極低（標準 REST 合約） | 中（需共用 Kafka 叢集、ACL 權限與 Event JSON Schema） |

---

## 2. 錯誤碼定義 (`RateLimitDimension`)

於 `application.shared.vo` 新增 `RateLimitDimension` 列舉，讓呼叫端能用程式精準區分「可重試」與「不可重試」：

| 維度 Enum | 回應 `code` | 語意 | 上游非同步系統建議行為 |
| --- | --- | --- | --- |
| `CLIENT_QUOTA` | `429-CLIENT-QUOTA` | 來源系統 (`X-App-Id`) 時間視窗總配額已滿 | **可重試**：依 `Retry-After + Random Jitter` 轉入延遲重試 |
| `RECIPIENT_FLOOD` | `429-RECIPIENT-FLOOD` | 單一收件人 60 秒內已達防刷上限（預設 5 封） | **勿盲目重試**：記錄告警並轉入上游 DLT，排查是否重複觸發 Bug |
| `SERVICE_UNAVAILABLE` | `429-RATE-LIMITER-UNAVAILABLE` | Fail-Close 模式下 Redis 限流服務暫時異常 | **可重試**：指數退避重試 |

---

## 3. Lua Script 與回應 Header 擴充

擴充 `RedisMailRateLimiterAdapter` 的原子 Lua Script，在單次往返（1 RTT）同時回傳 `{allowed, retryAfterSeconds, remaining}`：

```lua
local maxReq = tonumber(ARGV[1])
local window = tonumber(ARGV[2])
local current = redis.call('INCR', KEYS[1])
if current == 1 then
    redis.call('EXPIRE', KEYS[1], window)
end
if current > maxReq then
    local ttl = redis.call('TTL', KEYS[1])
    if ttl < 0 then ttl = window end
    return {0, ttl, 0}
end
return {1, 0, maxReq - current}
```

- 擴充 `MailRateLimitExceededException` 攜帶 `errorCode`、`limit`、`remaining`、`retryAfterSeconds`。
- `GlobalRestExceptionHandler` 回傳標準化回應：
  ```http
  HTTP/1.1 429 Too Many Requests
  Retry-After: 42
  X-RateLimit-Limit: 100
  X-RateLimit-Remaining: 0
  Content-Type: application/json

  {
    "code": "429-CLIENT-QUOTA",
    "message": "來源系統 [order-service] 發信請求過於頻繁，請稍後再試"
  }
  ```

---

## 4. 上游微服務參考接法（Spring Kafka `@RetryableTopic`）

提供給上游團隊的標準非同步消費接法（不原地 `Thread.sleep`，避免觸發 Rebalance）：

```java
@RetryableTopic(
    attempts = "5",
    backoff = @Backoff(delay = 5000, multiplier = 2.0, random = true), // 含隨機 Jitter 防驚群
    include = { MailClientQuotaExceededException.class },               // 僅重試 429-CLIENT-QUOTA
    exclude = { MailRecipientFloodException.class }                     // 429-RECIPIENT-FLOOD 直接進 DLT
)
@KafkaListener(topics = "order.created")
public void onOrderCreated(OrderCreatedEvent event) {
    mailClient.send(event); // 收到 429-CLIENT-QUOTA 拋出 MailClientQuotaExceededException
}
```

---

## 5. 實作檢核清單 (Implementation Checklist)

- [x] 新增 `RateLimitDimension` 列舉（`application.shared.vo`）
- [x] 擴充 `MailRateLimitExceededException` 攜帶 `errorCode`、`limit`、`remaining`、`retryAfterSeconds`
- [x] 更新 `RedisMailRateLimiterAdapter` Lua Script 回傳 `{allowed, ttl, remaining}`
- [x] 更新 `GlobalRestExceptionHandler` 回傳子碼與 `X-RateLimit-Limit` / `X-RateLimit-Remaining` Header
- [x] 補齊單元測試與整合測試驗證 `429-CLIENT-QUOTA` 與 `429-RECIPIENT-FLOOD`（詳見 [`rate-limit-p1-test-scenarios.md`](../testing/rate-limit-p1-test-scenarios.md)）
