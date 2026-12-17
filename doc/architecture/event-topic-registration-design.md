# Event ↔ Topic 註冊與路由機制設計文件

> **核心類別**：`EventMessageConfiguration` · `TopicProperties` · `EventTopicResolverAdapter` · `EventJsonCodec` · `BaseEventMixIn`  
> **主設計文件**：[`mail-service-design.md`](./mail-service-design.md)

---

## 1. 設計背景與目標 (Background & Goals)

在事件驅動架構（Event-Driven Architecture）中，當系統需要發布或消費多種領域/應用事件時，通常會面臨三個常見痛點：

1. **硬編碼 Topic 名稱**：在 Application Service 中直接寫死 Kafka Topic 字串，導致環境切換困難且與基礎設施耦合。
2. **重複註冊與遺漏**：新增一種事件時，既要維護「事件 → Topic 路由表」，又要維護「Jackson 多型反序列化子類清單」，容易漏改一邊導致執行期反序列化失敗。
3. **基礎設施污染核心層**：若在事件類別上掛載 `@EventBinding`、`@JsonTypeInfo`、`@JsonSubTypes` 等註解，會讓純淨的 Application Layer 被框架細節污染。

為解決上述問題，本模組以 **`EventMessageConfiguration` 作為 Single Source of Truth（單一事實來源）**，在 Spring Boot 啟動階段集中建立 `eventTopicMapping` Bean，並**同時驅動「Topic 路由解析」與「Jackson 多型編解碼註冊」兩大能力**。

---

## 2. 整體運作架構 (Architecture)

```mermaid
flowchart LR
    PROPS["application.properties<br/>messaging.topics.*"] --> TP["TopicProperties<br/>(@ConfigurationProperties)"]
    TP --> EMC["EventMessageConfiguration<br/>@Bean eventTopicMapping<br/>Map&lt;Class&lt;? extends BaseEvent&gt;, String&gt;"]

    EMC -->|"1. 路由查詢"| RESOLVER["EventTopicResolverAdapter<br/>(implements EventTopicResolverPort)"]
    EMC -->|"2. 自動 registerSubtypes()"| CODEC["EventJsonCodec<br/>(JsonMapper + BaseEventMixIn)"]

    APP["MailApplicationService<br/>(Application Layer)"] -->|"resolveTopic(event)"| RESOLVER
    OUTBOX["OutboxManagerAdapter"] -->|"serialize(event)"| CODEC
    CONSUMER["MailSendRequestedEventHandler"] -->|"unserialize(json, clazz)"| CODEC
```

### 核心元件職責

| 元件 | 所屬分層 | 職責說明 |
| --- | --- | --- |
| `TopicProperties` | `config.properties` | 透過 `@ConfigurationProperties(prefix = "messaging")` 自動綁定 `messaging.topics.*` 為 `Map<String, String>`（邏輯 Key → 實際 Topic） |
| `EventMessageConfiguration` | `config.config` | 啟動時組裝 `Map<Class<? extends BaseEvent>, String>` Bean（`eventTopicMapping`），顯式綁定事件類別與實際 Topic |
| `EventTopicResolverPort` | `application.port` | Application Layer 依賴的抽象介面，隔離 Topic 來源（設定檔、DB 或動態路由策略） |
| `EventTopicResolverAdapter` | `infra.adapter` | 注入 `eventTopicMapping`，依 `event.getClass()` 執行 $O(1)$ Topic 查找 |
| `BaseEventMixIn` | `infra.event.mixin` | 以 Jackson MixIn 方式為 `BaseEvent` 掛載 `@JsonTypeInfo(property = "type")`，不污染事件本體 |
| `EventJsonCodec` | `infra.event.codec` | 注入 `@Qualifier("eventTopicMapping")`，啟動時自動將所有已註冊事件類別呼叫 `registerSubtypes(clazz)` 完成多型註冊 |

---

## 3. 啟動與執行流程 (Startup & Runtime Flow)

```mermaid
sequenceDiagram
    autonumber
    participant Boot as Spring Boot Startup
    participant TP as TopicProperties
    participant EMC as EventMessageConfiguration
    participant Resolver as EventTopicResolverAdapter
    participant Codec as EventJsonCodec

    Boot->>TP: 綁定 messaging.topics.* (如 send-mail -> topic.send-mail)
    Boot->>EMC: 建立 @Bean eventTopicMapping(TopicProperties)
    EMC->>TP: getTopics().get("send-mail")
    EMC->>EMC: topicMapping.put(MailSendRequestedEvent.class, "topic.send-mail")
    EMC-->>Resolver: 注入 eventTopicMapping
    EMC-->>Codec: 注入 @Qualifier("eventTopicMapping")
    Codec->>Codec: 遍歷 keySet() 執行 eventMapper.registerSubtypes(clazz)
    Note over Codec: 同時套用 BaseEventMixIn 與<br/>FAIL_ON_UNKNOWN_PROPERTIES=false
```

### 一魚兩吃的連動效果
只要在 `EventMessageConfiguration` 中註冊一筆事件映射：
1. **發送端（Producer / Outbox）**：`MailApplicationService` 呼叫 `topicResolver.resolveTopic(event)` 即可取得對應 Topic；`OutboxManagerAdapter` 呼叫 `EventJsonCodec.serialize(event)` 會自動寫入 `"type": "MailSendRequestedEvent"`。
2. **消費端（Consumer）**：`EventJsonCodec.unserialize(json, MailSendRequestedEvent.class)` 因為已自動註冊子類且停用 `FAIL_ON_UNKNOWN_PROPERTIES`，可直接無縫還原為純 Java `record` 物件，無需在事件類上補任何 Jackson 註解。

---

## 4. 演進脈絡：為何從 `@EventBinding` 反射掃描改為顯式註冊？

本機制經歷過一次重要的架構重構：

| 比較面向 | 舊版：`@EventBinding` + `org.reflections` | 現行：`EventMessageConfiguration` 顯式註冊 |
| --- | --- | --- |
| **Clean Architecture 純粹度** | 事件類別需標註自訂 infra Annotation，核心層受基礎設施污染 | 事件為純 Java `record` + `BaseEvent` 介面，零框架與自訂標註依賴 |
| **啟動效能** | 啟動需掃描指定 package 下所有類別，隨專案擴大變慢 | 零反射掃描，直接 Map 註冊，啟動即時完成 |
| **編譯期安全與可讀性** | 透過字串與反射動態發現，IDE 難以追蹤事件清單 | 所有已註冊事件集中於單一 Configuration，一目了然且具型別檢查 |
| **GraalVM / AOT 友善度** | 反射掃描需額外設定 metadata | 顯式類別引用，天然相容 Spring AOT / Native Image |

---

## 5. 擴充指南：如何新增一個事件？

未來若要新增其他事件（例如 `MailBouncedEvent`），只需 **3 個步驟**：

1. **設定 Topic（`application.properties`）**：
   ```properties
   messaging.topics.mail-bounced=topic.mail-bounced
   ```
2. **建立純 Java Record 事件（`application.shared.event`）**：
   ```java
   public record MailBouncedEvent(
       String email,
       String reason,
       String targetId,
       String outboxMessageUuid
   ) implements BaseEvent {}
   ```
3. **於 `EventMessageConfiguration` 補上註冊**：
   ```java
   String bouncedTopic = topicProperties.getTopics().get("mail-bounced");
   if (bouncedTopic != null) {
       topicMapping.put(MailBouncedEvent.class, bouncedTopic);
   }
   ```
完成後，**Topic 路由解析**與 **Jackson 多型序列化/反序列化**即自動同步生效，無須修改 `EventTopicResolverAdapter` 或 `EventJsonCodec`。

---

## 6. 強化紀錄與進階演進參考 (Improvements & Future Evolution)

### 已完成強化
1. **回傳不可變 Map（Immutability）**：`EventMessageConfiguration` 已改為回傳 `Collections.unmodifiableMap(topicMapping)`，防止執行期被意外修改。
2. **設定缺失防禦與 Fail-Fast**：`TopicProperties` 已預設初始化 `topics = new HashMap<>()` 防止 `NullPointerException`；`EventMessageConfiguration` 缺少必要設定（`messaging.topics.send-mail`）時將直接拋出 `IllegalStateException` 阻止啟動。
3. **統一 `@Qualifier("eventTopicMapping")` 注入**：`EventTopicResolverAdapter` 與 `EventJsonCodec` 皆改以顯式 `@Qualifier("eventTopicMapping")` 注入，避免未來新增其他 `Map` Bean 時產生歧義。

### 未來演進參考（多事件規模擴展）
4. **模組化事件註冊（`List<EventTopicBinding>`）**：當事件數量成長至十種以上或多人並行開發多個子模組時，可改用集合注入達成零反射、符合 OCP 的分散註冊。完整設計藍圖請參閱 👉 **[模組化事件註冊設計參考 (`modular-event-registration-design.md`)](../planning/modular-event-registration-design.md)**。
