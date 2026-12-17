package com.example.demo.infra.adapter;

import java.util.Map;

import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.stereotype.Component;

import com.example.demo.application.port.EventTopicResolverPort;
import com.example.demo.application.shared.event.BaseEvent;
import com.example.demo.application.shared.event.MailSendRequestedEvent;
import com.example.demo.application.shared.vo.MailPriority;

/**
 * {@link EventTopicResolverPort} 的基礎設施適配器實作。
 *
 * <p>
 * 透過 {@code EventMessageConfiguration} 於啟動期建立的不可變映射表解析目標 Topic：
 * <ul>
 * <li>若事件為 {@link MailSendRequestedEvent}，優先依裁決後的 {@link MailPriority}（HIGH / NORMAL / BULK）
 * 動態路由至對應的優先級 Topic。</li>
 * <li>其他事件則依類別查找預設的 {@code eventTopicMapping}。</li>
 * </ul>
 * </p>
 */
@Component
class EventTopicResolverAdapter implements EventTopicResolverPort {

	/**
	 * 事件類型 → 預設 Topic 不可變映射表
	 */
	private final Map<Class<? extends BaseEvent>, String> topicMapping;

	/**
	 * 郵件優先級 → Topic 不可變映射表（HIGH / NORMAL / BULK）
	 */
	private final Map<MailPriority, String> mailPriorityTopicMapping;

	/**
	 * 建構子：顯式注入 {@code eventTopicMapping} 與 {@code mailPriorityTopicMapping}。
	 *
	 * @param topicMapping             事件類別預設 Topic 映射表
	 * @param mailPriorityTopicMapping 郵件優先級 Topic 映射表
	 */
	public EventTopicResolverAdapter(
			@Qualifier("eventTopicMapping") Map<Class<? extends BaseEvent>, String> topicMapping,
			@Qualifier("mailPriorityTopicMapping") Map<MailPriority, String> mailPriorityTopicMapping) {
		this.topicMapping = topicMapping;
		this.mailPriorityTopicMapping = mailPriorityTopicMapping;
	}

	/**
	 * 根據事件實例及其優先級解析目標 Topic。
	 *
	 * @param event 事件實例
	 * @return 對應的 Topic 名稱；若未配置則回傳 {@code null}
	 */
	@Override
	public String resolveTopic(BaseEvent event) {
		if (event instanceof MailSendRequestedEvent mailEvent && mailPriorityTopicMapping != null) {
			String priorityTopic = mailPriorityTopicMapping.get(mailEvent.priority());
			if (priorityTopic != null && !priorityTopic.isBlank()) {
				return priorityTopic;
			}
		}
		return topicMapping.get(event.getClass());
	}
}
