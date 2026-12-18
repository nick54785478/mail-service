# 外部微服務接入與配置手冊（P3）：批次 API 與 Kafka 直連削峰

> **適用對象**：有中／大量批次寄信需求（如電子報、行銷推播、月結帳單、每日報表）的外部微服務團隊  
> **目標**：教導外部微服務如何選擇並配置 **P3-A（批次寄信 API）** 或 **P3-B（Kafka 事件直連）**，徹底避開逐筆呼叫 HTTP 頻繁撞擊 `429` 的問題。  
> **關聯文件**：[`rate-limit-p3-design.md`](../planning/rate-limit-p3-design.md) · [`rate-limit-p1-client-guide.md`](./rate-limit-p1-client-guide.md) · [`rate-limit-p3-test-scenarios.md`](../testing/rate-limit-p3-test-scenarios.md)

---

## 1. P3-A 與 P3-B 怎麼選？

| 比較維度 | P3-A：批次寄信 API (`POST /api/v1/mail/batch`) | P3-B：Kafka 直連 (`topic.mail.inbound.bulk`) |
| --- | --- | --- |
| **適用規模** | 中量批次（數百～數千封，每次最多打包 100 筆） | 大量批次（單次數萬～數十萬封行銷／報表） |
| **基礎設施前提** | 僅需 HTTP 連線（跨網段／外部系統皆可用） | 須與 `mail-service` 共用同一套 Kafka 叢集並申請 ACL |
| **優先級限制** | 最高上限強制鎖定為 `NORMAL`（不可用 `HIGH`） | 固定走 `BULK` 低優先級背壓通道 |
| **限流特性** | 整批（最多 100 筆）僅扣 **1 次**系統配額 | **完全無 HTTP 429**，由 `mail-service` 依能力 Pull 拉取 |
| **驗證方式** | `X-App-Id` + `X-Api-Key` | Kafka ACL `WRITE` 權限 + `appId` Kill Switch 檢核 |

---

## 2. Part A：接入 P3-A 批次寄信 API (`POST /api/v1/mail/batch`)

### 2.1 外部微服務配置範例

```yaml
mail-client:
  base-url: http://mail-service:8080
  app-id: billing-service
  api-key: ${MAIL_SERVICE_API_KEY}
  batch:
    chunk-size: 100        # 嚴格限制 1 ~ 100（超過會回 400 Bad Request）
    default-priority: BULK # 最高僅支援 NORMAL；傳入 HIGH 會自動降級為 NORMAL
```

### 2.2 API 請求與回應規格

- **Endpoint**：`POST /api/v1/mail/batch`
- **Headers**：`X-App-Id`、`X-Api-Key`、`Content-Type: application/json`
- **Request Body**：
```json
{
  "items": [
    {
      "email": "user1@example.com",
      "subject": "【月結通知】您的 12 月帳單已出爐",
      "content": "<p>您好，請查收本期電子帳單。</p>",
      "targetId": "BILL-202612-001",
      "priority": "BULK"
    },
    {
      "email": "user2@example.com",
      "subject": "【月結通知】您的 12 月帳單已出爐",
      "content": "<p>您好，請查收本期電子帳單。</p>",
      "targetId": "BILL-202612-002",
      "priority": "NORMAL"
    }
  ]
}
```
- **Response (`HTTP 200 OK`)**：
```json
{
  "code": "200",
  "message": "批次寄信請求已受理",
  "acceptedCount": 2
}
```

### 2.3 外部微服務分片送出範例 (Java)

若一次要寄出 1,000 封帳單信，建議在外部微服務端切成每批 `100` 筆送出（僅消耗 10 次系統配額），並搭配 [P1 的 429 重試處理](./rate-limit-p1-client-guide.md#4-解析-http-429-語意錯誤碼與標準-headerp1-核心)：

```java
public void sendMonthlyBills(List<BatchMailItem> allItems) {
    int chunkSize = 100;
    for (int i = 0; i < allItems.size(); i += chunkSize) {
        List<BatchMailItem> chunk = allItems.subList(i, Math.min(i + chunkSize, allItems.size()));
        BatchMailRequest request = new BatchMailRequest(chunk);

        restClient.post()
                .uri("/api/v1/mail/batch")
                .header("X-App-Id", appId)
                .header("X-Api-Key", apiKey)
                .contentType(MediaType.APPLICATION_JSON)
                .body(request)
                .retrieve()
                .toBodilessEntity();
    }
}
```

---

## 3. Part B：接入 P3-B Kafka 直連通道 (`topic.mail.inbound.bulk`)

當您的微服務與 `mail-service` 共用 Kafka 叢集，且單次需要推送數萬封批次郵件時，請直接投遞事件至 `topic.mail.inbound.bulk`。即使您 1 秒內灌入 10 萬筆，訊息也會安全緩衝於 Kafka Partition 中，由 `mail-service` 平穩拉取消化，**永遠不會撞 429、不會丟信**。

### 3.1 接入前向 `mail-service` 團隊申請事項
1. 確認您的 `appId`（如 `marketing-service`）已於 `MAIL_CLIENT_CONFIG` 建檔且 `enabled = true`。
2. 申請對 Topic **`topic.mail.inbound.bulk`** 的 Kafka ACL **`WRITE`** 權限。

### 3.2 外部微服務 Kafka Producer 配置範例 (`application.yml`)

建議針對大流量批次投遞啟用壓縮與批次聚合，以提升 Kafka 寫入吞吐量並確保投遞可靠度：

```yaml
spring:
  kafka:
    bootstrap-servers: ${KAFKA_BOOTSTRAP_SERVERS:localhost:9092}
    producer:
      key-serializer: org.apache.kafka.common.serialization.StringSerializer
      value-serializer: org.apache.kafka.common.serialization.StringSerializer
      acks: all                  # 確保 Broker 寫入成功不掉資料
      retries: 5                 # 網路瞬斷自動重送
      compression-type: lz4      # 大量 HTML 郵件內容建議開啟壓縮（lz4 或 snappy）
      batch-size: 32768          # 32 KB 批次打包
      properties:
        linger.ms: 20            # 等待 20ms 聚合更多筆後一次送出，大幅降低網路請求數
        enable.idempotence: true # 開啟 Producer 冪等，防止網路重送產生重複訊息

mail-inbound:
  bulk-topic: topic.mail.inbound.bulk
  app-id: marketing-service
```

### 3.3 事件 JSON Schema 合約（必填欄位與冪等鍵）

投遞至 `topic.mail.inbound.bulk` 的 Value 必須為 UTF-8 JSON 字串：

```json
{
  "appId": "marketing-service",
  "email": "customer@example.com",
  "subject": "【年終回饋】專屬優惠券已發放",
  "content": "<p>親愛的會員您好，請點擊領取您的優惠券。</p>",
  "targetId": "CAMPAIGN-202612-0001",
  "outboxMessageUuid": "550e8400-e29b-41d4-a716-446655440000"
}
```

| 欄位 | 是否必填 | 說明與注意事項 |
| --- | --- | --- |
| `appId` | **必填** | 您的系統代碼；正式環境嚴格模式下未註冊會直接進入 DLT |
| `email` | **必填** | 收件人 Email（為空會直接進入 DLT，不重試） |
| `subject` | **必填** | 信件主旨（為空會直接進入 DLT，不重試） |
| `content` | **必填** | 信件內文 HTML（會自動套用 `base_layout.html` 外框；為空會直接進入 DLT） |
| `targetId` | 建議填寫 | 您系統的業務單號（建議同時作為 Kafka Record Key，方便追蹤與分區分散） |
| `outboxMessageUuid` | **強烈建議必填** | **單筆信件的全局唯一冪等鍵**（例如由業務主鍵產生的確定性 UUID）。`mail-service` 會將其寫入 `EVENT_IDEMPOTENT_LOG`，即使您重跑批次或 Kafka 重送，相同值也會自動略過不重複寄信 |

### 3.4 外部微服務 Java 投遞程式碼範例 (`KafkaTemplate`)

```java
@Service
@RequiredArgsConstructor
public class BulkMailProducer {

    private final KafkaTemplate<String, String> kafkaTemplate;
    private final ObjectMapper objectMapper;

    @Value("${mail-inbound.bulk-topic}")
    private String bulkTopic;

    @Value("${mail-inbound.app-id}")
    private String appId;

    public void publishBulkMail(String campaignItemId, String email, String subject, String htmlBody) {
        // 以確定性業務鍵產生固定 UUID，確保重跑批次任務時不會重複寄信
        String idempotentUuid = UUID.nameUUIDFromBytes((appId + ":" + campaignItemId).getBytes(StandardCharsets.UTF_8))
                .toString();

        Map<String, Object> payload = Map.of(
                "appId", appId,
                "email", email,
                "subject", subject,
                "content", htmlBody,
                "targetId", campaignItemId,
                "outboxMessageUuid", idempotentUuid
        );

        try {
            String json = objectMapper.writeValueAsString(payload);
            // 使用 campaignItemId 作為 Key，讓訊息均勻分散到各 Partition
            kafkaTemplate.send(bulkTopic, campaignItemId, json);
        } catch (JsonProcessingException e) {
            throw new IllegalStateException("序列化 BulkMailInboundEvent 失敗: " + campaignItemId, e);
        }
    }
}
```

---

## 4. 外部微服務接入注意事項與自檢清單

### 常見踩雷提醒
1. **不要在 `content` 裡包 `<html>` / `<body>`**：`mail-service` 會自動套用統一信紙外框 `base_layout.html`，上游只需傳遞內文 HTML 片段即可。
2. **務必固定 `outboxMessageUuid`**：若省略該欄位，`mail-service` 雖會自動生成隨機 UUID 讓信寄出，但當您的批次 Job 失敗重跑時，將無法防止收件人收到重複信件。
3. **Kill Switch 停權行為**：若您的系統因誤發信被維運團隊設為 `enabled = false`，P3-A 會收到 `HTTP 403`，而 P3-B 已送進 Kafka 的訊息會被 `mail-service` 靜默略過不寄出。
4. **格式錯誤不重試**：P3-B 若缺少 `email`、`subject` 或 `content`，該筆訊息會直接轉入 `topic.mail.inbound.bulk.DLT` 並觸發維運告警信。

### 上線前自檢清單 (External Client Checklist)
- [ ] 已確認接入方式（≤ 100 筆/批選 **P3-A**；萬級大流量且同 Kafka 叢集選 **P3-B**）
- [ ] **P3-A**：程式已將資料切分為每批 `≤ 100` 筆，且不依賴 `HIGH` 優先級
- [ ] **P3-A**：已比照 [P1 接入指南](./rate-limit-p1-client-guide.md) 實作 `429-CLIENT-QUOTA` 退避重試
- [ ] **P3-B**：已取得 `topic.mail.inbound.bulk` 的 Kafka ACL `WRITE` 權限
- [ ] **P3-B**：Producer 已設定確定性的 `outboxMessageUuid` 冪等鍵與 `acks=all`
- [ ] 已於測試環境驗證實寄結果與 Mailpit／測試信箱版面呈現正常
