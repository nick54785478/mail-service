# 建議書：外部微服務觸發限流（HTTP 429）之應對與非同步接入機制

> **背景**：當 `mail-service` 啟用 Redis 雙維度限流後，外部微服務（包含同步呼叫端與非同步背景系統）可能收到 `HTTP 429 Too Many Requests`。本建議書整理「呼叫端應對策略」與「`mail-service` 服務端可補強之配套機制」，避免引發重試風暴（Retry Storm）或非同步丟信。  
> **關聯文件**：[`redis-rate-limiter-design.md`](../architecture/redis-rate-limiter-design.md) · [`rate-limiting-and-resilience-design.md`](./rate-limiting-and-resilience-design.md)

---

## 1. 核心問題：為什麼「非同步呼叫端」遇到 429 最危險？

同步前端請求收到 `429` 很單純（提示使用者稍後再試即可）；但**非同步微服務**（例如訂單服務的 Outbox 排程、Kafka Consumer、排程批次報表）沒有「使用者」可以重按，若處理不當會踩進三個經典陷阱：

1. **直接吞掉例外 → 靜默丟信**（客戶沒收到交易通知卻無從察覺）。
2. **立刻同步迴圈重試 / `Thread.sleep(60s)`**：
   - 立刻重試會製造 **重試風暴（Retry Storm）**，越限流打越兇。
   - 在 Kafka Consumer 內直接 `sleep` 等待 `Retry-After` 會超過 `max.poll.interval.ms`，觸發整個 Consumer Group **頻繁 Rebalance**。
3. **驚群效應（Thundering Herd）**：數百個非同步 Worker 同時在 `Retry-After` 到期那一秒集體重打，立刻又全部撞進下一輪 `429`。

---

## 2. 給外部微服務（呼叫端）的標準應對建議

```mermaid
flowchart TD
    CALL["上游微服務呼叫 POST /api/v1/mail"] --> RES{"HTTP 回應"}
    RES -->|"200 OK"| DONE["完成"]
    RES -->|"429 Too Many Requests"| DIM{"判斷限流維度"}

    DIM -->|"收件人防刷超限<br/>(同一人 60s 內超過 5 封)"| NO_RETRY["不盲目自動重試！<br/>同步：提示使用者稍後再試<br/>非同步：記錄告警 / 送入 DLT 排查是否重複觸發"]

    DIM -->|"來源系統配額超限<br/>(X-App-Id 額度已滿)"| MODE{"呼叫模式"}

    MODE -->|"同步即時 (如 OTP / UI)"| SYNC["讀取 Retry-After Header<br/>回傳前端倒數冷卻提示（Fail-Fast）"]
    MODE -->|"非同步 (Outbox / Consumer / Batch)"| ASYNC["寫入 next_retry_at = now + Retry-After + Random Jitter<br/>或轉入延遲重試 Topic（絕不原地 Thread.sleep）"]
```

### 2.1 同步呼叫端（例如 Auth OTP、會員介面）
- **Fail-Fast + 友善引導**：直接讀取回應 Header `Retry-After`，回傳給前端顯示倒數提示（例如：「發送過於頻繁，請於 42 秒後再試」），不阻塞 Web 執行緒。
- **系統配額偶發突刺**：若僅為系統總配額偶發滿載，最多做 **1 次短延遲重試（帶隨機 Jitter）**，失敗即快速降級或提示稍後重試。

### 2.2 非同步呼叫端（例如訂單 Outbox、Kafka Consumer、批次排程）
1. **區分「可重試」與「不可重試」的 429**：
   - **系統配額超限（Client Quota）** → **應該延遲重試**（屬於暫時性流量尖峰）。
   - **收件人防刷超限（Recipient Flood）** → **不應無限重試**（通常是上游邏輯重複觸發或遭刷信），應送入上游 DLT 並通知負責人排查。
2. **延遲重試 + Full Jitter（嚴禁原地 `sleep`）**：
   - **上游使用 Outbox / DB 排程**：將該筆任務標記 `next_retry_at = now + retryAfter + random(1~15s)`，釋放執行緒等下一輪排程再補送。
   - **上游使用 Kafka Consumer**：使用 Spring Kafka `@RetryableTopic`（非阻塞延遲 Topic）將該筆訊息轉入延遲佇列，不阻塞主 Partition 消費其他正常訂單。
3. **批次系統主動控速（Client-Side Pacing）**：
   - 行銷或報表批次 Job 在迴圈發信前，應依自身核准的 `rateLimitMaxRequests` 主動限速（例如每秒最多打 10 筆），而不是全速狂打撞 `429`。

---

## 3. 建議 `mail-service` 服務端補強的 4 項配套機制

為了讓上游非同步微服務能正確、優雅地配合限流，建議後續迭代補強以下 4 點：

### 建議 A：細分 429 語意錯誤碼與標準 RateLimit Header（高優先、改動最小）
目前兩種限流都回傳 `code: "429"`，非同步呼叫端難以用程式區分該不該重試。建議拆分為明確子碼：
- `429-CLIENT-QUOTA`：來源系統配額滿（**呼叫端應延遲重試**）
- `429-RECIPIENT-FLOOD`：單一收件人防刷觸發（**呼叫端不應重試，應記告警**）
- 同時回傳標準 Header：`Retry-After`、`X-RateLimit-Limit`、`X-RateLimit-Remaining`，讓上游批次系統能動態調整發送速率。

### 建議 B：區分「硬拒絕」與「削峰入隊（Bulk 批次專用）」
- **`HIGH` / `NORMAL`**：維持嚴格入口限流（防 DB 被打爆）。
- **`BULK`（行銷 / 報表）**：若業務允許「整批投遞、慢慢寄出」，可新增 **`POST /api/v1/mail/batch`**（單次收 100 筆，大幅減少 HTTP 連線與限流判斷次數）或提供**非同步接入通道（讓上游直接發事件進 `topic.send-mail.bulk`）**，轉為 **Pull-based 背壓**——由 `mail-service` 的 `bulk` Consumer（`concurrency=1`）依自身能力慢慢拉取消化，徹底消除 HTTP 429 往返。

### 建議 C：申請配額彈性機制（突發配額 Burst）
- 實務上電商大促（雙 11）或月底結帳時，某些系統會有合理且可預期的短暫流量暴增。
- 可透過既有的 `PUT /api/v1/mail-clients/{appId}` 介面，於活動前臨時調高 `rateLimitMaxRequests`（因有 Redis 快取主動失效，秒級生效），活動後再調回常態值。

### 建議 D：限流可觀測性與主動通知 `OWNER_EMAIL`
- 在 `RedisMailRateLimiterAdapter` 觸發 `429` 時累加 Micrometer Counter：`mail_rate_limit_rejected_total{appId, dimension}`。
- 搭配 Prometheus / Alertmanager：若某系統在 5 分鐘內連續觸發超過 50 次 `429`，自動通知 `MAIL_CLIENT_CONFIG.OWNER_EMAIL`——及早發現是「該系統業務成長需要調高配額」還是「上游上線了無窮迴圈 Bug」。

---

## 4. 建議優先落地順序

| 優先級 | 項目 | 成本 | 效益 |
| --- | --- | --- | --- |
| **P1（立即可做）** | 細分 `429-CLIENT-QUOTA` / `429-RECIPIENT-FLOOD` 錯誤碼與標準 Header | 極低（1 小時內） | 讓所有非同步上游系統能精準決定「重試 vs 放棄」 |
| **P2（上線前）** | 補上 Micrometer 限流指標與告警規則 | 低 | 及早發現上游異常暴衝或配額不足 |
| **P3（全集團擴容）** | 提供批次 API（`/api/v1/mail/batch`）或 Kafka 直推 `bulk` 接入規範 | 中 | 徹底解決大規模非同步批次信的 HTTP 限流摩擦 |

> 完整技術規格、Lua 擴充、上游 `@RetryableTopic` 範例與實作檢核清單請參閱各階段細部設計文件：  
> - 👉 **[P1 細部設計 (`rate-limit-p1-design.md`)](./rate-limit-p1-design.md)**（429 語意錯誤碼與標準 Header）  
> - 👉 **[P2 細部設計 (`rate-limit-p2-design.md`)](./rate-limit-p2-design.md)**（Micrometer 可觀測性與主動告警）  
> - 👉 **[P3 細部設計 (`rate-limit-p3-design.md`)](./rate-limit-p3-design.md)**（批次 API 與 Kafka 非同步直連）
