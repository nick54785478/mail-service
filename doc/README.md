# 技術文件目錄 (`doc/`)

本目錄依用途劃分為五大分類：**現行系統架構 (`architecture/`)**、**架構決策紀錄 (`adr/`)**、**演進規劃 (`planning/`)**、**測試情境 (`testing/`)** 與 **維運操作手冊 (`operations/`)**。

---

## 1. 系統架構與實作設計 (`architecture/`)
描述現行系統的分層、資料表與已落地實作規格：

- [Mail Service 系統設計文件](./architecture/mail-service-design.md) — 總體六角架構、流程時序、API 契約與基礎設施總覽
- [Entity & Schema 設計文件](./architecture/entity-design.md) — ER 圖、3 張核心資料表規格、索引與 `SKIP LOCKED` / `INSERT IGNORE` 機制
- [Event ↔ Topic 註冊與路由設計](./architecture/event-topic-registration-design.md) — `EventMessageConfiguration` 單一事實來源與 Jackson 多型連動機制
- [郵件信紙外框與模板渲染設計](./architecture/mail-template-and-layout-design.md) — `base_layout.html` 外框裝飾模式、渲染流程、降級策略與上游撰寫規範
- [Redis 分散式入口限流實作](./architecture/redis-rate-limiter-design.md) — Redis + Atomic Lua 雙維度限流、`HTTP 429` 與 Fail-Open 容錯設計
- [分優先級寄信機制與端到端流程](./architecture/priority-mail-flow-design.md) — 上游治理裁決、Outbox 優先級插隊與 Kafka 三通道隔離完整流程
- [Outbox 優先級插隊轉發與高併發機制](./architecture/outbox-priority-relay-design.md) — 底層 SQL、複合索引插隊原理、多節點 `SKIP LOCKED` 與維護者必看注意事項
- [上游系統策略快取與空值佔位防穿透機制](./architecture/client-policy-cache-design.md) — `CachedMailClientPolicyResolverAdapter` 的 Cache-Aside、`__NOT_FOUND__` 防穿透、隨機 Jitter 防雪崩與主動失效設計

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
- [Redis Sentinel 哨兵高可用與切換指南](./planning/redis-sentinel-ha-guide.md) — Redis Sentinel 故障轉移機制、與 Cluster 選型對比及正式環境切換設定
- [外部微服務觸發限流 (429) 應對與非同步接入建議書](./planning/rate-limit-handling-proposal.md) — 同步/非同步呼叫端退避策略、錯誤碼細分與 Pull-based 背壓建議
- [限流補強設計（P1）：429 語意錯誤碼與標準 Header](./planning/rate-limit-p1-design.md) — 上游 Kafka 撞 429 通用解法、子錯誤碼、`X-RateLimit-*` 與 `@RetryableTopic` 接法
- [限流補強設計（P2）：Micrometer 可觀測性與主動告警](./planning/rate-limit-p2-design.md) — Prometheus Counter 埋點與主動告警規則（Backlog）
- [限流補強設計（P3）：批次 API 與 Kafka 非同步直連](./planning/rate-limit-p3-design.md) — `POST /api/v1/mail/batch` 與 `topic.mail.inbound.bulk` Pull-based 背壓規格

---

## 4. 測試情境文件 (`testing/`)
記錄人工驗證、QA 測試案例與端到端操作指令：

- [上游系統 API Key 取得與維護測試情境](./testing/mail-client-api-key-test-scenarios.md) — 涵蓋開通配發、一次性明文安全檢查、輪換失效、異常邊界與 PowerShell 快速驗證腳本
- [優先級寄信控制與上游系統治理測試情境](./testing/priority-mail-control-test-scenarios.md) — 涵蓋 HIGH/NORMAL/BULK 路由、超權自動降級、API Key 401、Kill Switch 403、專屬配額 429 與 Redis 快取驗證
- [P1 限流語意錯誤碼與標準 Header 測試情境](./testing/rate-limit-p1-test-scenarios.md) — 涵蓋單元與端到端整合測試指令、`429-CLIENT-QUOTA` / `429-RECIPIENT-FLOOD` 與 `X-RateLimit-*` 驗證腳本
- [P3 非同步削峰（批次 API + Kafka 直連）E2E 測試情境](./testing/rate-limit-p3-test-scenarios.md) — 涵蓋批次 API 天花板、Kafka 直連 Pull-based 背壓、冪等與 DLT E2E 驗證腳本

---

## 5. 外部微服務接入與操作配置手冊 (`operations/`)
提供給外部接入微服務與維運團隊的配置範本、整合程式碼與排查指引：

- [外部微服務接入與配置手冊（P1）：HTTP 寄信與 429 智慧重試](./operations/rate-limit-p1-client-guide.md) — 憑證申請、`application.yml` 配置、`429` 三種錯誤碼處理矩陣、`RestClient` 攔截與 `@RetryableTopic` 範例
- [外部微服務接入與配置手冊（P3）：批次 API 與 Kafka 直連削峰](./operations/rate-limit-p3-client-guide.md) — P3-A 批次 API 分片呼叫、P3-B Kafka Producer 配置、JSON Schema 冪等鍵設計與上線自檢清單
