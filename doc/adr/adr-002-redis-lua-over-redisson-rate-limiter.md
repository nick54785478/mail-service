# ADR-002：分散式限流採用 `StringRedisTemplate` + Lua Script 而非 Redisson

- **狀態**：`Accepted`
- **日期**：`2026-12-18`
- **關聯文件**：[`redis-rate-limiter-design.md`](../architecture/redis-rate-limiter-design.md) · [`adr-001-remove-db-distributed-lock.md`](./adr-001-remove-db-distributed-lock.md)

---

## 1. 背景與問題 (Context)

在實作全集團級入口限流（`MailRateLimiterPort`）時，專案已引入 Spring Boot 官方 `spring-boot-starter-data-redis`（底層為 Lettuce）。在選擇分散式限流的實作技術時，主要有兩種方案：
1. **方案 A（採用）**：直接複用 `StringRedisTemplate`（Lettuce）搭配手寫原子 Lua Script。
2. **方案 B（暫不採用）**：額外引入 `redisson-spring-boot-starter` 並使用 `RRateLimiter`。

需要明確記錄技術選型理由，供團隊後續維護與演進評估參考。

---

## 2. 決策 (Decision)

**在 `RedisMailRateLimiterAdapter` 中採用 `StringRedisTemplate` + 原子 Lua Script 實作分散式入口限流，暫不引入 Redisson Client。**

同時透過六角架構的 `MailRateLimiterPort` 介面隔離基礎設施實作，保留未來零成本抽換 Adapter 的彈性。

---

## 3. 方案比較與論證 (Comparison & Rationale)

| 比較面向 | `StringRedisTemplate` + Lua Script（現行） | Redisson (`RRateLimiter`) |
| --- | --- | --- |
| **依賴與系統複雜度** | **零額外依賴**：直接複用 `spring-boot-starter-data-redis`（Lettuce），避免同時維護兩套 Redis 連線池 | 需引入整套 `redisson-spring-boot-starter`，包含自管 Netty 連線池與 Codec，與 Spring Boot 自動配置整合成本較高 |
| **HTTP `Retry-After` 支援** | **單次往返（1 RTT）** 即可同時回傳 `{allowed, retryAfterSeconds}`，直接對應 `HTTP 429` 的 `Retry-After` Header | `tryAcquire()` 僅回傳 `boolean`，無法直接取得剩餘等待秒數 |
| **配額設定動態生效** | 每次執行透過 `ARGV[1]` / `ARGV[2]` 傳入最新配額，**修改 `application.properties` 重啟即刻生效** | `trySetRate()` 會將配額持久化於 Redis Key 中，調整設定後既有 Key 不會自動更新，易造成維運踩坑 |
| **透明度與可測試性** | 9 行明確的 Lua 邏輯，無黑箱行為，使用 Mockito 即可輕鬆完成完整單元測試 | 底層同樣為 Lua Script，但封裝於框架黑箱中，單元測試與除錯成本較高 |
| **演算法特性** | 現行採用 **Fixed Window（固定視窗）**，極致精簡；在視窗交界處可能出現短暫 2 倍邊界突刺 | 內建 **Token Bucket（令牌桶）**，對邊界突發流量控制較平滑 |

---

## 4. 影響與取捨 (Consequences)

### 正面影響
- 保持 `pom.xml` 與執行期記憶體佔用精簡，不為單一限流功能引入重量級客戶端。
- API 觸發限流時能精準回傳 `Retry-After` 秒數，提升上游呼叫端退避重試體驗。
- 避免 Redisson `trySetRate` 舊配額殘留的常見維運陷阱。

### 已知取捨
- 現行 9 行 Lua 為固定視窗演算法，在極端邊界時刻（例如視窗最後 1 秒與下個視窗第 1 秒）理論上允許短時間內最多 $2 \times \text{maxRequests}$ 的突發請求。

---

## 5. 未來演進與重新評估條件 (Re-evaluation Criteria)

由於限流邏輯已封裝在 `MailRateLimiterPort` 背後，未來若有以下任一需求，均可直接替換或升級 Adapter，**Application Layer 零改動**：

1. **需要消除固定視窗邊界突刺**：
   - 優先在 `RedisMailRateLimiterAdapter` 內將 Lua Script 升級為 **Sliding Window（ZSET）** 或 **Token Bucket Lua**，或引入輕量的 **Bucket4j-Lettuce**，仍不需引入 Redisson。
2. **專案需要多項進階分散式原語**：
   - 若未來升級為大型 `MailService` 微服務，同時需要 **Watchdog 自動續期分散式鎖（`RLock`）**、**延遲佇列（`RDelayedQueue`）** 或 **布隆過濾器（`RBloomFilter`）**，則可評估正式引入 Redisson 並新增 `RedissonMailRateLimiterAdapter` 取代現行實作。
