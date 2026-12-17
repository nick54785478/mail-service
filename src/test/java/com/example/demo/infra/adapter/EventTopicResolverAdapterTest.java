package com.example.demo.infra.adapter;

import static org.junit.jupiter.api.Assertions.assertEquals;

import java.util.EnumMap;
import java.util.Map;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import com.example.demo.application.shared.event.BaseEvent;
import com.example.demo.application.shared.event.MailSendRequestedEvent;
import com.example.demo.application.shared.vo.MailPriority;

/**
 * {@link EventTopicResolverAdapter} 多優先級路由單元測試。
 */
class EventTopicResolverAdapterTest {

	private EventTopicResolverAdapter adapter;

	@BeforeEach
	void setUp() {
		Map<Class<? extends BaseEvent>, String> defaultMapping = Map.of(
				MailSendRequestedEvent.class, "topic.send-mail.normal"
		);
		Map<MailPriority, String> priorityMapping = new EnumMap<>(MailPriority.class);
		priorityMapping.put(MailPriority.HIGH, "topic.send-mail.high");
		priorityMapping.put(MailPriority.NORMAL, "topic.send-mail.normal");
		priorityMapping.put(MailPriority.BULK, "topic.send-mail.bulk");

		adapter = new EventTopicResolverAdapter(defaultMapping, priorityMapping);
	}

	/**
	 * Feature: 郵件事件多優先級 Topic 路由
	 * Scenario: 依據 MailSendRequestedEvent 的優先級分流至對應 Kafka Topic
	 *   Given 系統已配置 HIGH / NORMAL / BULK 三條獨立 Topic
	 *   When 分別解析 HIGH、NORMAL、BULK 與預設（null）優先級的事件
	 *   Then 應各自路由至 topic.send-mail.high、topic.send-mail.normal、topic.send-mail.bulk
	 */
	@Test
	void shouldResolveTopicByMailPriority() {
		MailSendRequestedEvent high = new MailSendRequestedEvent("a@b.com", "s", "c", "1", MailPriority.HIGH);
		MailSendRequestedEvent normal = new MailSendRequestedEvent("a@b.com", "s", "c", "2", MailPriority.NORMAL);
		MailSendRequestedEvent bulk = new MailSendRequestedEvent("a@b.com", "s", "c", "3", MailPriority.BULK);
		MailSendRequestedEvent defaultPriority = new MailSendRequestedEvent("a@b.com", "s", "c", "4");

		assertEquals("topic.send-mail.high", adapter.resolveTopic(high));
		assertEquals("topic.send-mail.normal", adapter.resolveTopic(normal));
		assertEquals("topic.send-mail.bulk", adapter.resolveTopic(bulk));
		assertEquals("topic.send-mail.normal", adapter.resolveTopic(defaultPriority));
	}
}
