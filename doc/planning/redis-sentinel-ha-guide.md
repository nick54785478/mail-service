# Redis Sentinel（哨兵高可用機制）與正式環境切換指南

> **定位**：正式環境 Redis 高可用（HA）架構說明與本專案無痛切換參考  
> **關聯文件**：[`redis-rate-limiter-design.md`](../architecture/redis-rate-limiter-design.md) · [`priority-mail-flow-design.md`](../architecture/priority-mail-flow-design.md)

---

## 1. 名詞釐清：Redis Sentinel vs. 空值佔位標記 (Sentinel Value)

在閱讀本專案文件與程式碼時，請先區分以下兩個英文皆為 **Sentinel** 但意義完全不同的概念：

| 名稱 | 英文 | 說明 | 本專案現行狀態 |
| --- | --- | --- | --- |
| **Redis 哨兵模式** | **Redis Sentinel** | Redis 官方高可用（HA）主從監控與自動故障轉移架構 | 開發環境為單機 `redis:7-alpine`；正式環境建議採用本文件架構 |
| **空值佔位標記** | **Sentinel Value** | 程式設計術語：在快取寫入 `"__NOT_FOUND__"` 區分「未查過」與「DB 確定查無資料」（防快取穿透） | 已實作於 `CachedMailClientPolicyResolverAdapter` |

---

## 2. Redis Sentinel 標準架構 (Architecture)

標準高可用部署由 **1 台 Master + 1~2 台 Replica（Slave）+ 3 台（奇數）Sentinel 節點** 組成：

```mermaid
flowchart TB
    subgraph Sentinels["Sentinel 監控集群（奇數節點，至少 3 台）"]
        S1["Sentinel 1"]
        S2["Sentinel 2"]
        S3["Sentinel 3"]
        S1 <--> S2
        S2 <--> S3
        S1 <--> S3
    end

    subgraph DataNodes["Redis 資料節點"]
        M["Redis Master<br/>(讀寫主節點)"]
        R1["Redis Replica 1<br/>(非同步複製)"]
        R2["Redis Replica 2<br/>(非同步複製)"]
        M --> R1
        M --> R2
    end

    APP["mail-service<br/>(Spring Data Redis / Lettuce)"]

    S1 -.PING 監控.-> M
    S2 -.PING 監控.-> M
    S3 -.PING 監控.-> M
    S1 -.監控與升格指令.-> R1
    S2 -.監控與升格指令.-> R2

    APP -->|"1. 啟動向 Sentinel 查詢 Master<br/>2. 訂閱 Pub/Sub 自動切換"| Sentinels
    APP -->|"3. 直接讀寫當前 Master"| M
```

> **為什麼 Sentinel 必須是奇數台（至少 3 台）？**  
> 故障判定（`quorum`）與 Leader 選舉都需要過半投票共識。2 台時若其中 1 台斷網就無法達過半（2/2）；3 台允許壞 1 台仍可正常表決（2/3），有效避免網路分區造成的腦裂（Split-Brain）。

---

## 3. 自動故障轉移（Automatic Failover）四階段

1. **心跳監控（Monitoring）**：
   - 所有 Sentinel 每秒定時向 Master、Replica 及其他 Sentinel 發送 `PING`。
2. **主觀下線（SDOWN）→ 客觀下線（ODOWN）**：
   - **SDOWN（Subjectively Down）**：單一 Sentinel 超過 `down-after-milliseconds` 未收到 Master 回應，先標記為主觀下線（避免因單台 Sentinel 自身網路抖動誤判）。
   - **ODOWN（Objectively Down）**：詢問其他 Sentinel，當同意下線的票數達到法定門檻 `quorum`（例如 3 台中 ≥ 2 台），正式判定 Master 客觀下線。
3. **Leader 選舉與升格新 Master**：
   - Sentinel 集群透過類 Raft 演算法選出 1 位 **Leader Sentinel** 執行切換。
   - 依序按以下優先規則從健康 Replica 中選出新 Master：
     1. `replica-priority` 數值較小者優先（`0` 代表永不升格）
     2. **複製偏移量（Replication Offset）最大者**（資料最完整、遺失最少）
     3. 比較 `RunID` 字典序最小者
   - Leader 對候選 Replica 下達 `REPLICAOF NO ONE` 升格為新 Master，並通知其餘 Replica 改向新 Master 同步。
   - 若原 Master 修復重啟，Sentinel 會自動將其降級為 Replica，避免雙主衝突。
4. **客戶端自動無縫切換（Notification）**：
   - Sentinel 透過 Pub/Sub 廣播新 Master 位址，Spring Boot 底層的 **Lettuce Client** 會自動切換連線，**應用程式無須重啟**。

---

## 4. Redis Sentinel vs. Redis Cluster 選型對照

| 比較項目 | Redis Sentinel（哨兵模式） | Redis Cluster（分片集群） |
| --- | --- | --- |
| **核心目標** | **高可用（HA）**，自動主從切換 | **高可用 + 大容量水平擴展**（16,384 Hash Slots） |
| **記憶體上限** | 受限於單台 Master 記憶體 | 多台 Master 加總 |
| **Lua Script 限制** | 無跨 Slot 限制，所有單機指令完整支援 | 多 Key Lua Script 須透過 `{hash_tag}` 落在同一 Slot |
| **本專案適用度** | **推薦**：限流計數與策略快取資料量極小（MB 級），Sentinel 維運最單純 | 若未來擴充為超大流量全集團共用快取池才需考慮 |

---

## 5. 本專案正式環境無痛切換方式

本專案使用 `spring-boot-starter-data-redis`（Lettuce），**Java 程式碼一行都不需要修改**，只需於 `application-prod.properties`（或透過環境變數）改用 Sentinel 設定即可：

```properties
#### Production Redis Sentinel ####
spring.data.redis.sentinel.master=mymaster
spring.data.redis.sentinel.nodes=10.0.0.11:26379,10.0.0.12:26379,10.0.0.13:26379
spring.data.redis.password=${REDIS_PASSWORD}
spring.data.redis.database=0
spring.data.redis.timeout=3000ms
```

### 與本專案既有容錯機制的搭配
Redis Sentinel 進行主從切換時通常會有 **數秒的短暫不可寫入窗口**；本專案已內建兩層防禦，可確保這數秒內服務零中斷：
- **入口限流（`RedisMailRateLimiterAdapter`）**：預設 `mail.rate-limit.fail-open=true`，切換瞬間自動放行並記 `WARN` 日誌。
- **治理策略快取（`CachedMailClientPolicyResolverAdapter`）**：Redis 連線異常時自動降級直查 MySQL `MAIL_CLIENT_CONFIG`，確保 Kill Switch 與 API Key 驗證照常運作。
