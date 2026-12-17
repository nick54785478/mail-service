# 模組化事件註冊設計參考 (Modular Event Registration)

> **適用時機**：當系統演進為大型微服務或模組化單體（Modular Monolith），事件種類成長至數十種以上，單一 `EventMessageConfiguration` 集中註冊開始變得臃腫或容易產生多人開發的 Git 合併衝突時。  
> **關聯文件**：[`event-topic-registration-design.md`](../architecture/event-topic-registration-design.md)

---

## 1. 設計核心理念 (Core Idea)

在維持 **Clean Architecture（事件本體零框架註解）** 與 **零反射掃描（啟動快、支援 AOT）** 的前提下，利用 Spring 容器原生的**集合注入（Collection Injection）**機制：

- 定義一個輕量的註冊描述物件 `EventTopicBinding`（Java `record`）。
- 各業務子模組在各自的 `@Configuration` 中宣告 `@Bean EventTopicBinding`（或 `List<EventTopicBinding>`）。
- 集中式的 `EventMessageConfiguration` 只需注入 `List<EventTopicBinding>`，自動彙整成不可變的 `eventTopicMapping` Bean，並執行重複檢查與 Fail-Fast 驗證。

```mermaid
flowchart LR
    subgraph SubModules["各業務子模組 Configuration"]
        M1["MailEventRegistrationConfig<br/>@Bean EventTopicBinding(MailSendRequestedEvent, 'send-mail')"]
        M2["BounceEventRegistrationConfig<br/>@Bean EventTopicBinding(MailBouncedEvent, 'mail-bounced')"]
        M3["AuditEventRegistrationConfig<br/>@Bean EventTopicBinding(MailAuditedEvent, 'mail-audited')"]
    end

    TP["TopicProperties<br/>(messaging.topics.*)"] --> EMC
    M1 -->|"Spring Collection Injection<br/>List&lt;EventTopicBinding&gt;"| EMC["EventMessageConfiguration<br/>彙整 + 衝突檢查 + Fail-Fast"]
    M2 --> EMC
    M3 --> EMC

    EMC -->|"Unmodifiable Map Bean<br/>eventTopicMapping"| RESOLVER["EventTopicResolverAdapter"]
    EMC -->|"Unmodifiable Map Bean<br/>eventTopicMapping"| CODEC["EventJsonCodec<br/>(自動 registerSubtypes)"]
```

---

## 2. 參考實作藍圖 (Reference Implementation)

### 2.1 定義註冊描述物件 (`config.registration.EventTopicBinding`)

```java
package com.example.demo.config.registration;

import java.util.Objects;

import com.example.demo.application.shared.event.BaseEvent;

/**
 * 單一事件類別與設定檔 Topic Key 的綁定描述。
 *
 * @param eventType 實作 {@link BaseEvent} 的事件類別
 * @param topicKey  對應 {@code messaging.topics.<topicKey>} 的鍵值
 */
public record EventTopicBinding(
		Class<? extends BaseEvent> eventType,
		String topicKey
) {
	public EventTopicBinding {
		Objects.requireNonNull(eventType, "eventType 不可為 null");
		if (topicKey == null || topicKey.isBlank()) {
			throw new IllegalArgumentException("topicKey 不可為空白");
		}
	}
}
```

### 2.2 各業務模組各自註冊（無需修改共用設定檔）

```java
@Configuration
public class MailEventRegistrationConfiguration {

	@Bean
	public EventTopicBinding mailSendRequestedBinding() {
		return new EventTopicBinding(MailSendRequestedEvent.class, "send-mail");
	}
}
```

> 若單一模組有多個事件，也可改定義 `EventTopicBindingContributor` 介面回傳 `List<EventTopicBinding>`，由總管統一展開。

### 2.3 `EventMessageConfiguration` 統一彙整與檢核

```java
@Slf4j
@Configuration
@EnableConfigurationProperties(TopicProperties.class)
public class EventMessageConfiguration {

	@Bean("eventTopicMapping")
	public Map<Class<? extends BaseEvent>, String> eventTopicMapping(
			TopicProperties topicProperties,
			List<EventTopicBinding> bindings) {

		Map<Class<? extends BaseEvent>, String> mapping = new HashMap<>();

		for (EventTopicBinding binding : bindings) {
			String topic = topicProperties.getTopics().get(binding.topicKey());
			if (topic == null || topic.isBlank()) {
				throw new IllegalStateException(
						"缺少事件 Topic 設定: messaging.topics." + binding.topicKey()
								+ " (event=" + binding.eventType().getName() + ")");
			}

			String previous = mapping.putIfAbsent(binding.eventType(), topic);
			if (previous != null) {
				throw new IllegalStateException(
						"事件類別重複註冊: " + binding.eventType().getName()
								+ " (已綁定=" + previous + ", 衝突=" + topic + ")");
			}

			log.info("[EventMessageConfiguration] {} -> topic [{}]",
					binding.eventType().getSimpleName(), topic);
		}

		log.info("[EventMessageConfiguration] 初始化完成，共 {} 個事件映射", mapping.size());
		return Collections.unmodifiableMap(mapping);
	}
}
```

---

## 3. 設計優勢與防呆特性

| 特性 | 說明 |
| --- | --- |
| **符合開放封閉原則 (OCP)** | 新增事件只需在所屬模組新增一個 `@Bean EventTopicBinding`，完全不需修改既有 `EventMessageConfiguration` |
| **零框架污染核心層** | `BaseEvent` 與所有事件 `record` 依然完全純淨，不需加任何 Annotation |
| **零反射、AOT 友善** | 透過 Spring DI 集合注入彙整，無啟動期 Classpath 掃描成本 |
| **內建衝突偵測** | 透過 `putIfAbsent` 檢查，若不同模組誤將同一事件類別重複註冊，啟動時立即 Fail-Fast |
| **下游完全無感** | 對外仍輸出同一個 `@Bean("eventTopicMapping")` 不可變 Map，`EventTopicResolverAdapter` 與 `EventJsonCodec` 零改動 |

---

## 4. 何時從現行方案遷移至此架構？

- **目前階段（1 ~ 5 種事件）**：維持現行 `EventMessageConfiguration` 直接 `put(...)` 最簡潔直觀，無須過度設計。
- **建議遷移門檻**：
  - 事件種類超過 **10 種**，或
  - 專案拆分為多個子模組（如 `mail`、`notification`、`billing`）由不同成員並行開發時。
- **遷移成本極低**：只需新增 `EventTopicBinding` 並調整 `EventMessageConfiguration` 注入 `List<EventTopicBinding>`，其餘程式碼與測試皆不需更動。
