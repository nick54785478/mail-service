package com.example.demo.infra.adapter;

import java.util.List;
import java.util.Optional;

import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import com.example.demo.application.port.OutboxManagerPort;
import com.example.demo.application.shared.event.BaseEvent;
import com.example.demo.infra.event.codec.EventJsonCodec;
import com.example.demo.infra.persistence.outbox.command.CreateOutboxMessageCommand;
import com.example.demo.infra.persistence.outbox.entity.OutboxMessage;
import com.example.demo.infra.persistence.outbox.repository.OutboxMessageRepository;

import lombok.AllArgsConstructor;
import lombok.extern.slf4j.Slf4j;

/**
 * {@link OutboxManagerPort} 的 JPA 適配器實作。
 *
 * <p>
 * 負責將應用層事件透過 {@link EventJsonCodec} 序列化為含多型 {@code type} 標記的 JSON，
 * 並連同排隊優先級（{@code priorityRank}）持久化至 {@code OUTBOX_MESSAGE} 主表，
 * 由背景排程非同步轉發至 Message Broker。
 * </p>
 */
@Slf4j
@Component
@AllArgsConstructor
class OutboxManagerAdapter implements OutboxManagerPort {

	/**
	 * 事件多型 JSON 編解碼器
	 */
	private EventJsonCodec eventDataTransformer;

	/**
	 * Outbox 主表 JPA Repository
	 */
	private OutboxMessageRepository outboxMessageRepository;

	/**
	 * 建立並持久化 {@link OutboxMessage}（初始狀態 {@code INITIAL}，若相同 UUID 已存在則冪等略過）。
	 *
	 * @param topic 目標訊息主題（Kafka Topic）
	 * @param event 欲寫入 Outbox 的事件實例
	 */
	@Transactional(propagation = Propagation.REQUIRED)
	@Override
	public void generateOutboxMessage(String topic, BaseEvent event) {
		Optional<OutboxMessage> optional = outboxMessageRepository.findByUuid(event.outboxMessageUuid());

		if (optional.isPresent()) {
			return;
		}

		OutboxMessage outboxMessage = new OutboxMessage();
		// 建立 OutboxMessage（帶入事件優先級排序值以支援高優先級優先出隊）
		CreateOutboxMessageCommand command = CreateOutboxMessageCommand.builder()
				.outboxMessageUuid(event.outboxMessageUuid())
				.topic(topic)
				.targetId(event.targetId())
				.className(event.getClass().getName())
				.body(eventDataTransformer.serialize(event))
				.userId("System")
				.priority(event.priorityRank())
				.build();
		outboxMessage.create(command);
		outboxMessageRepository.saveAndFlush(outboxMessage);
	}

	/**
	 * 批次建立並持久化多筆 {@link OutboxMessage}（減少資料庫往返次數）。
	 *
	 * @param topic  目標訊息主題（Kafka Topic）
	 * @param events 欲寫入 Outbox 的事件清單
	 */
	@Transactional(propagation = Propagation.REQUIRED)
	@Override
	public void generateOutboxMessages(String topic, List<? extends BaseEvent> events) {
		if (events == null || events.isEmpty()) {
			return;
		}
		List<OutboxMessage> entities = events.stream().map(event -> {
			OutboxMessage outboxMessage = new OutboxMessage();
			CreateOutboxMessageCommand command = CreateOutboxMessageCommand.builder()
					.outboxMessageUuid(event.outboxMessageUuid())
					.topic(topic)
					.targetId(event.targetId())
					.className(event.getClass().getName())
					.body(eventDataTransformer.serialize(event))
					.userId("System")
					.priority(event.priorityRank())
					.build();
			outboxMessage.create(command);
			return outboxMessage;
		}).toList();
		outboxMessageRepository.saveAllAndFlush(entities);
	}

	/**
	 * 將指定事件的 {@link OutboxMessage} 狀態更新為已發布（{@code SENT}）。
	 *
	 * @param event 已完成發布的事件實例
	 */
	@Transactional
	@Override
	public void updateStatusAfterPublished(BaseEvent event) {
		// 更新狀態為: 已發布
		outboxMessageRepository.findByUuid(event.outboxMessageUuid()).ifPresent(outboxMessage -> {
			outboxMessage.publish();
			outboxMessageRepository.saveAndFlush(outboxMessage);
		});
	}
}
