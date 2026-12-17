# 郵件信紙外框與模板渲染設計文件

> **核心元件**：`MailApplicationService#wrapContent` · `MailTemplateGeneratorPort` · `MailTemplateGeneratorAdapter`  
> **模板目錄**：`src/main/resources/email/`（Thymeleaf）  
> **主設計文件**：[`mail-service-design.md`](./mail-service-design.md)

---

## 1. 設計動機：為什麼要加「信紙外框 (`base_layout.html`)」？

在多系統共用的發信架構中，如果讓每個上游微服務各自從頭撰寫完整的 HTML 信件，會產生樣式不一、重複維護 CSS 與難以統一改版的問題。

本模組在 `MailApplicationService.sendMail(...)` 採用 **Layout Decorator（信紙外框包裝）模式**，將所有寄出的信件統一套入 `base_layout.html`，核心價值如下：

1. **企業品牌視覺一致**：集中控管信件頁首（`🏢 企業統一發信中心`）、卡片容器樣式（`max-width: 600px`）、按鈕樣式（`.btn`）與頁尾免責聲明（`本郵件由系統自動發送，請勿直接回覆`）。未來調整品牌色系、Logo 或版權年份時，只需修改單一檔案即可全集團生效。
2. **上下游職責分離**：上游系統（訂單、認證、告警等）只需提供**純業務內文 HTML 片段**（例如 `<p>您的驗證碼為 123456</p>`），無需關心外層版型與相容性 CSS。
3. **失敗優雅降級（Graceful Degradation）**：`wrapContent(...)` 針對模板渲染例外做防禦處理，一旦外框讀取或渲染異常，僅記錄 `ERROR` 日誌並退回使用原始 `originalContent` 寄出，確保重要通知信不會因視覺裝飾失敗而中斷。

---

## 2. 渲染架構與組裝流程 (Rendering Pipeline)

```mermaid
flowchart LR
    subgraph Normal["一般業務寄信流程"]
        BIZ["上游傳入業務 HTML 片段<br/>(command.content)"] --> WRAP
    end

    subgraph DLT["DLT 死信告警流程"]
        ERR["錯誤資訊參數<br/>(originalTopic / exception / payload)"] --> DLT_TPL["套用 dlt_alert.html<br/>(產出告警內文片段)"]
        DLT_TPL --> WRAP
    end

    WRAP["MailApplicationService.wrapContent()<br/>注入變數 bodyContent → base_layout.html"]
    WRAP -->|"渲染成功"| FULL["完整 HTML 信件<br/>(Header + bodyContent + Footer)"]
    WRAP -.模板異常 / 降級.-> FALLBACK["退回原始 originalContent"]

    FULL --> SMTP["MailSenderPort → SMTP"]
    FALLBACK --> SMTP
```

### 六角架構元件分工

| 元件 | 所屬分層 | 職責說明 |
| --- | --- | --- |
| `MailApplicationService` | `application.service` | 透過 `wrapContent(...)` 呼叫 `MailTemplateGeneratorPort`，將內文注入 `base_layout.html` 並負責降級保護 |
| `MailTemplateGeneratorPort` | `application.port` | 隔離模板引擎技術細節（Application Layer 不依賴 Thymeleaf） |
| `MailTemplateGeneratorAdapter` | `infra.adapter` | 使用 Thymeleaf `TemplateEngine` 讀取 classpath 模板並替換變數；同時預留 `ResourceBundle` 多國語系擴充能力（`zh-tw` / `zh-cn` / `en-us`） |

---

## 3. 現有模板清單 (`src/main/resources/email/`)

| 檔案名稱 | 類型 | 變數參數 | 用途說明 |
| --- | --- | --- | --- |
| `base_layout.html` | 共用信紙外框 | `bodyContent`（`th:utext`） | 所有經由 `MailApplicationService.sendMail(...)` 寄出信件的統一外框版型 |
| `dlt_alert.html` | 內文片段模板 | `originalTopic`, `exceptionMessage`, `payload` | `MailDltEventHandler` 收到死信時渲染告警內容，後續會再自動套上 `base_layout.html` |
| `email-template.html` | 測試 / 範例模板 | — | 整合測試（`MailIntegrationTest`）與業務內文參考範例 |

---

## 4. 上游系統接入撰寫規範 (Best Practices)

1. **僅傳入 HTML 內文片段**：
   - 上游呼叫 `POST /api/v1/mail` 時，`content` 欄位建議只傳入 `<div>`、`<p>`、`<table>`、`<a>` 等內文片段，避免重複包含 `<!DOCTYPE html>`、`<html>`、`<body>` 標籤造成巢狀 HTML 結構。
2. **可直接複用外框預定義樣式**：
   - `base_layout.html` 已內建 `.btn` 藍色按鈕樣式，上游可直接寫 `<a href="..." class="btn">前往確認</a>` 維持一致視覺。
3. **XSS 安全提醒**：
   - 外框採 `th:utext="${bodyContent}"` 原樣渲染 HTML（以支援排版標籤）。若內文包含終端使用者自行輸入的文字（如姓名、備註），上游系統應於組裝 HTML 前先進行 HTML Escape / XSS 淨化。

---

## 5. 未來演進方向 (Future Evolution)

- **可選式外框開關（`useBaseLayout`）**：未來若行銷 EDM 需要完全客製化的全版 HTML，可在 `PublishAndSendMailResource` 新增選填旗標 `useBaseLayout`（預設 `true`），設為 `false` 時跳過 `wrapContent(...)` 直接寄送原始 HTML。
- **動態模板治理（升級為 `MailService` 微服務後）**：補入 `Domain Layer` 後可將靜態檔案升級為資料庫模板表（`MAIL_TEMPLATE`），支援多租戶自訂 Header/Footer、模板版本控管與預覽審核。
