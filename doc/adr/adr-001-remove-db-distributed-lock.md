# ADR-001：廢棄資料庫分散式鎖（DB Distributed Lock）

- **狀態**：`Accepted`
- **日期**：`2026-12-17`
- **關聯文件**：[`mail-service-design.md`](../architecture/mail-service-design.md) · [`entity-design.md`](../architecture/entity-design.md) · [`redis-rate-limiter-design.md`](../architecture/redis-rate-limiter-design.md)

---

## 1. 背景與問題 (Context)

本模組早期為避免多節點部署下 `OutboxRelayJob` 重複撈取並發送同一筆 Outbox 事件，設計了一套基於 MySQL 資料表的分散式鎖機制：
- `DISTRIBUTED_LOCK` 資料表（`DistributedLock` / `DistributedLockRepository`）
- `DistributeLockManagerPort` 與 `DistributeLockManagerAdapter`
- 每小時執行的 `ExpiredLocksCleanJob`（清理過期超過 2 小時的殘留鎖）

隨著架構演進，`OutboxRelayJob` 已全面改用 MySQL 原生行級鎖 **`FOR UPDATE SKIP LOCKED`**，消費端也導入了基於資料庫複合主鍵的 **`INSERT IGNORE` 原子冪等機制**，入口限流亦採用 **Redis + Lua Script**。

經盤點程式碼後發現，專案內已**沒有任何業務邏輯呼叫 `tryLock` / `unlock`**，僅剩 `ExpiredLocksCleanJob` 每小時定時清理一張永遠不會被寫入的資料表，形成無效的維運與認知負擔（Dead Code）。

---

## 2. 決策 (Decision)

**正式廢棄並完整移除資料庫分散式鎖相關元件、排程任務與 `DISTRIBUTED_LOCK` 資料表定義。**

現行系統的所有併發一致性需求，皆改由各層更輕量、高吞吐的原生機制承擔，不再保留全域資料庫鎖。

---

## 3. 技術論證 (Rationale)

### 3.1 各併發場景的替代保障機制

| 併發場景 | 現行保護機制 | 為何優於全域 DB 分散式鎖 |
| --- | --- | --- |
| **多節點 Outbox 轉發**<br/>(`OutboxRelayJob`) | MySQL `FOR UPDATE SKIP LOCKED` + `@DisallowConcurrentExecution` | **吞吐量更高**：全域分散式鎖一次只允許 1 個節點工作；`SKIP LOCKED` 屬於行級鎖，多節點可同時平行處理不同批次的 500 筆事件，且交易結束自動釋放，無死鎖/殘留鎖問題 |
| **Kafka 多節點消費**<br/>(`MailSendRequestedEventHandler`) | Kafka Consumer Group 分區獨佔 + `EVENT_IDEMPOTENT_LOG` (`INSERT IGNORE`) | 同一 Partition 天生僅由單一 Consumer 處理；即便發生 Rebalance 或重複投遞，也由 DB 複合主鍵原子防重，且失敗時隨外層交易一併 rollback |
| **分散式入口限流**<br/>(`RedisMailRateLimiterAdapter`) | Redis 單執行緒原子 Lua Script（`INCR` + `EXPIRE`） | Redis 原生單執行緒執行腳本即具備嚴格原子性，無需額外套鎖 |

### 3.2 資料庫分散式鎖的固有缺點
- **效能瓶頸**：高頻輪詢下對同一筆 `LOCK_KEY` 進行搶鎖與更新，會造成 MySQL 行鎖競爭。
- **殘留風險**：若持鎖節點異常崩潰（OOM / `kill -9`），需等待 `EXPIRES_AT` 過期並仰賴額外排程（`ExpiredLocksCleanJob`）清理。
- **架構冗餘**：在已有 `SKIP LOCKED` 與 Redis 的架構下，保留 MySQL 鎖表只會增加資料表與維護成本。

---

## 4. 影響範圍與移除清單 (Consequences)

### 已移除項目
- **Application Layer**：`DistributeLockManagerPort.java`
- **Interface Layer**：`ExpiredLocksCleanJob.java`（並自 `JobScheduledRegistration` 移除排程註冊）
- **Infrastructure Layer**：`DistributeLockManagerAdapter.java`、`DistributedLock.java`、`DistributedLockRepository.java`
- **Database Schema**：自 `init-schema.sql` 與 `entity-design.md` 移除 `DISTRIBUTED_LOCK` 表

### 正面影響
- 減少 1 張無用資料表、1 個每小時空轉的 Quartz Job 及 5 支程式碼檔案，架構更精簡。
- 降低新成員閱讀程式碼時的誤解（不會誤以為 Outbox 仍依賴 DB 分散式鎖）。

---

## 5. 未來重新評估條件 (Re-evaluation Criteria)

若未來本模組升級為獨立 `MailService` 微服務，且出現**「全集群同一時間僅能由單一節點執行、且無資料庫行級鎖或 MQ 分區可隔離」**的獨佔任務，例如：
- 跨多張歷史表的每日寄信帳單彙總排程
- 刷新全集群共用的外部 SMTP / OAuth2 憑證 Token
- 呼叫不具備冪等性的外部第三方管理 API

**屆時建議方案**：直接使用專案已整合的 **Redis**（`SET key value NX EX ttl` 搭配 Lua 釋放，或引入 Redisson），利用 Redis 原生 TTL 自動過期機制，**不應再回頭建立 MySQL 鎖表與人工清理排程**。
