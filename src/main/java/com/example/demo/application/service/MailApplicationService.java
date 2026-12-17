package com.example.demo.application.service;

import java.io.IOException;
import java.io.InputStream;
import java.util.HashMap;
import java.util.Map;
import java.util.Optional;

import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import com.example.demo.application.port.EventTopicResolverPort;
import com.example.demo.application.port.MailClientPolicyResolverPort;
import com.example.demo.application.port.MailRateLimiterPort;
import com.example.demo.application.port.MailSenderPort;
import com.example.demo.application.port.MailTemplateGeneratorPort;
import com.example.demo.application.port.OutboxManagerPort;
import com.example.demo.application.port.SecretEncoderPort;
import com.example.demo.application.shared.command.PublishAndSendMailCommand;
import com.example.demo.application.shared.command.SendMailCommand;
import com.example.demo.application.shared.dto.MailClientAuthPolicy;
import com.example.demo.application.shared.event.MailSendRequestedEvent;
import com.example.demo.application.shared.exception.MailClientDisabledException;
import com.example.demo.application.shared.exception.MailClientUnauthorizedException;
import com.example.demo.application.shared.vo.MailPriority;

import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;

/**
 * 郵件發送核心應用服務（Application Service）。
 *
 * <p>
 * 負責協調上游系統治理策略（Kill Switch、直連金鑰驗證、優先級上限裁決）、Redis 分散式限流、
 * Outbox 事件寫入、信紙外框（{@code base_layout.html}）包裝與實際 SMTP 寄信。
 * </p>
 */
@Slf4j
@Service
@RequiredArgsConstructor
@Transactional(propagation = Propagation.REQUIRED, rollbackFor = Exception.class)
public class MailApplicationService {

	private final MailSenderPort mailSender;
	private final OutboxManagerPort outboxMessageManager;
	private final EventTopicResolverPort topicResolver;
	private final MailTemplateGeneratorPort mailTemplateGenerator;
	private final MailRateLimiterPort mailRateLimiter;
	private final MailClientPolicyResolverPort mailClientPolicyResolver;
	private final SecretEncoderPort secretEncoderPort;

	/**
	 * 發布非同步寄信事件（含上游系統治理、專屬配額限流、優先級裁決與 Outbox 寫入）。
	 *
	 * @param command {@link PublishAndSendMailCommand}
	 * @throws IOException 寫入過程發生 IO 錯誤時拋出
	 */
	public void publishSentMailEvent(PublishAndSendMailCommand command) throws IOException {
		// 1. 解析上游系統治理策略（Kill Switch / 嚴格模式 / 直連 API Key）
		Optional<MailClientAuthPolicy> policyOpt = mailClientPolicyResolver.resolvePolicy(command.clientId());

		if (policyOpt.isEmpty() && mailClientPolicyResolver.isStrictMode()) {
			throw new MailClientDisabledException("未註冊的上游系統，請先完成接入申請: appId=" + command.clientId());
		}

		MailPriority maxAllowedPriority = MailPriority.NORMAL;
		Integer customMaxRequests = null;
		Long customWindowSeconds = null;

		if (policyOpt.isPresent()) {
			MailClientAuthPolicy policy = policyOpt.get();

			// Kill Switch 檢核
			if (!policy.enabled()) {
				throw new MailClientDisabledException("上游系統已停權，拒絕發信請求: appId=" + policy.appId());
			}

			// 強制直連模式 API Key 驗證（所有已註冊系統皆須通過 X-Api-Key 檢核，詳見 ADR-003）
			verifyApiKey(command.clientId(), command.apiKey(), policy.apiKeyHash());

			maxAllowedPriority = policy.maxPriority() != null ? policy.maxPriority() : MailPriority.NORMAL;
			customMaxRequests = policy.rateLimitMaxRequests();
			customWindowSeconds = policy.rateLimitWindowSeconds();
		}

		// 2. 執行多維度限流檢核（優先套用該系統專屬配額，未設則回退全域預設）
		mailRateLimiter.checkAndAcquire(command.clientId(), command.email(), customMaxRequests, customWindowSeconds);

		// 3. 優先級上限裁決（超權自動降級並記錄審計日誌）
		MailPriority requestedPriority = command.priority();
		MailPriority effectivePriority = requestedPriority.capWith(maxAllowedPriority);
		if (effectivePriority != requestedPriority) {
			log.warn("[PriorityControl] 上游系統請求優先級超過核准上限，已自動降級。appId={}, requested={}, effective={}",
					command.clientId(), requestedPriority, effectivePriority);
		}

		// 4. 建立事件並依有效優先級解析目標 Topic，寫入 Outbox 主表
		MailSendRequestedEvent mailSendRequestedEvent = new MailSendRequestedEvent(
				command.email(), command.subject(), command.content(), command.targetId(), effectivePriority);

		String topic = topicResolver.resolveTopic(mailSendRequestedEvent);
		if (topic != null) {
			outboxMessageManager.generateOutboxMessage(topic, mailSendRequestedEvent);
		}
	}

	/**
	 * 寄信（含單一附件）
	 *
	 * @param command        {@link SendMailCommand}
	 * @param attachmentName 附檔名
	 * @param attachment     附檔資料流
	 */
	public void sendMail(SendMailCommand command, String attachmentName, InputStream attachment) {
		String finalContent = wrapContent(command.content());
		mailSender.send(command.email(), command.subject(), finalContent, attachmentName, attachment);
	}

	/**
	 * 寄信（無附件）
	 *
	 * @param command {@link SendMailCommand}
	 */
	public void sendMail(SendMailCommand command) {
		String finalContent = wrapContent(command.content());
		mailSender.send(command.email(), command.subject(), finalContent, null, null);
	}

	/**
	 * 透過 {@link SecretEncoderPort} 驗證直連 API Key（常數時間比對）。
	 */
	private void verifyApiKey(String appId, String rawApiKey, String expectedHash) {
		if (expectedHash == null || expectedHash.isBlank()) {
			throw new MailClientUnauthorizedException("該系統尚未配發有效 API Key，請聯繫管理員輪換金鑰: appId=" + appId);
		}
		if (rawApiKey == null || rawApiKey.isBlank()) {
			throw new MailClientUnauthorizedException("缺少必要驗證 Header (X-Api-Key): appId=" + appId);
		}
		if (!secretEncoderPort.matches(rawApiKey, expectedHash)) {
			throw new MailClientUnauthorizedException("API Key 驗證失敗: appId=" + appId);
		}
	}

	/**
	 * 使用信紙外框 (Base Layout) 包裝業務內容
	 *
	 * @param originalContent 原始內容
	 * @return 包裝後的完整 HTML
	 */
	private String wrapContent(String originalContent) {
		Map<String, Object> map = new HashMap<>();
		map.put("bodyContent", originalContent != null ? originalContent : "");
		try {
			return mailTemplateGenerator.generateStandardHtmlContent("email", "base_layout.html", map);
		} catch (IOException e) {
			log.error("裝飾信件發生錯誤，退回使用原始內容", e);
			return originalContent;
		}
	}
}
