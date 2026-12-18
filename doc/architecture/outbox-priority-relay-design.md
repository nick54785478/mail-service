# Outbox 優先級插隊轉發與高併發機制說明文件

> **目標讀者**：專案維護與維運工程師  
> **核心程式碼**：`OutboxRelayJob` · `OutboxRelayApplicationService` · `OutboxRelayAdapter` · `OutboxMessageRepository` · `EventPublisherAdapter`  
> **關聯文件**：[`priority-mail-flow-design.md`](./priority-mail-flow-design.md) · [`entity-design.md`](./entity-design.md) · [`adr-001-remove-db-distributed-lock.md`](../adr/adr-001-remove-db-distributed-lock.md)

---

## 1. 這個機制解決了哪 4 個經典 Outbox 痛點？

| 痛點 | 傳統 Outbox 實作的問題 | 本模組的解法 |
| --- | --- | --- |
| **1. 資料庫隊頭阻塞** | 只按建立時間排序，5 萬筆行銷信會把驗證碼卡在 DB 排隊數分鐘 | 複合索引 `PRIORITY ASC, OCCURRED_AT ASC`，讓 `HIGH (1)` 直接插隊出庫 |
| **2. 多節點重複轉發** | 多台實例同時輪詢會撈到同一批資料，或用全域鎖導致吞吐量低下 | InnoDB 原生行級鎖 `FOR UPDATE SKIP LOCKED`，多節點平行處理不同批次 |
| **3. 整批失敗連坐** | 非同步送出或整批 `try-catch`，單筆失敗會誤判整批成功或整批重發 | 逐筆同步等待 Kafka Broker ACK（10 秒逾時），精準隔離單筆失敗 |
| **4. 主表膨脹變慢** | 所有歷史事件留在同一張表，久了輪詢查詢越來越慢 | Archive-after-publish：成功或放棄後立即搬移至歷史表並刪除主表 |

---

## 2. 底層 SQL 與「優先級插隊」原理

### 2.1 實際執行的 SQL
`OutboxMessageRepository.findTop500ByStatusAndOccurredAtBeforeOrderByPriorityAscOccurredAtAsc(...)` 搭配 `@Lock(LockModeType.PESSIMISTIC_WRITE)` 與 `@QueryHint(name = "jakarta.persistence.lock.timeout", value = "-2")`，在 MySQL 8 會轉譯為：

```sql
SELECT *
FROM OUTBOX_MESSAGE
WHERE SEND_QUEUE_STATUS = 'INITIAL'
  AND OCCURRED_AT < ?          -- now - 2,000 ms（延遲讀取緩衝）
ORDER BY PRIORITY ASC, OCCURRED_AT ASC
LIMIT 500
FOR UPDATE SKIP LOCKED;
```

- **為什麼要減 2 秒（`DELAY_MILLIS = 2000L`）？**  
  避開「剛開始寫入、尚未完全提交或時鐘微差」的邊界交易紀錄，防止排程過早讀空或與寫入交易競爭。

### 2.2 複合索引與插隊效果
`OUTBOX_MESSAGE` 建立了複合索引：
```sql
KEY `idx_status_priority_occurred_at` (`SEND_QUEUE_STATUS`, `PRIORITY`, `OCCURRED_AT`)
```
在 InnoDB B-Tree 索引中，所有 `SEND_QUEUE_STATUS = 'INITIAL'` 的紀錄會先按 `PRIORITY`（`1 = HIGH` → `2 = NORMAL` → `3 = BULK`）排序，相同優先級再按 `OCCURRED_AT` 由舊到新排序。

- **實際情境舉例**：
  - `00:00:00` 行銷系統灌入 **50,000 筆 `BULK (PRIORITY=3)`**。
  - `00:00:01` 認證系統寫入 **1 筆 `HIGH (PRIORITY=1)`** OTP 驗證碼。
  - **若無優先級排序**：OTP 排在第 50,001 位，每 5 秒撈 500 筆需等 **500 秒（8 分多鐘）**。
  - **現行插隊機制**：下一次排程掃描索引最前端，第 1 筆撈出的就是該筆 `HIGH (1)` 驗證碼，立即送入 `topic.send-mail.high`；剩下的 499 個名額才依序消化 `NORMAL` / `BULK`。

---

## 3. 多節點併發控制 (`FOR UPDATE SKIP LOCKED`)

```mermaid
sequenceDiagram
    autonumber
    participant NodeA as Mail Service 節點 A<br/>(@Transactional)
    participant NodeB as Mail Service 節點 B<br/>(@Transactional)
    participant DB as MySQL 8 (OUTBOX_MESSAGE)

    NodeA->>DB: SELECT ... ORDER BY PRIORITY ASC, OCCURRED_AT ASC<br/>LIMIT 500 FOR UPDATE SKIP LOCKED
    DB-->>NodeA: 鎖定並回傳第 1 ~ 500 筆

    Note over NodeA,NodeB: 同一瞬間節點 B 的 Quartz 排程也觸發
    NodeB->>DB: SELECT ... ORDER BY PRIORITY ASC, OCCURRED_AT ASC<br/>LIMIT 500 FOR UPDATE SKIP LOCKED
    DB-->>NodeB: 自動跳過已被鎖的 1 ~ 500 筆，<br/>直接鎖定並回傳第 501 ~ 1,000 筆

    par 兩節點並行發送至 Kafka 並等待 ACK
        NodeA->>DB: 歸檔至 HISTORY + DELETE 1 ~ 500 筆 → COMMIT (自動釋放鎖)
    and
        NodeB->>DB: 歸檔至 HISTORY + DELETE 501 ~ 1,000 筆 → COMMIT (自動釋放鎖)
    end
```

### 兩層併發鎖分工
1. **單一 JVM 內**：`OutboxRelayJob` 標註 `@DisallowConcurrentExecution`，若上一輪轉發尚未結束，Quartz 不會在同一台機器重複啟動新執行緒。
2. **跨節點（多實例部署）**：由 `OutboxRelayApplicationService#processOutboxRelay` 的 `@Transactional` 與 `FOR UPDATE SKIP LOCKED` 保護，交易結束自動釋放行鎖，**不需要額外的分散式鎖表**（詳見 [ADR-001](../adr/adr-001-remove-db-distributed-lock.md)）。

---

## 4. 逐筆 ACK 隔離與歸檔流程

在 `OutboxRelayApplicationService` 取得最多 500 筆任務後，依序執行：

1. **已達重試上限（`retryCount >= 5`）**：不發送，歸類至 `toArchiveFailed`。
2. **逐筆發布至 Kafka**：呼叫 `EventPublisherAdapter.publish(command)`，內部透過 `kafkaTemplate.send(...).get(10, TimeUnit.SECONDS)` 同步等待 Broker ACK：
   - **ACK 成功**：歸類至 `toArchiveSent`。
   - **逾時或例外**：記錄 `ERROR` 日誌，歸類至 `toUpdate`（**不影響同批次其他已成功的事件**）。
3. **統一批次寫回資料庫**：
   - `toUpdate`：`retryCount + 1`，保留在 `OUTBOX_MESSAGE` 待 5 秒後補償重試。
   - `toArchiveFailed`：標記 `FAILED`（原因 `"Retry limit exceeded"`），批次寫入 `OUTBOX_MESSAGE_HISTORY` 並從主表刪除。
   - `toArchiveSent`：標記 `SENT`，批次寫入 `OUTBOX_MESSAGE_HISTORY` 並從主表刪除。

---

## 5. 維護者注意事項 (Maintenance Notes)

> [!IMPORTANT]
> 維護程式碼或調整 Schema 時，請務必留意以下 4 個關鍵點：

1. **切勿移除 `@QueryHint(name = "jakarta.persistence.lock.timeout", value = "-2")`**  
   在 Hibernate 6 / Jakarta Persistence 規範中，`value = "-2"` 是指定產生 MySQL `FOR UPDATE SKIP LOCKED` 的專屬常數（對應 `LockOptions.SKIP_LOCKED`）。若誤刪會退化成一般 `FOR UPDATE`，導致多節點互相阻塞等待鎖！
2. **切勿破壞 `@Transactional` 邊界**  
   `FOR UPDATE SKIP LOCKED` 的行鎖生命週期綁定在資料庫交易內，必須由 `OutboxRelayApplicationService#processOutboxRelay` 的 `@Transactional` 包覆「撈取 → 發送 → 歸檔刪除」完整過程。
3. **索引欄位順序不可任意調換**  
   `idx_status_priority_occurred_at` 必須維持 `(SEND_QUEUE_STATUS, PRIORITY, OCCURRED_AT)` 順序，才能同時支援等值條件 `STATUS = 'INITIAL'` 與排序 `PRIORITY ASC, OCCURRED_AT ASC`。
4. **超大流量下的低優先級飢餓（Starvation）演進方向**  
   若未來 `HIGH` 流量極端龐大（單節點每秒超過 100 筆且持續不斷），可能導致 `BULK` 長時間排不到 500 筆名額。解決方式有二：
   - **優先水平擴展節點**：因有 `SKIP LOCKED`，增加實例即可線性提升每 5 秒總吞吐量。
   - **進階配額撈取**：將單次 500 筆拆分為固定配額（例如每輪最多撈 `350 HIGH + 100 NORMAL + 50 BULK`），確保低優先級通道永遠保有最低保底吞吐量。
