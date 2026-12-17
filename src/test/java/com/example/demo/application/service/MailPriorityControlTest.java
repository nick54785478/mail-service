package com.example.demo.application.service;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.util.Optional;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import com.example.demo.application.port.EventTopicResolverPort;
import com.example.demo.application.port.MailClientPolicyResolverPort;
import com.example.demo.application.port.MailRateLimiterPort;
import com.example.demo.application.port.MailSenderPort;
import com.example.demo.application.port.MailTemplateGeneratorPort;
import com.example.demo.application.port.OutboxManagerPort;
import com.example.demo.application.port.SecretEncoderPort;
import com.example.demo.application.shared.command.PublishAndSendMailCommand;
import com.example.demo.application.shared.dto.MailClientAuthPolicy;
import com.example.demo.application.shared.event.MailSendRequestedEvent;
import com.example.demo.application.shared.exception.MailClientDisabledException;
import com.example.demo.application.shared.exception.MailClientUnauthorizedException;
import com.example.demo.application.shared.vo.MailPriority;

/**
 * {@link MailApplicationService} 優先級控制與上游系統治理單元測試。
 */
class MailPriorityControlTest {

	private MailSenderPort mailSender;
	private OutboxManagerPort outboxManager;
	private EventTopicResolverPort topicResolver;
	private MailTemplateGeneratorPort templateGenerator;
	private MailRateLimiterPort rateLimiter;
	private MailClientPolicyResolverPort policyResolver;
	private SecretEncoderPort secretEncoderPort;
	private MailApplicationService service;

	@BeforeEach
	void setUp() {
		mailSender = mock(MailSenderPort.class);
		outboxManager = mock(OutboxManagerPort.class);
		topicResolver = mock(EventTopicResolverPort.class);
		templateGenerator = mock(MailTemplateGeneratorPort.class);
		rateLimiter = mock(MailRateLimiterPort.class);
		policyResolver = mock(MailClientPolicyResolverPort.class);
		secretEncoderPort = mock(SecretEncoderPort.class);

		service = new MailApplicationService(
				mailSender, outboxManager, topicResolver, templateGenerator,
				rateLimiter, policyResolver, secretEncoderPort);
	}

	/**
	 * Feature: 郵件優先級上限裁決
	 * Scenario: 行銷系統超權請求 HIGH 優先級時自動降級為 BULK
	 *   Given "marketing-service" 核准最高優先級為 BULK、配發 API Key 且專屬限流配額為 500/60s
	 *   When 該系統帶入正確 X-Api-Key 呼叫 publishSentMailEvent 並請求 priority=HIGH
	 *   Then 應套用專屬配額 500/60s，並將事件自動降級為 BULK 後寫入 Outbox
	 */
	@Test
	void shouldDowngradePriorityWhenClientRequestsAboveMaxAllowed() throws Exception {
		MailClientAuthPolicy policy = new MailClientAuthPolicy(
				"marketing-service", MailPriority.BULK, 500, 60L, true, "mkt_key_hash");
		when(policyResolver.resolvePolicy("marketing-service")).thenReturn(Optional.of(policy));
		when(secretEncoderPort.matches("mk_mkt_key", "mkt_key_hash")).thenReturn(true);
		when(topicResolver.resolveTopic(any())).thenReturn("topic.send-mail.bulk");

		PublishAndSendMailCommand cmd = new PublishAndSendMailCommand(
				"user@example.com", "促銷信", "<p>優惠</p>", "MKT-001", "marketing-service", "mk_mkt_key", MailPriority.HIGH);

		service.publishSentMailEvent(cmd);

		verify(rateLimiter).checkAndAcquire("marketing-service", "user@example.com", 500, 60L);

		ArgumentCaptor<MailSendRequestedEvent> eventCaptor = ArgumentCaptor.forClass(MailSendRequestedEvent.class);
		verify(outboxManager).generateOutboxMessage(eq("topic.send-mail.bulk"), eventCaptor.capture());
		assertEquals(MailPriority.BULK, eventCaptor.getValue().priority());
		assertEquals(3, eventCaptor.getValue().priorityRank());
	}

	/**
	 * Feature: 郵件優先級上限裁決
	 * Scenario: 核准 HIGH 權限的認證系統成功發送 HIGH 優先級信件並通過 API Key 驗證
	 *   Given "auth-service" 核准最高優先級為 HIGH 且設定了直連 API Key 雜湊
	 *   When 呼叫 publishSentMailEvent 帶入正確 X-Api-Key 與 priority=HIGH
	 *   Then 應通過驗證並保留 HIGH 優先級寫入 Outbox
	 */
	@Test
	void shouldAllowHighPriorityWhenAuthorizedAndApiKeyValid() throws Exception {
		String rawKey = "mk_secret_valid_key_123";
		String hash = "hashed_valid_key";
		MailClientAuthPolicy policy = new MailClientAuthPolicy(
				"auth-service", MailPriority.HIGH, 300, 60L, true, hash);
		when(policyResolver.resolvePolicy("auth-service")).thenReturn(Optional.of(policy));
		when(secretEncoderPort.matches(rawKey, hash)).thenReturn(true);
		when(topicResolver.resolveTopic(any())).thenReturn("topic.send-mail.high");

		PublishAndSendMailCommand cmd = new PublishAndSendMailCommand(
				"user@example.com", "驗證碼", "<p>123456</p>", "OTP-001", "auth-service", rawKey, MailPriority.HIGH);

		service.publishSentMailEvent(cmd);

		ArgumentCaptor<MailSendRequestedEvent> eventCaptor = ArgumentCaptor.forClass(MailSendRequestedEvent.class);
		verify(outboxManager).generateOutboxMessage(eq("topic.send-mail.high"), eventCaptor.capture());
		assertEquals(MailPriority.HIGH, eventCaptor.getValue().priority());
		assertEquals(1, eventCaptor.getValue().priorityRank());
	}

	/**
	 * Feature: 上游系統緊急停權 (Kill Switch)
	 * Scenario: 已停權的上游系統呼叫寄信 API
	 *   Given "bad-service" 的 enabled 狀態為 false
	 *   When 呼叫 publishSentMailEvent
	 *   Then 應立即拋出 MailClientDisabledException 且不觸發限流或寫入 Outbox
	 */
	@Test
	void shouldRejectWhenClientDisabledByKillSwitch() {
		MailClientAuthPolicy policy = new MailClientAuthPolicy(
				"bad-service", MailPriority.NORMAL, null, null, false, null);
		when(policyResolver.resolvePolicy("bad-service")).thenReturn(Optional.of(policy));

		PublishAndSendMailCommand cmd = new PublishAndSendMailCommand(
				"user@example.com", "測試", "<p>hi</p>", null, "bad-service", null, MailPriority.NORMAL);

		assertThrows(MailClientDisabledException.class, () -> service.publishSentMailEvent(cmd));
		verify(rateLimiter, never()).checkAndAcquire(any(), any(), any(), any());
		verify(outboxManager, never()).generateOutboxMessage(any(), any());
	}

	/**
	 * Feature: 直連模式 API Key 防冒充驗證
	 * Scenario: 提供錯誤的 X-Api-Key 時拒絕存取
	 *   Given "auth-service" 設定了直連 API Key 雜湊
	 *   When 呼叫端帶入錯誤的 X-Api-Key
	 *   Then 應拋出 MailClientUnauthorizedException 且不寫入 Outbox
	 */
	@Test
	void shouldRejectWhenApiKeyInvalid() {
		String hash = "hashed_real_key";
		MailClientAuthPolicy policy = new MailClientAuthPolicy(
				"auth-service", MailPriority.HIGH, null, null, true, hash);
		when(policyResolver.resolvePolicy("auth-service")).thenReturn(Optional.of(policy));
		when(secretEncoderPort.matches("mk_wrong_key", hash)).thenReturn(false);

		PublishAndSendMailCommand cmd = new PublishAndSendMailCommand(
				"user@example.com", "測試", "<p>hi</p>", null, "auth-service", "mk_wrong_key", MailPriority.HIGH);

		assertThrows(MailClientUnauthorizedException.class, () -> service.publishSentMailEvent(cmd));
		verify(outboxManager, never()).generateOutboxMessage(any(), any());
	}

	/**
	 * Feature: 上游系統嚴格模式與寬鬆模式
	 * Scenario: 嚴格模式下未註冊 APP_ID 應被拒絕；寬鬆模式下最高降級為 NORMAL
	 *   Given "unregistered-app" 查無治理設定
	 *   When strictMode=true 時應拋出 MailClientDisabledException；strictMode=false 且請求 HIGH 時應降級為 NORMAL
	 *   Then 系統應依模式正確攔截或降級
	 */
	@Test
	void shouldEnforceStrictModeAndFallbackNormalInLenientMode() throws Exception {
		when(policyResolver.resolvePolicy("unregistered-app")).thenReturn(Optional.empty());
		when(policyResolver.isStrictMode()).thenReturn(true);

		PublishAndSendMailCommand cmd = new PublishAndSendMailCommand(
				"user@example.com", "測試", "<p>hi</p>", null, "unregistered-app", null, MailPriority.HIGH);

		assertThrows(MailClientDisabledException.class, () -> service.publishSentMailEvent(cmd));

		// 切換為寬鬆模式
		when(policyResolver.isStrictMode()).thenReturn(false);
		when(topicResolver.resolveTopic(any())).thenReturn("topic.send-mail.normal");

		service.publishSentMailEvent(cmd);

		ArgumentCaptor<MailSendRequestedEvent> eventCaptor = ArgumentCaptor.forClass(MailSendRequestedEvent.class);
		verify(outboxManager).generateOutboxMessage(eq("topic.send-mail.normal"), eventCaptor.capture());
		assertEquals(MailPriority.NORMAL, eventCaptor.getValue().priority());
	}
}
