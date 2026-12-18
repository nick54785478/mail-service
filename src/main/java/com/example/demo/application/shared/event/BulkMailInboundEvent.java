package com.example.demo.application.shared.event;

import java.util.UUID;

import com.example.demo.application.shared.vo.MailPriority;

/**
 * 上游微服務直連 Kafka 投遞之批次寄信事件（P3-B，對應 {@code topic.mail.inbound.bulk}）。
 *
 * <p>
 * 供大流量非同步上游直接寫入共用 Kafka Topic，由 {@code mail-service} 以 Pull-based 背壓平穩拉取，
 * 避免觸發 HTTP 429 並徹底防止遺失信件。
 * </p>
 *
 * @param appId             來源系統識別碼（用於 Kill Switch 與嚴格模式檢核）
 * @param email             收件人 Email
 * @param subject           信件主旨
 * @param content           信件內文 HTML
 * @param targetId          外部業務目標代碼
 * @param outboxMessageUuid 事件唯一識別碼（用於消費端冪等防重；若未提供自動生成 UUID）
 */
public record BulkMailInboundEvent(
		String appId,
		String email,
		String subject,
		String content,
		String targetId,
		String outboxMessageUuid
) implements BaseEvent {

	public BulkMailInboundEvent {
		if (appId == null || appId.isBlank()) {
			appId = "default";
		}
		if (outboxMessageUuid == null || outboxMessageUuid.isBlank()) {
			outboxMessageUuid = UUID.randomUUID().toString();
		}
	}

	@Override
	public int priorityRank() {
		return MailPriority.BULK.getRank();
	}
}
