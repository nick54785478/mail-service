# Redis 分散式入口限流實作設計文件

> **核心元件**：`MailRateLimiterPort` · `RedisMailRateLimiterAdapter` · `MailRateLimitProperties` · `MailRateLimitExceededException` · `GlobalRestExceptionHandler`  
> **底層技術**：Spring Data Redis (`StringRedisTemplate`) + Redis 7 Atomic Lua Script  
> **關聯文件**：[`rate-limiting-and-resilience-design.md`](../planning/rate-limiting-and-resilience-design.md) · [`adr-002-redis-lua-over-redisson-rate-limiter.md`](../adr/adr-002-redis-lua-over-redisson-rate-limiter.md) · [`mail-service-design.md`](./mail-service-design.md)

---

## 1. 設計目標與架構落點 (Overview & Hexagonal Placement)

為避免單一上游系統異常迴圈或惡意重複觸發寄信打爆 MySQL `OUTBOX_MESSAGE` 與下游 SMTP，本模組實作了**跨節點一致的 Redis 分散式入口限流**，並嚴格遵守六角架構（Hexagonal Architecture），確保 Application Layer 不依賴任何 Redis 或 HTTP 框架細節。

### 元件分層對照

| 類別 | 所屬分層 | 職責說明 |
| --- | --- | --- |
| `SendMailController` | `iface.rest` | 接收選填 Header `X-App-Id`（預設 `"default"`）並封裝至 `PublishAndSendMailCommand` |
| `GlobalRestExceptionHandler` | `iface.exception` | 攔截 `MailRateLimitExceededException`，回傳 `HTTP 429` 與 `Retry-After` Header |
| `MailApplicationService` | `application.service` | 寫入 Outbox 前呼叫 `mailRateLimiter.checkAndAcquire(...)` |
| `MailRateLimiterPort` | `application.port` | 應用層抽象介面，隔離底層限流實作技術 |
| `MailRateLimitExceededException` | `application.shared.exception` | 應用層限流例外，攜帶剩餘冷卻秒數 `retryAfterSeconds` |
| `MailRateLimitProperties` | `config.properties` | 綁定 `mail.rate-limit.*` 設定屬性（開關、Fail-Open、雙維度配額） |
| `RedisMailRateLimiterAdapter` | `infra.adapter` | 實作 `MailRateLimiterPort`，以 `StringRedisTemplate` 執行原子 Lua Script |

---

## 2. 雙維度限流規則與 Redis Key 設計

每次呼叫 `POST /api/v1/mail` 會依序檢核兩個維度（採短路機制：若來源系統已超限，直接拒絕且不額外消耗收件人配額）：

| 檢核順序 | 維度 | Redis Key 格式 | 正規化規則 | 預設配額 | 保護目標 |
| --- | --- | --- | --- | --- | --- |
| **1** | **來源系統配額** | `mail:rate-limit:client:{clientId}` | 空白或未傳時預設 `"default"`，自動 `trim()` | `100` 次 / `60s` | 防止單一系統異常拖垮全集團寄信服務 |
| **2** | **收件人防刷** | `mail:rate-limit:rcpt:{email}` | 自動 `trim()` 並轉小寫（`Locale.ROOT`） | `5` 次 / `60s` | 防止同一信箱短時間遭重複轟炸或惡意重發 |

---

## 3. 原子 Lua Script 原理與執行流程

### 3.1 為什麼必須使用 Lua Script？
若在 Java 端分開呼叫 `redisTemplate.opsForValue().increment(key)` 與 `expire(key, ttl)`：
1. 兩次網路往返之間若應用當機，會產生**永不過期的孤兒 Key**，導致該來源或收件人被永久封鎖。
2. 多節點併發請求時可能產生競態條件（Race Condition）。

Redis 執行 Lua Script 為**單執行緒原子操作**，一次網路往返即可完成「遞增計數 + 首次設定過期時間 + 超限判定 + 精確查詢剩餘 TTL」：

```lua
local current = redis.call('INCR', KEYS[1])
if current == 1 then
    redis.call('EXPIRE', KEYS[1], tonumber(ARGV[2]))
end
if current > tonumber(ARGV[1]) then
    local ttl = redis.call('TTL', KEYS[1])
    if ttl < 0 then ttl = tonumber(ARGV[2]) end
    return {0, ttl}
end
return {1, 0}
```

- **輸入參數**：`KEYS[1]` = 限流鍵、`ARGV[1]` = 最大請求數、`ARGV[2]` = 時間視窗（秒）。
- **回傳格式**：`{allowed, retryAfterSeconds}`（`allowed = 1` 表示放行，`0` 表示拒絕並回傳剩餘 TTL）。

### 3.2 請求執行時序圖

```mermaid
sequenceDiagram
    autonumber
    participant Client
    participant Ctrl as SendMailController
    participant App as MailApplicationService
    participant Limiter as RedisMailRateLimiterAdapter
    participant Redis as Redis 7 (Lua Script)
    participant ExHandler as GlobalRestExceptionHandler

    Client->>Ctrl: POST /api/v1/mail (Header: X-App-Id)
    Ctrl->>App: publishSentMailEvent(command)
    App->>Limiter: checkAndAcquire(clientId, email)

    Limiter->>Redis: EVAL Lua (mail:rate-limit:client:{clientId})
    alt Client 超限 (allowed == 0)
        Redis-->>Limiter: {0, retryAfter}
        Limiter-->>ExHandler: throw MailRateLimitExceededException
        ExHandler-->>Client: 429 Too Many Requests + Retry-After Header
    else Redis 連線異常
        Redis--xLimiter: RedisConnectionFailureException
        alt failOpen == true (預設)
            Limiter-->>App: 記錄 WARN 日誌並放行
        else failOpen == false
            Limiter-->>ExHandler: throw MailRateLimitExceededException
            ExHandler-->>Client: 429 Too Many Requests
        end
    else Client 通過
        Redis-->>Limiter: {1, 0}
        Limiter->>Redis: EVAL Lua (mail:rate-limit:rcpt:{email})
        alt Recipient 超限 (allowed == 0)
            Redis-->>Limiter: {0, retryAfter}
            Limiter-->>ExHandler: throw MailRateLimitExceededException
            ExHandler-->>Client: 429 Too Many Requests + Retry-After Header
        else 兩者皆通過
            Redis-->>Limiter: {1, 0}
            Limiter-->>App: 放行，寫入 OUTBOX_MESSAGE
            Ctrl-->>Client: 200 OK ("寄信成功!")
        end
    end
```

---

## 4. 設定參數一覽 (`application.properties`)

```properties
#### Redis ####
spring.data.redis.host=localhost
spring.data.redis.port=6379
spring.data.redis.database=0
spring.data.redis.timeout=3000ms

#### Mail Rate Limit (Redis) ####
mail.rate-limit.enabled=true
mail.rate-limit.fail-open=true
mail.rate-limit.client.max-requests=100
mail.rate-limit.client.window-seconds=60
mail.rate-limit.recipient.max-requests=5
mail.rate-limit.recipient.window-seconds=60
```

| 屬性 | 預設值 | 說明 |
| --- | --- | --- |
| `mail.rate-limit.enabled` | `true` | 總開關；設為 `false` 可於壓測或特定環境完全關閉限流 |
| `mail.rate-limit.fail-open` | `true` | Redis 異常時的降級策略：`true` 放行保護核心可用性；`false` 強制拒絕保護下游 |
| `mail.rate-limit.client.max-requests` | `100` | 單一來源系統在視窗內允許的最大請求數（`<= 0` 表示不限制） |
| `mail.rate-limit.client.window-seconds` | `60` | 來源系統限流時間視窗（秒） |
| `mail.rate-limit.recipient.max-requests` | `5` | 單一收件人在視窗內允許的最大寄信數（`<= 0` 表示不限制） |
| `mail.rate-limit.recipient.window-seconds` | `60` | 收件人防刷時間視窗（秒） |

---

## 5. API 呼叫與 429 回應範例

### 請求範例
```http
POST /api/v1/mail HTTP/1.1
Host: localhost:8080
Content-Type: application/json
X-App-Id: order-service

{
  "email": "user@example.com",
  "subject": "訂單成立通知",
  "content": "<p>感謝您的訂購。</p>",
  "targetId": "ORDER-20261217-001"
}
```

### 觸發限流回應 (`429 Too Many Requests`)
```http
HTTP/1.1 429 Too Many Requests
Retry-After: 42
Content-Type: application/json

{
  "code": "429",
  "message": "收件人 [user@example.com] 短時間內發信次數已達上限，請稍後再試"
}
```

---

## 6. 測試與驗證

### 單元測試 (`RedisMailRateLimiterAdapterTest`)
無需啟動本機 Redis / MySQL / Kafka，直接執行即可驗證全部 6 種情境：
```powershell
.\mvnw.cmd test -Dtest=RedisMailRateLimiterAdapterTest
```
涵蓋情境：
1. 來源系統與收件人皆在配額內正常放行（含 Email 大小寫正規化驗證）
2. 來源系統超限時立即拒絕並回傳精確 `retryAfterSeconds`（不額外查詢收件人 Key）
3. 來源系統通過、收件人超限時拒絕並回傳 `retryAfterSeconds`
4. `enabled = false` 時略過 Redis 呼叫
5. Redis 斷線且 `failOpen = true` 時放行不中斷服務
6. Redis 斷線且 `failOpen = false` 時拒絕請求

### 本地整合驗證
1. 於 `D:\桌面\中間件\mail-service` 執行 `docker compose up -d redis`。
2. 啟動 `mail-service` 後，透過 Swagger UI（`http://localhost:8080/swagger-ui.html`）對同一 `email` 連續送出 6 次請求：前 5 次回傳 `200`，第 6 次即回傳 `429 Too Many Requests` 與 `Retry-After` Header。
