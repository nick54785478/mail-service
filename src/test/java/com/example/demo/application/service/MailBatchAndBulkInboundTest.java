package com.example.demo.application.service;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.util.List;
import java.util.Optional;

import org.apache.kafka.clients.consumer.ConsumerRecord;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import com.example.demo.application.port.EventIdempotentHelperPort;
import com.example.demo.application.port.EventTopicResolverPort;
import com.example.demo.application.port.MailClientPolicyResolverPort;
import com.example.demo.application.port.MailRateLimiterPort;
import com.example.demo.application.port.MailSenderPort;
import com.example.demo.application.port.MailTemplateGeneratorPort;
import com.example.demo.application.port.OutboxManagerPort;
import com.example.demo.application.port.SecretEncoderPort;
import com.example.demo.application.shared.command.PublishBatchMailCommand;
import com.example.demo.application.shared.command.PublishBatchMailCommand.BatchMailItem;
import com.example.demo.application.shared.command.SendMailCommand;
import com.example.demo.application.shared.dto.MailBatchAcceptedResult;
import com.example.demo.application.shared.dto.MailClientAuthPolicy;
import com.example.demo.application.shared.event.BulkMailInboundEvent;
import com.example.demo.application.shared.exception.MailClientDisabledException;
import com.example.demo.application.shared.vo.MailPriority;
import com.example.demo.iface.event.BulkInboundMailEventHandler;
import com.example.demo.infra.event.codec.EventJsonCodec;

/**
 * P3 批次寄信 API（P3-A）與 Kafka 事件直連（P3-B）單元測試。
 */
class MailBatchAndBulkInboundTest {

	private MailSenderPort mailSender;
	private OutboxManagerPort outboxManager;
	private EventTopicResolverPort topicResolver;
	private MailTemplateGeneratorPort templateGenerator;
	private MailRateLimiterPort rateLimiter;
	private MailClientPolicyResolverPort policyResolver;
	private SecretEncoderPort secretEncoder;
	private MailApplicationService mailService;

	private EventIdempotentHelperPort idempotentHelper;
	private EventJsonCodec eventJsonCodec;
	private BulkInboundMailEventHandler bulkInboundHandler;

	@BeforeEach
	void setUp() {
		mailSender = mock(MailSenderPort.class);
		outboxManager = mock(OutboxManagerPort.class);
		topicResolver = mock(EventTopicResolverPort.class);
		templateGenerator = mock(MailTemplateGeneratorPort.class);
		rateLimiter = mock(MailRateLimiterPort.class);
		policyResolver = mock(MailClientPolicyResolverPort.class);
		secretEncoder = mock(SecretEncoderPort.class);
		mailService = new MailApplicationService(
				mailSender, outboxManager, topicResolver, templateGenerator,
				rateLimiter, policyResolver, secretEncoder);

		idempotentHelper = mock(EventIdempotentHelperPort.class);
		eventJsonCodec = mock(EventJsonCodec.class);
		bulkInboundHandler = new BulkInboundMailEventHandler(
				mock(MailApplicationService.class), policyResolver, idempotentHelper, eventJsonCodec);
	}

	/**
	 * Feature: P3-A 批次寄信 API
	 * Scenario: 擁有 HIGH 權限的系統透過批次 API 寄信時，最高優先級仍被限制為 NORMAL（不搶佔 HIGH 通道）
	 *   Given "auth-service" 核准最高優先級為 HIGH 且 API Key 驗證通過
	 *   When 透過 publishBatchMailEvents 一次送出 2 筆請求（含 priority=HIGH 與 BULK）
	 *   Then 僅消耗 1 次系統限流配額、批次最高生效優先級為 NORMAL，並呼叫 generateOutboxMessages 批次寫入
	 */
	@Test
	void shouldCapBatchMailAtNormalAndWriteInBatch() {
		MailClientAuthPolicy policy = new MailClientAuthPolicy(
				"auth-service", MailPriority.HIGH, 300, 60L, true, "hash");
		when(policyResolver.resolvePolicy("auth-service")).thenReturn(Optional.of(policy));
		when(secretEncoder.matches("mk_ok", "hash")).thenReturn(true);
		when(topicResolver.resolveTopic(any())).thenReturn("topic.send-mail.normal");

		PublishBatchMailCommand cmd = new PublishBatchMailCommand("auth-service", "mk_ok", List.of(
				new BatchMailItem("u1@example.com", "S1", "<p>1</p>", "T1", MailPriority.HIGH),
				new BatchMailItem("u2@example.com", "S2", "<p>2</p>", "T2", MailPriority.BULK)
		));

		MailBatchAcceptedResult result = mailService.publishBatchMailEvents(cmd);

		assertEquals(2, result.acceptedCount());
		assertEquals(MailPriority.NORMAL, result.effectivePriority());
		verify(rateLimiter).checkAndAcquire("auth-service", null, 300, 60L);
		verify(outboxManager).generateOutboxMessages(eq("topic.send-mail.normal"), anyList());
	}

	/**
	 * Feature: P3-A 批次寄信 API
	 * Scenario: 已停權（Kill Switch）的系統呼叫批次寄信 API
	 *   Given "marketing-service" 的 enabled 狀態為 false
	 *   When 呼叫 publishBatchMailEvents
	 *   Then 應拋出 MailClientDisabledException 且不觸發限流或寫入 Outbox
	 */
	@Test
	void shouldRejectBatchMailWhenClientDisabled() {
		MailClientAuthPolicy policy = new MailClientAuthPolicy(
				"marketing-service", MailPriority.BULK, 50, 60L, false, "hash");
		when(policyResolver.resolvePolicy("marketing-service")).thenReturn(Optional.of(policy));

		PublishBatchMailCommand cmd = new PublishBatchMailCommand("marketing-service", "mk_key", List.of(
				new BatchMailItem("u1@example.com", "S1", "<p>1</p>", "T1", MailPriority.BULK)
		));

		assertThrows(MailClientDisabledException.class, () -> mailService.publishBatchMailEvents(cmd));
		verify(rateLimiter, never()).checkAndAcquire(any(), isNull(), any(), any());
		verify(outboxManager, never()).generateOutboxMessages(any(), anyList());
	}

	/**
	 * Feature: P3-B Kafka 事件直連消費（Pull-based 背壓）
	 * Scenario: 正常消費直連批次事件、驗證 Kill Switch 與冪等後實際寄信
	 *   Given 收到合法的 BulkMailInboundEvent，來源系統啟用中且首次消費
	 *   When BulkInboundMailEventHandler.handleBulkInbound 執行
	 *   Then 應通過治理檢查與冪等檢查並呼叫 MailApplicationService.sendMail
	 */
	@Test
	void shouldProcessValidBulkInboundEvent() {
		MailApplicationService mockAppSvc = mock(MailApplicationService.class);
		BulkInboundMailEventHandler handler = new BulkInboundMailEventHandler(
				mockAppSvc, policyResolver, idempotentHelper, eventJsonCodec);

		BulkMailInboundEvent event = new BulkMailInboundEvent(
				"marketing-service", "user@example.com", "EDM", "<p>Hello</p>", "EDM-1", "uuid-1");
		when(eventJsonCodec.unserialize("{}", BulkMailInboundEvent.class)).thenReturn(event);
		when(policyResolver.resolvePolicy("marketing-service")).thenReturn(Optional.of(
				new MailClientAuthPolicy("marketing-service", MailPriority.BULK, 50, 60L, true, "hash")));
		when(idempotentHelper.handleIdempotency(event)).thenReturn(true);

		handler.handleBulkInbound(new ConsumerRecord<>("topic.mail.inbound.bulk", 0, 0L, null, "{}"),
				"topic.mail.inbound.bulk");

		verify(mockAppSvc).sendMail(new SendMailCommand("user@example.com", "EDM", "<p>Hello</p>"));
	}

	/**
	 * Feature: P3-B Kafka 事件直連消費（Kill Switch 保護）
	 * Scenario: 來源系統已停權時略過直連事件不寄信
	 *   Given 來源系統 "marketing-service" 的 enabled 為 false
	 *   When BulkInboundMailEventHandler.handleBulkInbound 執行
	 *   Then 應直接略過該事件，不寫入冪等表亦不寄信
	 */
	@Test
	void shouldSkipBulkInboundEventWhenClientDisabled() {
		MailApplicationService mockAppSvc = mock(MailApplicationService.class);
		BulkInboundMailEventHandler handler = new BulkInboundMailEventHandler(
				mockAppSvc, policyResolver, idempotentHelper, eventJsonCodec);

		BulkMailInboundEvent event = new BulkMailInboundEvent(
				"marketing-service", "user@example.com", "EDM", "<p>Hello</p>", "EDM-1", "uuid-2");
		when(eventJsonCodec.unserialize("{}", BulkMailInboundEvent.class)).thenReturn(event);
		when(policyResolver.resolvePolicy("marketing-service")).thenReturn(Optional.of(
				new MailClientAuthPolicy("marketing-service", MailPriority.BULK, 50, 60L, false, "hash")));

		handler.handleBulkInbound(new ConsumerRecord<>("topic.mail.inbound.bulk", 0, 0L, null, "{}"),
				"topic.mail.inbound.bulk");

		verify(idempotentHelper, never()).handleIdempotency(any());
		verify(mockAppSvc, never()).sendMail(any(SendMailCommand.class));
	}

	/**
	 * Feature: P3-B Kafka 事件直連消費（無效格式直接進 DLT）
	 * Scenario: 反序列化失敗或缺少必填欄位時拋出 IllegalArgumentException
	 *   Given EventJsonCodec 回傳缺少 email 的事件
	 *   When BulkInboundMailEventHandler.handleBulkInbound 執行
	 *   Then 應拋出 IllegalArgumentException（由 KafkaConfiguration 直接送進 DLT 不做無意義重試）
	 */
	@Test
	void shouldThrowIllegalArgumentWhenInboundPayloadInvalid() {
		BulkMailInboundEvent invalid = new BulkMailInboundEvent(
				"marketing-service", "", "EDM", "<p>Hello</p>", "EDM-1", "uuid-3");
		when(eventJsonCodec.unserialize("bad", BulkMailInboundEvent.class)).thenReturn(invalid);

		assertThrows(IllegalArgumentException.class, () ->
				bulkInboundHandler.handleBulkInbound(
						new ConsumerRecord<>("topic.mail.inbound.bulk", 0, 0L, null, "bad"),
						"topic.mail.inbound.bulk"));
	}
}
