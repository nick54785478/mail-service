package com.example.demo.application.shared.event;

import java.util.UUID;

import com.example.demo.application.shared.vo.MailPriority;

/**
 * 郵件發送請求事件（Pure Java Record）。
 *
 * @param email             收件人 Email
 * @param subject           信件主旨
 * @param content           信件內文 HTML
 * @param targetId          外部業務目標代碼
 * @param outboxMessageUuid Outbox 訊息唯一識別碼
 * @param priority          經服務端裁決後的有效寄信優先級（預設 {@link MailPriority#NORMAL}）
 */
public record MailSendRequestedEvent(
		String email,
		String subject,
		String content,
		String targetId,
		String outboxMessageUuid,
		MailPriority priority
) implements BaseEvent {

	public MailSendRequestedEvent {
		if (priority == null) {
			priority = MailPriority.NORMAL;
		}
	}

	public MailSendRequestedEvent(String email, String subject, String content, String targetId, MailPriority priority) {
		this(email, subject, content,
				targetId != null ? targetId : UUID.randomUUID().toString(),
				UUID.randomUUID().toString(),
				priority);
	}

	public MailSendRequestedEvent(String email, String subject, String content, String targetId) {
		this(email, subject, content, targetId, MailPriority.NORMAL);
	}

	@Override
	public int priorityRank() {
		return priority.getRank();
	}
}
