## Event-Driven Mail Module

### Overview

本模組為一個基於 Hexagonal Architecture（六角型架構） 設計的事件驅動信件寄送系統。

** 設計目標：**


* 解耦 Application 與訊息中介系統（Kafka / RabbitMQ / 其他）


* 支援多型事件（Polymorphic Events）


* 支援事件日誌（Event Log）


* 支援事件冪等（Idempotency）


* 可替換消息基礎設施實作


* 易於測試與擴充

### Architecture Overview

本模組採用 Ports & Adapters（六角架構）

	Application Layer
	│
	├── MailApplicationService
	├── OutboxRelayApplicationService
	│
	├── EventTopicResolverPort
	├── EventPublisherPort
	├── OutboxManagerPort
	├── OutboxRelayPort
	├── EventIdempotentHelperPort
	├── MailSenderPort
	├── MailTemplateGeneratorPort
	├── MailRateLimiterPort
	│
	Infrastructure Layer
	│
	├── EventTopicResolverAdapter
	├── EventPublisherAdapter
	├── OutboxManagerAdapter
	├── OutboxRelayAdapter
	├── EventIdempotentHelperAdapter
	├── MailSenderAdapter
	├── MailTemplateGeneratorAdapter
	└── RedisMailRateLimiterAdapter

### Module Positioning & Microservice Evolution (模組定位與微服務演進)

本專案目前的定位為 **Mail Module（功能型寄信模組）**，專注於解決「可靠投遞、非同步解耦、冪等消費與失敗補償」等技術核心，因此目前分層僅包含 `Interface`、`Application` 與 `Infrastructure`。

**未來若需升級為獨立的 `MailService` 微服務，只需補入 `Domain Layer` 即可無痛演進：**

```text
目前 (Mail Module)                 升級後 (MailService Microservice)
─────────────────────────          ──────────────────────────────────
Interface Layer                    Interface Layer
    ↓                                  ↓
Application Layer                  Application Layer (用例編排)
    ↓                                  ↓
(透過 Ports 呼叫)                  Domain Layer  ← ★ 僅需新增此層
    ↓                              (Aggregate / VO / 寄信規則 / 黑名單 / 配額 / 模板治理)
Infrastructure Layer                   ↓
                                   Infrastructure Layer (既有的 Outbox / Kafka / SMTP Adapter 直接沿用)
```

- **無需重寫基礎設施**：既有的 Outbox Pattern、Kafka 重試 / DLT、消費端冪等、Quartz 排程與 Ports & Adapters 設計皆可直接沿用。
- **核心業務自然收斂**：未來擴充業務邏輯（如：多租戶寄信策略、收件人黑名單、寄信頻率限制、信件生命週期追蹤、模板審核與版本管理）時，直接封裝於 `Domain Layer`，由現有的 `ApplicationService` 協調即可。

> 更多詳細系統設計、架構決策與演進規劃請參閱 **[技術文件總覽 (`doc/README.md`)](./doc/README.md)**：
> - **系統架構 (`doc/architecture/`)**：[系統設計](./doc/architecture/mail-service-design.md) · [Entity & Schema](./doc/architecture/entity-design.md) · [Event ↔ Topic 註冊](./doc/architecture/event-topic-registration-design.md) · [信紙外框與模板渲染](./doc/architecture/mail-template-and-layout-design.md) · [Redis 分散式限流](./doc/architecture/redis-rate-limiter-design.md)
> - **架構決策 (`doc/adr/`)**：[ADR-001 廢棄 DB 分散式鎖](./doc/adr/adr-001-remove-db-distributed-lock.md) · [ADR-002 採用 Redis Lua 限流](./doc/adr/adr-002-redis-lua-over-redisson-rate-limiter.md) · [ADR-003 強制直連 API Key 驗證](./doc/adr/adr-003-mandatory-api-key-with-sha256-direct-auth.md)
> - **演進規劃 (`doc/planning/`)**：[Backlog](./doc/planning/BACKLOG.md) · [全集團限流防雪崩藍圖](./doc/planning/rate-limiting-and-resilience-design.md) · [優先級分流與上游系統治理](./doc/planning/priority-routing-and-client-governance-design.md) · [模組化事件註冊參考](./doc/planning/modular-event-registration-design.md)
	

### Core Components


**BaseEvent (介面)**

所有事件皆需實作此介面：

	/**
	 * Event 基礎介面。
	 * */
	public interface BaseEvent {
	    String outboxMessageUuid();
	    String targetId();
	}

具體的事件則採用 Java 14 的 `record` 實作，確保不可變 (Immutable) 與架構純粹性：

	public record MailSendRequestedEvent(
		String email,
		String subject,
		String content,
		String targetId,
		String outboxMessageUuid
	) implements BaseEvent {}

**用途：**

* 統一事件結構
* 支援多型 JSON 序列化 (藉由 MixIn 機制處理)
* 透過 Record 確保 Immutable 特性，消除對 Lombok 與 Jackson 標註的依賴，貫徹 Clean Architecture

---

**EventMessageConfiguration (事件註冊設定)**

取代了過去依賴 Reflection 掃描自定義標註 `@EventBinding` 的方式，現在改用顯式的註冊：

	@Configuration
	public class EventMessageConfiguration {
		@Bean("eventTopicMapping")
		public Map<Class<? extends BaseEvent>, String> eventTopicMapping(TopicProperties topicProperties) {
			Map<Class<? extends BaseEvent>, String> mapping = new HashMap<>();
			mapping.put(MailSendRequestedEvent.class, topicProperties.getSendMail());
			return mapping;
		}
	}

**用途：**

* 定義事件對應的「業務識別 Key」與實際 Topic 的映射
* 移除對 `org.reflections` 的依賴，提升啟動速度
* 使 Application Layer 不再被基礎建設的特殊標註污染
	
---

**EventTopicResolverPort**


用途：

* Application 不直接使用 Map

* 由 Adapter 負責解析 Topic

* 支援未來動態 Topic 策略

---

**EventJsonCodec**

負責：

* 事件序列化

* 事件反序列化

* Jackson 多型支援

JSON 範例：

	{
	  "type": "MailSendRequestedEvent",
	  "email": "test@mail.com",
	  "subject": "Hello",
	  "content": "..."
	}
	
註. 使用 BaseEventMixIn 控制 type 欄位。


---

**OutboxManagerPort**

用途：

* 記錄事件發送歷程

* 支援審計 / 重試 / 追蹤

---

**EventIdempotentHelperPort**

用途：

* 避免事件重複消費

* 提供冪等控制機制

---

**Application Service : MailApplicationService**

用於測試寄信功能

**流程：**

* 建立 MailSendRequestedEvent

* 透過 EventTopicResolver 解析 Topic

* 使用 EventJsonCodec 序列化

* 呼叫 EventPublisher 發布事件

**補充. Application Layer 不依賴：**

* Kafka

* RabbitMQ

* Spring Reflections

* 設定檔 Map


---

**OutboxRelayJob**

**職責**

* 預設每 5 秒執行一次 (0/5 * * * * ?)

* 撈取：

> * status = INITIAL

> * 發生時間超過 2 秒 (避免讀取到尚未 commit 的紀錄)

* 批次發布與重新發布

* 成功或達到最大重試次數時，將紀錄進行封存並從主表刪除

* 控制最大重試次數 (MAX_RETRY = 5)

--- 

**ScheduleRegisterFactory**

負責將系統內部的排程註冊命令轉換為 Quartz 所需的 JobDetail 與 Trigger，並向 Scheduler 註冊任務。

**負責:**

* 封裝 Quartz API

* 統一 Job 註冊流程

* 自動處理既有 Job 的覆蓋

* 將排程定義從 Quartz API 中抽離

---

**JobScheduledRegistration**

用於進行 Quartz 排程設定(註冊) 

	@PostConstruct
	public void init() {
	    this.registerJob(
	        "OutboxRelayJob",
	        "OutboxRelayGroup",
	        "0/5 * * * * ?",   // 每 5 秒執行
	        OutboxRelayJob.class
	    );
	}





### Event Flow

```mermaid
flowchart TD
    A[MailApplicationService] --> B[Create MailSendRequestedEvent]
    B --> C[Resolve Topic]
    C --> D[Serialize JSON]
    D --> E[Create Event Log]
    E --> F[Publish Event]
    F --> G[Update Event Log]
    G --> H((Consumer Side))
    H --> I[Idempotency Check]
    I --> J[Application Service execution]
```
	

### Updated Event Flow (含補償機制)

```mermaid
flowchart TD
    A[MailApplicationService] --> B[Create MailSendRequestedEvent]
    B --> C[Resolve Topic]
    C --> D[Serialize JSON]
    D --> E[Create Event Log <br/> status: INITIAL]
    E --> F{Publish Event}
    F -- Success --> G[Archive to History & Delete from Main]
    F -- Failure --> H[Keep INITIAL]
    H -.-> I[Quartz Republish Job]
    I --> J[Retry Publish]
    J --> K[Update OutboxMessage <br/> retryCount++]
```



### Design Principles


**1. Infrastructure 隔離**

* Application 不知道：

* Topic 存在哪

* Map 如何建立

* 使用哪種消息中介

---

**2. 可替換 Message Broker**

若將來：

* Kafka → RabbitMQ

* RabbitMQ → Pulsar

* Topic 從 DB 取得

** >>> 只需更換 Adapter。**

---

**3. 支援擴充**

可輕易加入：

* 多租戶 Topic

* Topic 版本控制

* 事件版本升級

* Dead Letter Queue

* 重試機制

---

**4. 測試友善**

在單元測試中：

* 可 Mock EventPublisherPort

* 可 Mock EventTopicResolverPort

* 不需啟動任何消息系統

---

### Event Republish Mechanism (補償機制)

在分散式事件架構中，事件發送可能因以下原因失敗：

* Message Broker 暫時不可用

* 網路中斷

* 發送時發生例外

* Producer crash

為確保 最終一致性（Eventually Consistent），本模組提供：

> Quartz + OutboxMessage 補償式重發布機制


### Quartz Scheduling

使用：
	Quartz Scheduler

負責：

>* 定時掃描未成功發送的事件
>* 執行補償式重發布



### High Concurrency & Lock Strategy

在多節點部署下：

若多個實例同時執行 Republish，可能造成：

* 重複發送

* 競態條件

* 重複更新狀態

**>>> 使用： SKIP LOCKED 機制與狀態封存**

**機制：**

1. 查詢資料庫時底層自動加上 `FOR UPDATE SKIP LOCKED`。
2. 若多個節點同時撈取，只會讀取尚未被其他節點 Lock 的紀錄，避免重複發送。
3. 單一 JVM 內，加上 `@DisallowConcurrentExecution` 確保不併發執行。


### Retry & Archive Strategy

OutboxMessage 資料流轉與封存 (Archive)

```mermaid
stateDiagram-v2
    state "主表 (OUTBOX_MESSAGE)" as MainTable {
        [*] --> INITIAL : 寫入事件
        INITIAL --> INITIAL : 發送失敗 (重試)
    }
    state "歷史表 (OUTBOX_MESSAGE_HISTORY)" as HistoryTable {
        SENT
        FAILED
    }
    
    INITIAL --> SENT : 發送成功 (封存)
    INITIAL --> FAILED : 超過重試次數 (封存)
```

| 條件 | 行為 |
| --- | --- |
| retryCount < MAX_RETRY  | 增加 retryCount 並嘗試發布 |
| retryCount ≥ MAX_RETRY | 標記 FAILED，搬移至歷史表並從主表刪除 |
| 發送成功 | 標記 SENT，搬移至歷史表並從主表刪除 |
| 發送失敗 | 保持 INITIAL 並留存於主表，下次排程再處理 |

**設計原則**

不立即標記 FAILED ，因為：

> * Broker 可能只是暫時異常
> * 避免短暫錯誤導致永久失敗

這是一種 **補償式重試（Compensating Retry）**

> 透過主表與歷史表的分離，讓排程在輪詢時能保持極高讀取效能。



### Summary

本模組是一個：

>* 高內聚
>* 低耦合
>* 可替換消息基礎設施
>* 可測試
>* 可擴充

的事件驅動設計。

提供:

>* 事件驅動 Mail 發送
>* Hexagonal Architecture
>* Message Broker 可替換
>* Event Log 審計機制
>* Idempotency 支援
>* Quartz 補償式重發布
>* SKIP LOCKED 高併發保障
>* 歷史封存機制 (Archive-after-publish)
>* 最終一致性保障
>* OpenAPI (Swagger) 自動化 API 文件
