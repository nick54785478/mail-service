package com.example.demo.application.shared.command;

import com.example.demo.application.shared.vo.MailPriority;

/**
 * 發布非同步寄信事件之應用層命令物件。
 *
 * @param email    收件人 Email
 * @param subject  信件主旨
 * @param content  信件內文 HTML
 * @param targetId 外部業務目標代碼（可選）
 * @param clientId 來源系統識別碼（對應 {@code X-App-Id}，預設 {@code "default"}）
 * @param apiKey   直連模式 API Key 明文（對應 {@code X-Api-Key}，可選）
 * @param priority 期望寄信優先級（預設 {@link MailPriority#NORMAL}，最終受該系統核准上限裁決）
 */
public record PublishAndSendMailCommand(
		String email,
		String subject,
		String content,
		String targetId,
		String clientId,
		String apiKey,
		MailPriority priority
) {

	public PublishAndSendMailCommand {
		if (clientId == null || clientId.isBlank()) {
			clientId = "default";
		}
		if (priority == null) {
			priority = MailPriority.NORMAL;
		}
	}

	public PublishAndSendMailCommand(String email, String subject, String content, String targetId) {
		this(email, subject, content, targetId, "default", null, MailPriority.NORMAL);
	}

	public PublishAndSendMailCommand(String email, String subject, String content, String targetId, String clientId) {
		this(email, subject, content, targetId, clientId, null, MailPriority.NORMAL);
	}
}
