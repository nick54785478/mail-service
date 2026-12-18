# 上游系統策略快取與空值佔位防穿透機制設計文件

> **核心程式碼**：`CachedMailClientPolicyResolverAdapter` · `MailClientManagerAdapter` · `MailClientPolicyProperties`  
> **Redis Key 格式**：`mail:client-policy:{appId}`  
> **關聯文件**：[`priority-mail-flow-design.md`](./priority-mail-flow-design.md) · [`redis-rate-limiter-design.md`](./redis-rate-limiter-design.md)

---

## 1. 什麼是「空值佔位標記 (Null-Cache / Sentinel Value)」？

在本模組的 `CachedMailClientPolicyResolverAdapter` 中，定義了一個常數：

```java
private static final String NOT_FOUND_SENTINEL = "__NOT_FOUND__";
```

這不是 Redis 哨兵集群（Redis Sentinel），而是快取設計中用來防禦 **快取穿透（Cache Penetration）** 的 **空值佔位標記（Sentinel Value）**。

### 為什麼需要它？
假設外部有惡意攻擊或某個上游服務寫錯了 Header（例如把 `auth-service` 打成 `auth-servcie`，或不斷隨機產生 `X-App-Id: random-99999`）：
- **沒有空值佔位時**：每次查 Redis 都回傳 `null`（Cache Miss）→ 程式無法分辨「還沒查過」還是「DB 裡根本沒有」→ **每一筆請求都直接打穿到 MySQL**，可能把資料庫打掛。
- **加上 `"__NOT_FOUND__"` 佔位標記後**：
  1. 第 1 次查 MySQL 確認無此 `appId` → 往 Redis 寫入 `SET mail:client-policy:auth-servcie "__NOT_FOUND__" EX 30`。
  2. 接下來 30 秒內的第 2 ~ 10,000 次請求 → Redis 直接回傳 `"__NOT_FOUND__"` → 程式立刻知道「剛查過 DB 確定不存在」，直接回傳 `Optional.empty()`，**MySQL 查詢次數降為 0**。

---

## 2. 完整 Cache-Aside 讀寫與防穿透流程

```mermaid
flowchart TD
    START["resolvePolicy(appId)"] --> R_GET["1. 查詢 Redis<br/>GET mail:client-policy:{appId}"]

    R_GET -->|"命中 '__NOT_FOUND__'"| RET_EMPTY["直接回傳 Optional.empty()<br/>(擋下快取穿透，不查 MySQL)"]
    R_GET -->|"命中 JSON 字串"| RET_HIT["反序列化為 MailClientAuthPolicy<br/>直接回傳 (零 DB 查詢)"]
    R_GET -->|"Cache Miss (null)<br/>或 Redis 連線異常"| DB_GET["2. 查詢 MySQL<br/>MAIL_CLIENT_CONFIG"]

    DB_GET -->|"查有資料"| SET_JSON["3a. 回填 Redis JSON<br/>TTL = 60s + random(0~5s) Jitter"] --> RET_OK["回傳 Optional.of(policy)"]
    DB_GET -->|"查無資料"| SET_NULL["3b. 回填 Redis '__NOT_FOUND__'<br/>短 TTL = 30s"] --> RET_EMPTY2["回傳 Optional.empty()"]
```

---

## 3. 常見疑問：剛註冊的新系統會被 `"__NOT_FOUND__"` 卡住 30 秒嗎？

**不會！** 這個邊界情境已經在寫入端處理掉了：

- 當管理員透過 `POST /api/v1/mail-clients` 建立新系統時，`MailClientManagerAdapter.create(...)` 在寫入 MySQL 完成後，**會立刻執行 `evictCache(appId)`（`DEL mail:client-policy:{appId}`）**。
- 即使建立前 1 秒鐘才剛有人打過同一個 `appId` 導致 Redis 存了 `"__NOT_FOUND__"`，開通當下這個佔位標記就會被立刻刪掉，下一次寄信請求就能秒級讀到最新設定。
- 同樣地，**更新設定（`PUT`）、緊急停權（`PATCH .../status`）、輪換 API Key（`POST .../rotate-api-key`）與刪除（`DELETE`）** 全部都會主動刪除該 Key，確保資料一致性。

---

## 4. 本設計同時防禦的三種快取問題

| 快取問題 | 發生原因 | 本模組的防禦做法 |
| --- | --- | --- |
| **快取穿透 (Penetration)** | 大量查詢 DB 根本不存在的 `X-App-Id` | 寫入短 TTL（30s）的 `"__NOT_FOUND__"` 空值佔位標記 |
| **快取雪崩 (Avalanche)** | 大量 `appId` 快取在同一秒集體過期，瞬間同時回源 DB | 回填正常快取時加上 `0~5 秒` 隨機 Jitter（`ThreadLocalRandom.current().nextLong(6)`） |
| **快取與 DB 不一致** | 管理員停權或換 Key 後，舊快取尚未過期 | 所有異動 API 同步執行 `DEL mail:client-policy:{appId}` 主動失效 + 60 秒 TTL 兜底 |
| **Redis 單點暫時異常** | Redis 重啟或網路抖動 | `try-catch` 捕捉例外並記錄 `WARN`，自動降級直查 MySQL，不中斷驗證流程 |

---

## 5. 相關設定與 Redis 查驗指令

### `application.properties` 設定
```properties
# 正常策略快取 TTL（秒），實際寫入會再加 0~5 秒隨機 Jitter
mail.client-policy.cache-ttl-seconds=60
# 查無 APP_ID 時之空值佔位標記短 TTL（秒）
mail.client-policy.not-found-cache-ttl-seconds=30
```

### Redis 實測觀察指令
```powershell
# 觀察已註冊系統的正常快取（回傳 JSON，TTL 約 60~65 秒）
docker exec -it mail-service-redis redis-cli GET "mail:client-policy:auth-service"
docker exec -it mail-service-redis redis-cli TTL "mail:client-policy:auth-service"

# 觀察未註冊系統的空值佔位標記（回傳 "__NOT_FOUND__"，TTL <= 30 秒）
docker exec -it mail-service-redis redis-cli GET "mail:client-policy:not-exist-app"
docker exec -it mail-service-redis redis-cli TTL "mail:client-policy:not-exist-app"
```
