package com.example.demo.iface.event;

import org.apache.kafka.clients.consumer.ConsumerRecord;
import org.springframework.kafka.annotation.KafkaListener;
import org.springframework.kafka.support.KafkaHeaders;
import org.springframework.messaging.handler.annotation.Header;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;

import com.example.demo.application.port.EventIdempotentHelperPort;
import com.example.demo.application.service.MailApplicationService;
import com.example.demo.application.shared.command.SendMailCommand;
import com.example.demo.application.shared.event.MailSendRequestedEvent;
import com.example.demo.infra.event.codec.EventJsonCodec;

import lombok.extern.slf4j.Slf4j;

/**
 * 寄信事件 Kafka 消費者（支援 HIGH / NORMAL / BULK 三條獨立優先級通道）。
 *
 * <p>
 * 三個通道各自擁有獨立的 Consumer Group 與併發度（Concurrency），
 * 確保大流量批次行銷信（BULK）不會阻塞登入驗證碼（HIGH）等高優先通知信。
 * </p>
 */
@Slf4j
@Component
@Transactional(rollbackFor = Exception.class)
public class MailSendRequestedEventHandler {

	private final MailApplicationService applicationService;
	private final EventIdempotentHelperPort eventIdempotentHelper;
	private final EventJsonCodec eventJsonCodec;

	public MailSendRequestedEventHandler(MailApplicationService applicationService,
			EventIdempotentHelperPort eventIdempotentHelper, EventJsonCodec eventJsonCodec) {
		this.applicationService = applicationService;
		this.eventIdempotentHelper = eventIdempotentHelper;
		this.eventJsonCodec = eventJsonCodec;
	}

	/**
	 * 消費高優先級（HIGH）寄信事件（OTP、安全驗證等）
	 */
	@KafkaListener(
			topics = "${messaging.topics.send-mail-high}",
			groupId = "${messaging.consumer-group.send-mail-high}",
			concurrency = "${messaging.concurrency.send-mail-high:5}")
	public void handleHigh(ConsumerRecord<?, ?> data, @Header(KafkaHeaders.RECEIVED_TOPIC) String topic) {
		processRecord(data, topic);
	}

	/**
	 * 消費一般優先級（NORMAL）寄信事件（訂單、一般業務通知）
	 */
	@KafkaListener(
			topics = "${messaging.topics.send-mail-normal}",
			groupId = "${messaging.consumer-group.send-mail-normal}",
			concurrency = "${messaging.concurrency.send-mail-normal:3}")
	public void handleNormal(ConsumerRecord<?, ?> data, @Header(KafkaHeaders.RECEIVED_TOPIC) String topic) {
		processRecord(data, topic);
	}

	/**
	 * 消費低優先級（BULK）寄信事件（行銷電子報、批次報表）
	 */
	@KafkaListener(
			topics = "${messaging.topics.send-mail-bulk}",
			groupId = "${messaging.consumer-group.send-mail-bulk}",
			concurrency = "${messaging.concurrency.send-mail-bulk:1}")
	public void handleBulk(ConsumerRecord<?, ?> data, @Header(KafkaHeaders.RECEIVED_TOPIC) String topic) {
		processRecord(data, topic);
	}

	private void processRecord(ConsumerRecord<?, ?> data, String topic) {
		log.info("Topic: {}, EventData: {}", topic, data);
		MailSendRequestedEvent event = eventJsonCodec.unserialize((String) data.value(), MailSendRequestedEvent.class);

		if (event == null) {
			throw new IllegalArgumentException("無法反序列化寄信事件 Payload: " + data.value());
		}

		// 冪等機制，防止重複消費所帶來的副作用
		if (!eventIdempotentHelper.handleIdempotency(event)) {
			log.warn("Consume repeated: {}", event);
			return;
		}

		// 防腐轉換為寄信命令
		SendMailCommand command = new SendMailCommand(
				event.email(),
				event.subject(),
				event.content()
		);

		// 發出信件
		applicationService.sendMail(command);
		log.info("Kafka 消費成功! Topic:{}, Priority:{}, TargetId:{}", topic, event.priority(), event.targetId());
	}
}
