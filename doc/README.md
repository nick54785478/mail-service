# 技術文件目錄 (`doc/`)

本目錄依用途劃分為四大分類：**現行系統架構 (`architecture/`)**、**架構決策紀錄 (`adr/`)**、**演進規劃 (`planning/`)** 與 **測試情境 (`testing/`)**。

---

## 1. 系統架構與實作設計 (`architecture/`)
描述現行系統的分層、資料表與已落地實作規格：

- [Mail Service 系統設計文件](./architecture/mail-service-design.md) — 總體六角架構、流程時序、API 契約與基礎設施總覽
- [Entity & Schema 設計文件](./architecture/entity-design.md) — ER 圖、3 張核心資料表規格、索引與 `SKIP LOCKED` / `INSERT IGNORE` 機制
- [Event ↔ Topic 註冊與路由設計](./architecture/event-topic-registration-design.md) — `EventMessageConfiguration` 單一事實來源與 Jackson 多型連動機制
- [郵件信紙外框與模板渲染設計](./architecture/mail-template-and-layout-design.md) — `base_layout.html` 外框裝飾模式、渲染流程、降級策略與上游撰寫規範
- [Redis 分散式入口限流實作](./architecture/redis-rate-limiter-design.md) — Redis + Atomic Lua 雙維度限流、`HTTP 429` 與 Fail-Open 容錯設計

---

## 2. 架構決策紀錄 (`adr/`)
記錄重大技術選型與取捨背景（Architecture Decision Records）：

- [ADR-001：廢棄資料庫分散式鎖](./adr/adr-001-remove-db-distributed-lock.md) — 為何移除 `DISTRIBUTED_LOCK` 表改由 `SKIP LOCKED` / 原子冪等承擔
- [ADR-002：限流採用 Redis Lua 而非 Redisson](./adr/adr-002-redis-lua-over-redisson-rate-limiter.md) — `StringRedisTemplate` + Lua 與 Redisson `RRateLimiter` 之技術權衡
- [ADR-003：強制直連 API Key 與 SHA-256 驗證](./adr/adr-003-mandatory-api-key-with-sha256-direct-auth.md) — 無 Gateway 架構下強制配發 API Key 與雜湊效能論證

---

## 3. 演進藍圖與待辦規劃 (`planning/`)
記錄後續擴充藍圖與待辦項目：

- [Backlog & 演進規劃](./planning/BACKLOG.md) — 專案演進清單與已完成強化追蹤
- [全集團級限流與防雪崩設計](./planning/rate-limiting-and-resilience-design.md) — 四道防線整體藍圖（優先級 Topic、SMTP 熔斷背壓、DLT 防風暴）
- [優先級分流與上游系統治理表設計](./planning/priority-routing-and-client-governance-design.md) — `MAIL_CLIENT_CONFIG` 申請治理表、Redis 快取、Outbox 優先出隊與三通道分流規格
- [模組化事件註冊設計參考](./planning/modular-event-registration-design.md) — 多事件規模下的 `List<EventTopicBinding>` 集合注入藍圖

---

## 4. 測試情境文件 (`testing/`)
記錄人工驗證、QA 測試案例與端到端操作指令：

- [上游系統 API Key 取得與維護測試情境](./testing/mail-client-api-key-test-scenarios.md) — 涵蓋開通配發、一次性明文安全檢查、輪換失效、異常邊界與 PowerShell 快速驗證腳本
- [優先級寄信控制與上游系統治理測試情境](./testing/priority-mail-control-test-scenarios.md) — 涵蓋 HIGH/NORMAL/BULK 路由、超權自動降級、API Key 401、Kill Switch 403、專屬配額 429 與 Redis 快取驗證
