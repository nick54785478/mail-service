# 限流補強設計（P2）：Micrometer 可觀測性與主動告警

> **狀態**：`Backlog`（目前環境尚未建置 Prometheus，已納入 [`BACKLOG.md`](./BACKLOG.md#5-可觀測性與-prometheus--micrometer-指標告警p2)，待監控基礎設施就緒後實作。）  
> **目的**：將限流拒絕、優先級超權降級與 DLT 死信事件轉化為標準化 Prometheus 指標，讓維運團隊能於上游系統發生異常暴衝或配額不足時**主動介入**，而非等業務團隊回報信件沒寄出才被動排查。  
> **關聯文件**：[`BACKLOG.md`](./BACKLOG.md) · [`rate-limit-handling-proposal.md`](./rate-limit-handling-proposal.md) · [`rate-limit-p1-design.md`](./rate-limit-p1-design.md) · [`rate-limit-p3-design.md`](./rate-limit-p3-design.md)

---

## 1. 依賴與指標定義

於 `pom.xml` 引入 `spring-boot-starter-actuator` 與 `micrometer-registry-prometheus`，暴露 `/actuator/prometheus` 端點，並於核心路徑補上 Counter 埋點：

| 指標名稱 | 類型 | Tags | 埋點位置 |
| --- | --- | --- | --- |
| `mail_rate_limit_rejected_total` | Counter | `app_id`, `dimension` (`client_quota` / `recipient_flood`) | `RedisMailRateLimiterAdapter` 觸發 429 時 |
| `mail_priority_downgraded_total` | Counter | `app_id`, `requested`, `effective` | `MailApplicationService` 發生超權降級時 |
| `mail_dlt_messages_total` | Counter | `original_topic` | `MailDltEventHandler` 收到死信時 |

---

## 2. Prometheus 告警規則範例

```yaml
groups:
  - name: mail-service-rate-limit-alerts
    rules:
      - alert: MailClientFrequentRateLimited
        expr: sum by (app_id, dimension) (increase(mail_rate_limit_rejected_total[5m])) > 50
        for: 1m
        labels:
          severity: warning
        annotations:
          summary: "上游系統 {{ $labels.app_id }} 頻繁觸發限流 ({{ $labels.dimension }})"
          description: "請至 MAIL_CLIENT_CONFIG 查詢該 app_id 的 OWNER_EMAIL 聯繫負責團隊，確認為配額不足或程式無窮迴圈。"
```

---

## 3. 實作檢核清單 (Implementation Checklist)

- [ ] `pom.xml` 引入 `spring-boot-starter-actuator` 與 `micrometer-registry-prometheus`
- [ ] 於限流、優先級降級與 DLT 處補上 Micrometer `Counter` 埋點
- [ ] 設定 `/actuator/prometheus` 端點與 Prometheus Alerting Rule
