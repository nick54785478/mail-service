package com.example.demo.config.config;

import java.util.Collections;
import java.util.EnumMap;
import java.util.HashMap;
import java.util.Map;

import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

import com.example.demo.application.shared.event.BaseEvent;
import com.example.demo.application.shared.event.MailSendRequestedEvent;
import com.example.demo.application.shared.vo.MailPriority;
import com.example.demo.config.properties.TopicProperties;

import lombok.extern.slf4j.Slf4j;

/**
 * 系統事件消息配置類 (Event Message Configuration)。
 *
 * <p>
 * 本類別負責在系統啟動時，將業務事件與 {@link TopicProperties} 中定義的實際消息 Topic 進行映射，
 * 並建立 {@link MailPriority} 對應的多優先級 Topic 路由表（HIGH / NORMAL / BULK）。
 * </p>
 */
@Slf4j
@Configuration
@EnableConfigurationProperties(TopicProperties.class)
public class EventMessageConfiguration {

	/**
	 * 事件類別 → 預設 Topic 映射表
	 */
	private final Map<Class<? extends BaseEvent>, String> topicMapping = new HashMap<>();

	/**
	 * 生成事件類別到預設 Topic 的不可變映射表 Bean（同時供 {@code EventJsonCodec} 自動註冊多型子類）。
	 *
	 * @param topicProperties 配置檔中讀取的 Topic 映射
	 * @return 不可變的事件類別 → Topic 映射表
	 */
	@Bean("eventTopicMapping")
	public Map<Class<? extends BaseEvent>, String> eventTopicMapping(TopicProperties topicProperties) {

		String sendMailTopic = topicProperties.getTopics().get("send-mail");
		if (sendMailTopic == null || sendMailTopic.isBlank()) {
			throw new IllegalStateException("[EventMessageConfiguration] 缺少必要設定: messaging.topics.send-mail");
		}
		topicMapping.put(MailSendRequestedEvent.class, sendMailTopic);
		log.info("[EventMessageConfiguration] {} -> default topic [{}]",
				MailSendRequestedEvent.class.getSimpleName(), sendMailTopic);

		log.info("[EventMessageConfiguration] 初始化完成，共 {} 個事件映射", topicMapping.size());
		return Collections.unmodifiableMap(topicMapping);
	}

	/**
	 * 生成郵件優先級（HIGH / NORMAL / BULK）到 Kafka Topic 的不可變映射表 Bean。
	 *
	 * @param topicProperties 配置檔中讀取的 Topic 映射
	 * @return 不可變的 {@link MailPriority} → Topic 映射表
	 */
	@Bean("mailPriorityTopicMapping")
	public Map<MailPriority, String> mailPriorityTopicMapping(TopicProperties topicProperties) {
		Map<String, String> topics = topicProperties.getTopics();
		String fallback = topics.get("send-mail");

		Map<MailPriority, String> priorityMap = new EnumMap<>(MailPriority.class);
		priorityMap.put(MailPriority.HIGH, resolveOrFallback(topics, "send-mail-high", fallback));
		priorityMap.put(MailPriority.NORMAL, resolveOrFallback(topics, "send-mail-normal", fallback));
		priorityMap.put(MailPriority.BULK, resolveOrFallback(topics, "send-mail-bulk", fallback));

		priorityMap.forEach((priority, topic) ->
				log.info("[EventMessageConfiguration] MailPriority.{} -> topic [{}]", priority, topic));

		return Collections.unmodifiableMap(priorityMap);
	}

	/**
	 * 取得事件類別 → Topic 的不可變映射表。
	 *
	 * @return 不可變的事件映射表
	 */
	public Map<Class<? extends BaseEvent>, String> getTopicMapping() {
		return Collections.unmodifiableMap(topicMapping);
	}

	private static String resolveOrFallback(Map<String, String> topics, String key, String fallback) {
		String topic = topics.get(key);
		if (topic != null && !topic.isBlank()) {
			return topic;
		}
		if (fallback != null && !fallback.isBlank()) {
			return fallback;
		}
		throw new IllegalStateException("[EventMessageConfiguration] 缺少必要設定: messaging.topics." + key);
	}
}
