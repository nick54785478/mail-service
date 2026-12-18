# P1 限流語意錯誤碼與標準 Header — 測試情境文件

> **測試對象**：`RateLimitDimension` · `MailRateLimitExceededException` · `RedisMailRateLimiterAdapter` · `GlobalRestExceptionHandler`  
> **自動化測試**：`RedisMailRateLimiterAdapterTest`（單元測試）· `MailRateLimitP1IntegrationTest`（端到端整合測試）  
> **關聯文件**：[`rate-limit-p1-design.md`](../planning/rate-limit-p1-design.md) · [`redis-rate-limiter-design.md`](../architecture/redis-rate-limiter-design.md)

---

## 1. 核心驗收標準

觸發 `HTTP 429 Too Many Requests` 時，回應必須同時具備以下**標準 Header** 與**語意化錯誤碼**：

| 驗證項目 | 預期值 | 用途說明 |
| --- | --- | --- |
| **HTTP Status** | `429 Too Many Requests` | 標準限流狀態碼 |
| **Header `Retry-After`** | `1` ~ `<windowSeconds>`（來自 Redis TTL） | 告知上游等待秒數 |
| **Header `X-RateLimit-Limit`** | 該維度設定的最大請求數 | 告知上游當前視窗配額上限 |
| **Header `X-RateLimit-Remaining`** | `0` | 告知上游當前剩餘配額 |
| **Body `$.code`** | `429-CLIENT-QUOTA`<br/>`429-RECIPIENT-FLOOD`<br/>`429-RATE-LIMITER-UNAVAILABLE` | 讓非同步呼叫端程式化區分「應延遲重試」與「勿盲目重試」 |

---

## 2. 自動化測試執行方式

### 2.1 單元測試（免啟動任何外部容器）
```powershell
.\mvnw.cmd test '-Dtest=RedisMailRateLimiterAdapterTest'
```
- 涵蓋 6 項測試：正常放行、`429-CLIENT-QUOTA`、`429-RECIPIENT-FLOOD`、開關關閉、Fail-Open 放行、Fail-Close 回傳 `429-RATE-LIMITER-UNAVAILABLE`。

### 2.2 端到端整合測試（真實 Spring MVC + Redis 7 Lua Script + MySQL）
需先於 `D:\桌面\中間件\mail-service` 執行 `docker compose up -d`：
```powershell
.\mvnw.cmd test '-Dtest=MailRateLimitP1IntegrationTest'
```
- 透過 `@TestPropertySource` 臨時將測試配額調小為 `client = 3/60s`、`recipient = 2/60s`（不修改正式設定），並於 `@AfterEach` 自動清理測試 Redis Key：
  1. `shouldReturn429RecipientFloodWithStandardHeaders`：同一收件人連打 3 次 → 第 3 次回 `429-RECIPIENT-FLOOD` + `X-RateLimit-Limit: 2` + `X-RateLimit-Remaining: 0` + `Retry-After`。
  2. `shouldReturn429ClientQuotaWithStandardHeaders`：同 `X-App-Id` 對不同收件人連打 4 次 → 第 4 次回 `429-CLIENT-QUOTA` + `X-RateLimit-Limit: 3` + `X-RateLimit-Remaining: 0` + `Retry-After`。

---

## 3. 人工 / QA 測試情境（TC-01 ~ TC-04）

| 編號 | 測試情境 | 操作步驟 | 預期回應 `code` | 預期 Header |
| --- | --- | --- | --- | --- |
| **TC-01** | 單一收件人防刷超限 | 以同一 `email` 連續呼叫 `POST /api/v1/mail` 6 次（預設上限 5 封/60s） | `429-RECIPIENT-FLOOD` | `X-RateLimit-Limit: 5`<br/>`X-RateLimit-Remaining: 0`<br/>`Retry-After: 1~60` |
| **TC-02** | 來源系統配額超限 | 先以 `PUT /api/v1/mail-clients/marketing-service` 將 `rateLimitMaxRequests` 設為 `2`，再對 3 個不同收件人各發 1 封 | `429-CLIENT-QUOTA` | `X-RateLimit-Limit: 2`<br/>`X-RateLimit-Remaining: 0`<br/>`Retry-After: 1~60` |
| **TC-03** | 短路檢核（不浪費收件人配額） | 接續 TC-02（`marketing-service` 已超限），對全新收件人 `fresh@example.com` 發信 | `429-CLIENT-QUOTA` | Redis 中不應建立 `mail:rate-limit:rcpt:fresh@example.com` |
| **TC-04** | Fail-Close 模式 Redis 斷線 | 啟動時加 `--mail.rate-limit.fail-open=false` 並停止 Redis 容器後呼叫 `POST /api/v1/mail` | `429-RATE-LIMITER-UNAVAILABLE` | `Retry-After: 60`、`X-RateLimit-Remaining: 0` |

---

## 4. PowerShell 快速手動驗證腳本

```powershell
$adminHeaders = @{ "X-Admin-Key" = "mail-admin-dev-key" }
$mkt = Invoke-RestMethod -Method Post -Uri "http://localhost:8080/api/v1/mail-clients/marketing-service/rotate-api-key" -Headers $adminHeaders

# 將 marketing-service 專屬配額調小為 2 次/60s 以利測試 TC-02
Invoke-RestMethod -Method Put -Uri "http://localhost:8080/api/v1/mail-clients/marketing-service" `
  -ContentType "application/json" -Headers $adminHeaders `
  -Body '{"appName":"行銷推播中心","ownerEmail":"marketing-team@your-company.com","maxPriority":"BULK","rateLimitMaxRequests":2,"rateLimitWindowSeconds":60,"enabled":true}' | Out-Null

# 連打 3 次不同收件人，驗證第 3 次回傳 429-CLIENT-QUOTA 與標準 Header
1..3 | ForEach-Object {
  try {
    $resp = Invoke-WebRequest -Method Post -Uri "http://localhost:8080/api/v1/mail" `
      -ContentType "application/json" `
      -Headers @{ "X-App-Id" = "marketing-service"; "X-Api-Key" = $mkt.apiKey } `
      -Body "{`"email`":`"p1-user$_@example.com`",`"subject`":`"P1 Test $_`",`"content`":`"<p>hi</p>`"}"
    Write-Host "Call $_ -> HTTP" $resp.StatusCode
  } catch {
    $r = $_.Exception.Response
    $reader = New-Object System.IO.StreamReader($r.GetResponseStream())
    Write-Host "Call $_ -> HTTP" $r.StatusCode.value__
    Write-Host "  Retry-After          :" $r.Headers["Retry-After"]
    Write-Host "  X-RateLimit-Limit    :" $r.Headers["X-RateLimit-Limit"]
    Write-Host "  X-RateLimit-Remaining:" $r.Headers["X-RateLimit-Remaining"]
    Write-Host "  Body                 :" $reader.ReadToEnd()
  }
}
```
