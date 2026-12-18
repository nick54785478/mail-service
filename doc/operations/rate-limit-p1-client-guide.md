# 外部微服務接入與配置手冊（P1）：HTTP 寄信與 429 智慧重試

> **適用對象**：透過 HTTP REST API 呼叫 `mail-service` 的所有外部微服務團隊（含同步 Web API 與非同步 Kafka Consumer）  
> **目標**：教導外部微服務如何正確配置憑證、呼叫 `POST /api/v1/mail`，並在觸發 `HTTP 429` 限流時依語意子錯誤碼實作「不丟信、不塞爆」的重試機制。  
> **關聯文件**：[`rate-limit-p1-design.md`](../planning/rate-limit-p1-design.md) · [`rate-limit-p3-client-guide.md`](./rate-limit-p3-client-guide.md) · [`rate-limit-p1-test-scenarios.md`](../testing/rate-limit-p1-test-scenarios.md)

---

## 1. 接入前準備：申請 `X-App-Id` 與 `X-Api-Key`

在正式環境（`strict-mode=true`）中，未註冊的系統會直接收到 `HTTP 403 Forbidden`。接入前請向 `mail-service` 維運團隊提出申請，提供：
- **系統代碼 (`appId`)**：例如 `order-service`
- **系統名稱 (`appName`)** 與 **負責團隊信箱 (`ownerEmail`)**
- **預期最高優先級 (`maxPriority`)**：`HIGH`（OTP/安全通知）、`NORMAL`（訂單/帳務通知）、`BULK`（一般推播）
- **預估尖峰流量**：用於核發每 60 秒請求配額

核准後您會取得一組**僅顯示一次的明文 `X-Api-Key`**（格式如 `mk_...`），請妥善存放在密鑰管理系統或環境變數中，**嚴禁硬編碼於 Git 程式碼庫**。

---

## 2. 外部微服務配置範例

建議於您自己的微服務 `application.yml` 中集中管理連線與重試參數：

```yaml
mail-client:
  base-url: http://mail-service:8080
  app-id: order-service
  api-key: ${MAIL_SERVICE_API_KEY}      # 由環境變數或 Secret Manager 注入
  connect-timeout-ms: 2000
  read-timeout-ms: 5000
  retry:
    max-attempts: 5
    initial-delay-ms: 5000              # 基礎退避時間（若伺服器回傳 Retry-After 可優先採用）
    multiplier: 2.0
```

---

## 3. 標準寄信請求合約 (`POST /api/v1/mail`)

### Request Headers
| Header | 必填 | 說明 |
| --- | --- | --- |
| `X-App-Id` | **必填** | 申請配發的系統識別碼（如 `order-service`） |
| `X-Api-Key` | **必填** | 申請配發的直連驗證金鑰 |
| `Content-Type` | **必填** | `application/json` |

### Request Body
```json
{
  "email": "customer@example.com",
  "subject": "【訂單成立】您的訂單 #ORD-20261219 已確認",
  "content": "<p>您好，我們已收到您的訂單，將於 24 小時內出貨。</p>",
  "targetId": "ORD-20261219",
  "priority": "NORMAL"
}
```
> **提示**：`content` 只需填寫內文片段（HTML 或純文字），`mail-service` 會自動套用集團統一的 `base_layout.html` 信紙外框；`priority` 若超過您系統被授權的上限，會自動靜默降級至核准上限。

---

## 4. 解析 `HTTP 429` 語意錯誤碼與標準 Header（P1 核心）

當請求觸發限流時，`mail-service` 會回傳 `HTTP 429 Too Many Requests`，並於 Header 與 JSON Body 提供明確的決策依據：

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

### 上游微服務必看：三種 429 子錯誤碼處理矩陣

| Body `code` | 觸發原因 | 是否重試 | 外部微服務應採取的動作 |
| --- | --- | --- | --- |
| `429-CLIENT-QUOTA` | 您系統的 60 秒總配額已用完 | **✅ 應該重試** | 讀取 `Retry-After`（秒）並加上**隨機 Jitter（1~5 秒）**後非阻塞延遲重試 |
| `429-RECIPIENT-FLOOD` | 同一收件人 60 秒內已達防刷上限（預設 5 封） | **❌ 禁止重試** | 立即停止重試！記錄 Error Log 並轉入上游 DLT，排查是否發生重複觸發 Bug |
| `429-RATE-LIMITER-UNAVAILABLE` | Fail-Close 模式下 Redis 暫時異常 | **✅ 應該重試** | 以指數退避（Exponential Backoff）重試 |

---

## 5. 外部微服務程式碼實作範例 (Spring Boot)

### 5.1 定義可區分重試策略的專屬例外

```java
/** 可重試：系統配額已滿或限流器暫時不可用 */
public class MailRetryableRateLimitException extends RuntimeException {
    private final long retryAfterSeconds;

    public MailRetryableRateLimitException(String code, String message, long retryAfterSeconds) {
        super("[" + code + "] " + message);
        this.retryAfterSeconds = retryAfterSeconds;
    }

    public long getRetryAfterSeconds() {
        return retryAfterSeconds;
    }
}

/** 不可重試：同收件人防刷保護（重試無意義，應直接進 DLT 排查 Bug） */
public class MailRecipientFloodException extends RuntimeException {
    public MailRecipientFloodException(String message) {
        super("[429-RECIPIENT-FLOOD] " + message);
    }
}
```

### 5.2 HTTP Client 攔截並分類 `HTTP 429`

```java
@Component
public class MailServiceClient {

    private final RestClient restClient;
    private final ObjectMapper objectMapper;

    public MailServiceClient(
            @Value("${mail-client.base-url}") String baseUrl,
            @Value("${mail-client.app-id}") String appId,
            @Value("${mail-client.api-key}") String apiKey,
            ObjectMapper objectMapper) {
        this.objectMapper = objectMapper;
        this.restClient = RestClient.builder()
                .baseUrl(baseUrl)
                .defaultHeader("X-App-Id", appId)
                .defaultHeader("X-Api-Key", apiKey)
                .build();
    }

    public void sendMail(SendMailRequest request) {
        restClient.post()
                .uri("/api/v1/mail")
                .contentType(MediaType.APPLICATION_JSON)
                .body(request)
                .retrieve()
                .onStatus(status -> status.value() == 429, (req, res) -> {
                    long retryAfter = parseRetryAfter(res.getHeaders().getFirst("Retry-After"));
                    JsonNode body = objectMapper.readTree(res.getBody());
                    String code = body.path("code").asText("429-CLIENT-QUOTA");
                    String message = body.path("message").asText("Rate limit exceeded");

                    if ("429-RECIPIENT-FLOOD".equals(code)) {
                        throw new MailRecipientFloodException(message);
                    }
                    throw new MailRetryableRateLimitException(code, message, retryAfter);
                })
                .toBodilessEntity();
    }

    private long parseRetryAfter(String header) {
        try {
            return header != null ? Long.parseLong(header) : 5L;
        } catch (NumberFormatException e) {
            return 5L;
        }
    }
}
```

### 5.3 非同步微服務（Kafka Consumer）：使用 `@RetryableTopic` 保證絕不丟信

> **重要原則**：**絕對不要**在 `@KafkaListener` 方法內呼叫 `Thread.sleep(retryAfter * 1000)`，否則會卡住 Partition 消費甚至觸發 Kafka Consumer Group Rebalance！請改用非阻塞的延遲重試 Topic。

```java
@Component
@RequiredArgsConstructor
public class OrderMailEventConsumer {

    private final MailServiceClient mailServiceClient;

    @RetryableTopic(
        attempts = "5",
        // 指數退避 + random = true（自動加上隨機 Jitter，避免所有上游同時重送造成驚群效應）
        backoff = @Backoff(delay = 5000, multiplier = 2.0, maxDelay = 60000, random = true),
        include = { MailRetryableRateLimitException.class },  // 僅重試 429-CLIENT-QUOTA / UNAVAILABLE
        exclude = { MailRecipientFloodException.class }       // 429-RECIPIENT-FLOOD 不重試，直接進上游 DLT
    )
    @KafkaListener(topics = "order.created", groupId = "order-mail-notifier")
    public void onOrderCreated(OrderCreatedEvent event) {
        mailServiceClient.sendMail(new SendMailRequest(
                event.customerEmail(),
                "【訂單成立】#" + event.orderNo(),
                "<p>感謝您的訂購！</p>",
                event.orderNo(),
                "NORMAL"
        ));
    }

    @DltHandler
    public void handleDlt(OrderCreatedEvent event, @Header(KafkaHeaders.EXCEPTION_MESSAGE) String error) {
        // 紀錄告警或寫入異常追蹤表，通知開發人員排查（例如 429-RECIPIENT-FLOOD）
    }
}
```

### 5.4 同步微服務（Web API 呼叫端）建議策略

- 若是在使用者等待回應的同步 API（如「重寄驗證碼」按鈕）呼叫 `mail-service`：
  - **不要**在 Controller 內長時間重試（避免拖垮自身執行緒池）。
  - 收到 `429-RECIPIENT-FLOOD` 或 `429-CLIENT-QUOTA` 時，直接將 `Retry-After` 秒數轉換為友善提示回傳給前端（例如：「寄送過於頻繁，請於 42 秒後再試」）。

---

## 6. 常見錯誤碼自我排查清單

| HTTP 狀態碼 | 常見原因 | 上游排查方式 |
| --- | --- | --- |
| `400 Bad Request` | Email 格式錯誤、缺少 `subject`/`content` | 檢查 Request JSON 必填欄位與 Email 格式 |
| `401 Unauthorized` | 未帶 `X-Api-Key` 或金鑰錯誤／已被輪換 | 檢查環境變數 `MAIL_SERVICE_API_KEY` 是否與最新配發金鑰一致 |
| `403 Forbidden` | `X-App-Id` 未註冊（嚴格模式）或系統遭 Kill Switch 停權 | 聯絡 `mail-service` 維運團隊確認系統狀態 |
| `429 Too Many Requests` | 觸發配額或收件人防刷 | 依 JSON `code` 走重試或排查重複發信 Bug；若屬正常大流量批次需求，請改接 **[P3 批次／Kafka 直連指南](./rate-limit-p3-client-guide.md)** |
