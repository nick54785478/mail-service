package com.example.demo.iface.event;

import java.util.Optional;

import org.apache.kafka.clients.consumer.ConsumerRecord;
import org.springframework.kafka.annotation.KafkaListener;
import org.springframework.kafka.support.KafkaHeaders;
import org.springframework.messaging.handler.annotation.Header;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;

import com.example.demo.application.port.EventIdempotentHelperPort;
import com.example.demo.application.port.MailClientPolicyResolverPort;
import com.example.demo.application.service.MailApplicationService;
import com.example.demo.application.shared.command.SendMailCommand;
import com.example.demo.application.shared.dto.MailClientAuthPolicy;
import com.example.demo.application.shared.event.BulkMailInboundEvent;
import com.example.demo.infra.event.codec.EventJsonCodec;

import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;

/**
 * P3-B 上游系統直連 Kafka 批次寄信事件消費者（Pull-based 背壓模式）。
 *
 * <p>
 * 監聽 {@code topic.mail.inbound.bulk}（{@code concurrency=1}、{@code max.poll.records=20}），
 * 由 {@code mail-service} 依自身消化能力平穩拉取，徹底消除大流量非同步上游撞擊 HTTP 429 的問題。
 * 消費前仍嚴格執行：
 * <ol>
 * <li>欄位基本檢核（缺 {@code email}/{@code subject}/{@code content} 直接拋 {@link IllegalArgumentException} 進 DLT）</li>
 * <li>上游治理策略檢查（嚴格模式與 Kill Switch 停權）</li>
 * <li>資料庫複合主鍵 {@code INSERT IGNORE} 原子冪等檢查</li>
 * </ol>
 * </p>
 */
@Slf4j
@Component
@RequiredArgsConstructor
@Transactional(rollbackFor = Exception.class)
public class BulkInboundMailEventHandler {

	private final MailApplicationService applicationService;
	private final MailClientPolicyResolverPort clientPolicyResolver;
	private final EventIdempotentHelperPort eventIdempotentHelper;
	private final EventJsonCodec eventJsonCodec;

	/**
	 * 消費上游直連投遞的批次寄信事件。
	 *
	 * @param data  Kafka 消費紀錄
	 * @param topic 來源 Topic 名稱
	 */
	@KafkaListener(
			topics = "${messaging.topics.mail-inbound-bulk}",
			groupId = "${messaging.consumer-group.mail-inbound-bulk}",
			concurrency = "${messaging.concurrency.mail-inbound-bulk:1}",
			containerFactory = "bulkInboundKafkaListenerContainerFactory")
	public void handleBulkInbound(ConsumerRecord<?, ?> data, @Header(KafkaHeaders.RECEIVED_TOPIC) String topic) {
		log.info("[BulkInbound] 收到直連批次事件 Topic: {}", topic);
		BulkMailInboundEvent event = eventJsonCodec.unserialize((String) data.value(), BulkMailInboundEvent.class);
		if (event == null || isBlank(event.email()) || isBlank(event.subject()) || isBlank(event.content())) {
			throw new IllegalArgumentException("無效的直連批次寄信事件 Payload: " + data.value());
		}

		// 1. 檢核上游系統治理策略（Kill Switch 與嚴格模式）
		Optional<MailClientAuthPolicy> policyOpt = clientPolicyResolver.resolvePolicy(event.appId());
		if (policyOpt.isEmpty() && clientPolicyResolver.isStrictMode()) {
			throw new IllegalArgumentException("直連事件來源系統未註冊（嚴格模式）: appId=" + event.appId());
		}
		if (policyOpt.isPresent() && !policyOpt.get().enabled()) {
			log.warn("[BulkInbound] 上游系統已停權 (Kill Switch)，略過事件。appId={}, uuid={}",
					event.appId(), event.outboxMessageUuid());
			return;
		}

		// 2. 原子冪等檢查，防止重複寄信
		if (!eventIdempotentHelper.handleIdempotency(event)) {
			log.warn("[BulkInbound] 重複消費已略過: appId={}, uuid={}", event.appId(), event.outboxMessageUuid());
			return;
		}

		// 3. 實際寄信（內部自動套用 base_layout.html）
		SendMailCommand command = new SendMailCommand(event.email(), event.subject(), event.content());
		applicationService.sendMail(command);
		log.info("[BulkInbound] 直連批次事件寄信成功! Topic={}, appId={}, targetId={}",
				topic, event.appId(), event.targetId());
	}

	private static boolean isBlank(String value) {
		return value == null || value.isBlank();
	}
}
