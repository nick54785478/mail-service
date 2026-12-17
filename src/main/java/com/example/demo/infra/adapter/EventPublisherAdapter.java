package com.example.demo.infra.adapter;

import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;

import org.springframework.kafka.core.KafkaTemplate;
import org.springframework.kafka.support.SendResult;
import org.springframework.stereotype.Component;

import com.example.demo.application.port.EventPublisherPort;
import com.example.demo.application.shared.command.PublishEventCommand;

import io.micrometer.common.util.StringUtils;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;

/**
 * {@link EventPublisherPort} 的 Apache Kafka 適配器實作。
 *
 * <p>
 * 透過 {@link KafkaTemplate} 將事件發送至指定 Topic，並同步等待 Kafka Broker 回傳 ACK，
 * 避免非同步送出失敗時誤將 Outbox 紀錄標記為 {@code SENT} 而遺失事件。
 * </p>
 */
@Slf4j
@Component
@RequiredArgsConstructor
class EventPublisherAdapter implements EventPublisherPort {

	/**
	 * 等待 Kafka Broker ACK 的逾時上限（秒）
	 */
	private static final long SEND_TIMEOUT_SECONDS = 10L;

	/**
	 * Spring Kafka 訊息發送模板
	 */
	private final KafkaTemplate<String, String> kafkaTemplate;

	/**
	 * 發布單筆事件並同步等待 Broker ACK 確認。
	 *
	 * @param event 發布事件命令（含目標 Topic、可選分區 Key 與 JSON Payload）
	 * @throws IllegalStateException 當等待 ACK 逾時、執行緒被中斷或 Broker 發布失敗時拋出
	 */
	@Override
	public void publish(PublishEventCommand event) {
		try {
			CompletableFuture<SendResult<String, String>> future;
			if (StringUtils.isNotBlank(event.partitionIndex())) {
				future = kafkaTemplate.send(event.topic(), event.partitionIndex(), event.event());
			} else {
				future = kafkaTemplate.send(event.topic(), event.event());
			}
			// 等待 Kafka Broker 回傳 ACK，避免非同步傳送失敗卻誤判為成功
			future.get(SEND_TIMEOUT_SECONDS, TimeUnit.SECONDS);
			log.debug("發布事件成功 Topic:{}，Message: {}", event.topic(), event.event());
		} catch (InterruptedException e) {
			Thread.currentThread().interrupt();
			throw new IllegalStateException("發布事件至 Kafka 時執行緒被中斷, topic=" + event.topic(), e);
		} catch (Exception e) {
			throw new IllegalStateException("發布事件至 Kafka 失敗, topic=" + event.topic(), e);
		}
	}

	/**
	 * 依序批次發布多筆事件（每筆皆同步確認 Broker ACK）。
	 *
	 * @param commands 欲發布的事件命令列表
	 */
	@Override
	public void publish(List<PublishEventCommand> commands) {
		commands.forEach(this::publish);
	}
}
